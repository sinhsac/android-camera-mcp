"""Gateway behaviour with a fake Android agent over real TCP sockets."""

import asyncio
import json

from android_camera_mcp.gateway.rate_limit import RateLimiter
from android_camera_mcp.gateway.server import GatewayServer
from android_camera_mcp.protocol.framing import FrameDecoder, FrameEncoder, MessageKind


class FakeDevice:
    def __init__(self, port: int, device_id: str = "android-test"):
        self.port = port
        self.device_id = device_id
        self.decoder = FrameDecoder()

    async def connect(self):
        self.reader, self.writer = await asyncio.open_connection("127.0.0.1", self.port)
        await self.send({"type": "register", "device_id": self.device_id, "capabilities": {}})
        ack = await self.recv()
        assert ack["request_id"] == "register"

    async def send(self, obj):
        self.writer.write(FrameEncoder.encode_json(json.dumps(obj).encode()))
        await self.writer.drain()

    async def send_jpeg(self, data: bytes):
        self.writer.write(FrameEncoder.encode_jpeg(data))
        await self.writer.drain()

    async def recv(self):
        while True:
            frame = self.decoder.decode_one()
            if frame:
                return json.loads(frame[1])
            data = await self.reader.read(65536)
            if not data:
                raise EOFError
            self.decoder.feed(data)

    async def reply_capture(self, cmd, jpeg: bytes, delay_before_jpeg: float = 0.0):
        await self.send(
            {
                "type": "response",
                "request_id": cmd["request_id"],
                "success": True,
                "data": {"width": 1, "height": 1, "payload_follows": True},
            }
        )
        await asyncio.sleep(delay_before_jpeg)
        await self.send_jpeg(jpeg)


async def _start_gateway():
    gw = GatewayServer(
        host="127.0.0.1",
        port=0,
        rate_limiter=RateLimiter(min_capture_interval_s=0.0),
    )
    await gw.start()
    gw.port = gw._server.sockets[0].getsockname()[1]
    return gw


def test_reconnect_keeps_new_registration():
    async def scenario():
        gw = await _start_gateway()
        try:
            old = FakeDevice(gw.port)
            await old.connect()
            new = FakeDevice(gw.port)
            await new.connect()
            await asyncio.sleep(0.2)  # let the old handler run its cleanup

            devices = await gw.list_devices()
            assert [d["device_id"] for d in devices] == ["android-test"]
            assert devices[0]["online"] is True

            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            cmd = await new.recv()
            assert cmd["action"] == "capture"
            await new.reply_capture(cmd, b"\xff\xd8new")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8new"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_slow_jpeg_is_waited_for():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            task = asyncio.create_task(gw.capture("android-test", timeout=10))
            cmd = await dev.recv()
            await dev.reply_capture(cmd, b"\xff\xd8slow", delay_before_jpeg=2.5)
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8slow"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_late_jpeg_is_not_attached_to_next_capture():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()

            first = await gw.capture("android-test", timeout=0.3)
            assert first["error"]["code"] == "REQUEST_TIMEOUT"
            stale_cmd = await dev.recv()
            await dev.reply_capture(stale_cmd, b"\xff\xd8stale")

            await asyncio.sleep(2.1)  # error cooldown
            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            cmd = await dev.recv()
            await dev.reply_capture(cmd, b"\xff\xd8fresh")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8fresh"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_framing_error_closes_connection():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            dev.writer.write(b"\xff\xff\xff\xff garbage")
            await dev.writer.drain()
            data = await asyncio.wait_for(dev.reader.read(100), timeout=2)
            assert data == b""
            await asyncio.sleep(0.1)
            assert await gw.list_devices() == []
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_local_api_roundtrip():
    from android_camera_mcp.gateway.api import ApiServer
    from android_camera_mcp.mcp_server.gateway_client import GatewayClient, GatewayUnavailable

    async def scenario():
        gw = await _start_gateway()
        api = ApiServer(gw, host="127.0.0.1", port=0)
        await api.start()
        api_port = api._server.sockets[0].getsockname()[1]
        client = GatewayClient(port=api_port)
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            devices = await client.list_devices()
            assert devices[0]["device_id"] == "android-test"

            task = asyncio.create_task(
                client.capture("android-test", max_dimension=1600, timeout=5)
            )
            cmd = await dev.recv()
            assert cmd["params"]["max_dimension"] == 1600
            await dev.reply_capture(cmd, b"\xff\xd8api")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8api"

            bad = await client.send_command("android-test", "format_storage", timeout=1)
            assert bad["error"]["code"] == "UNKNOWN_ACTION"
        finally:
            await api.stop()
            await gw.stop()

        try:
            await GatewayClient(port=api_port, connect_timeout=1).list_devices()
        except GatewayUnavailable:
            pass
        else:
            raise AssertionError("expected GatewayUnavailable")

    asyncio.run(scenario())


def test_back_to_back_captures_are_queued_not_rejected():
    async def scenario():
        gw = GatewayServer(
            host="127.0.0.1", port=0, rate_limiter=RateLimiter(min_capture_interval_s=0.5)
        )
        await gw.start()
        gw.port = gw._server.sockets[0].getsockname()[1]
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            first = asyncio.create_task(gw.capture("android-test", timeout=5))
            second = asyncio.create_task(gw.capture("android-test", timeout=5))

            cmd1 = await dev.recv()
            assert cmd1["timeout_ms"] > 0
            await dev.reply_capture(cmd1, b"\xff\xd8one")
            cmd2 = await dev.recv()  # only sent after the first one finished
            await dev.reply_capture(cmd2, b"\xff\xd8two")

            r1, r2 = await first, await second
            assert r1["success"] and r1["image"] == b"\xff\xd8one"
            assert r2["success"] and r2["image"] == b"\xff\xd8two"
            # The second one waited for its turn and the 0.5s cooldown.
            assert r2["timing"]["queue_ms"] >= 400
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_queue_overflow_is_rate_limited():
    async def scenario():
        gw = GatewayServer(
            host="127.0.0.1",
            port=0,
            rate_limiter=RateLimiter(min_capture_interval_s=0.0, max_queue=1),
        )
        await gw.start()
        gw.port = gw._server.sockets[0].getsockname()[1]
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            running = asyncio.create_task(gw.send_command("android-test", "set_zoom", {"zoom_ratio": 2}, timeout=3))
            await dev.recv()  # first command is on the phone
            queued = asyncio.create_task(gw.send_command("android-test", "set_torch", {"enabled": True}, timeout=3))
            await asyncio.sleep(0.05)
            overflow = await gw.send_command("android-test", "set_flash", {"mode": "on"}, timeout=3)
            assert overflow["error"]["code"] == "RATE_LIMITED"
            running.cancel()
            queued.cancel()
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_stream_frames_and_stop():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            start = asyncio.create_task(gw.stream_start("android-test", fps=2, duration_s=30))
            cmd = await dev.recv()
            assert cmd["action"] == "stream_start" and cmd["params"]["fps"] == 2
            await dev.send(
                {
                    "type": "response",
                    "request_id": cmd["request_id"],
                    "success": True,
                    "data": {"stream_id": "s1", "fps": 2, "max_dimension": 640, "duration_s": 30},
                }
            )
            started = await start
            assert started["success"] and started["data"]["stream_id"] == "s1"

            waiter = asyncio.create_task(gw.stream_frame("android-test", wait_s=3))
            for seq in (1, 2):
                await dev.send(
                    {"type": "stream_frame", "stream_id": "s1", "sequence": seq,
                     "width": 4, "height": 3, "payload_follows": True}
                )
                await dev.send_jpeg(b"\xff\xd8f%d" % seq)
            first = await waiter
            assert first["success"] and first["image"].startswith(b"\xff\xd8f")

            latest = await gw.stream_frame("android-test", after_sequence=1, wait_s=2)
            assert latest["data"]["sequence"] == 2 and latest["image"] == b"\xff\xd8f2"
            none_newer = await gw.stream_frame("android-test", after_sequence=2, wait_s=0.2)
            assert none_newer["error"]["code"] == "REQUEST_TIMEOUT"

            # A fresh stream frame answers preview without a device round trip.
            preview = await gw.preview("android-test")
            assert preview["success"] and preview["data"]["source"] == "stream"

            stop = asyncio.create_task(gw.stream_stop("android-test"))
            stop_cmd = await dev.recv()
            assert stop_cmd["action"] == "stream_stop"
            await dev.send({"type": "response", "request_id": stop_cmd["request_id"],
                            "success": True, "data": {"stopped": True}})
            stopped = await stop
            assert stopped["data"]["was_active"] is True
            after = await gw.stream_frame("android-test", wait_s=0)
            assert after["error"]["code"] == "STREAM_NOT_ACTIVE"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_preview_falls_back_to_capture_for_old_apps():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)  # registers without "features"
            await dev.connect()
            task = asyncio.create_task(gw.preview("android-test", max_dimension=640))
            cmd = await dev.recv()
            assert cmd["action"] == "capture" and cmd["params"]["max_dimension"] == 640
            await dev.reply_capture(cmd, b"\xff\xd8small")
            result = await task
            assert result["success"] and result["data"]["source"] == "capture"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_capture_forwards_focus_point_and_validates_it():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()

            half = await gw.capture("android-test", focus_x=0.5, timeout=5)
            assert half["error"]["code"] == "INVALID_ARGUMENT"
            outside = await gw.capture("android-test", focus_x=1.2, focus_y=0.5, timeout=5)
            assert outside["error"]["code"] == "INVALID_ARGUMENT"

            task = asyncio.create_task(
                gw.capture("android-test", focus_x=0.25, focus_y=0.75, timeout=5)
            )
            cmd = await dev.recv()
            assert cmd["action"] == "capture"
            assert cmd["params"]["focus_x"] == 0.25
            assert cmd["params"]["focus_y"] == 0.75
            await dev.reply_capture(cmd, b"\xff\xd8focus")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8focus"
        finally:
            await gw.stop()

    asyncio.run(scenario())
