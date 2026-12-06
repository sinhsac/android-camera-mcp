"""Gateway support for bench actions (probe / burst / wait_change) and host-clock times."""

import asyncio
import time
from datetime import datetime

from test_gateway import FakeDevice, _start_gateway


def test_bench_actions_pass_through_with_image():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()

            task = asyncio.create_task(
                gw.send_command("android-test", "probe", {"rois": [{"x": 0.1, "y": 0.1, "w": 0.1, "h": 0.1}]}, timeout=5)
            )
            cmd = await dev.recv()
            assert cmd["action"] == "probe"
            assert cmd["params"]["rois"][0]["w"] == 0.1
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"frames": 150, "rois": [{"id": "roi1", "state": "blinking"}]}})
            result = await task
            assert result["success"] and result["data"]["rois"][0]["state"] == "blinking"

            task = asyncio.create_task(gw.send_command("android-test", "burst", {"frames": 4}, timeout=5))
            cmd = await dev.recv()
            assert cmd["action"] == "burst"
            await dev.reply_capture(cmd, b"\xff\xd8sheet")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8sheet"

            task = asyncio.create_task(gw.send_command("android-test", "wait_change", {"mode": "change"}, timeout=5))
            cmd = await dev.recv()
            assert cmd["action"] == "wait_change"
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"triggered": False, "reason": "timeout"}})
            result = await task
            assert result["success"] and result["data"]["reason"] == "timeout"
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_phone_times_are_converted_to_host_clock():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            skew_ms = 5_000  # phone clock runs 5 s behind the host
            now_ms = time.time() * 1000
            await dev.send({"type": "heartbeat", "device_id": dev.device_id, "timestamp_ms": now_ms - skew_ms})
            ack = await dev.recv()
            assert ack["type"] == "heartbeat_ack"

            info = await gw.get_device("android-test")
            assert abs(info["clock_offset_ms"] - skew_ms) < 500

            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            cmd = await dev.recv()
            phone_capture_ms = time.time() * 1000 - skew_ms
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"width": 1, "height": 1, "payload_follows": True,
                                     "captured_at_ms": phone_capture_ms}})
            await dev.send_jpeg(b"\xff\xd8x")
            result = await task
            data = result["data"]
            assert abs(data["clock_offset_ms"] - skew_ms) < 500
            host = datetime.fromisoformat(data["host_captured_at"]).timestamp() * 1000
            assert abs(host - time.time() * 1000) < 1500
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_results_without_phone_times_are_left_alone():
    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            await dev.connect()
            await dev.send({"type": "heartbeat", "device_id": dev.device_id, "timestamp_ms": time.time() * 1000})
            await dev.recv()
            task = asyncio.create_task(gw.send_command("android-test", "set_zoom", {"zoom_ratio": 2.0}, timeout=5))
            cmd = await dev.recv()
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"zoom_ratio": 2.0}})
            result = await task
            assert "host_captured_at" not in result["data"]
            assert "clock_offset_ms" not in result["data"]
        finally:
            await gw.stop()

    asyncio.run(scenario())


def test_register_ack_announces_blob_and_typed_payloads_arrive():
    from android_camera_mcp.protocol.framing import FrameEncoder

    async def scenario():
        gw = await _start_gateway()
        try:
            dev = FakeDevice(gw.port)
            dev.reader, dev.writer = await asyncio.open_connection("127.0.0.1", gw.port)
            await dev.send({"type": "register", "device_id": dev.device_id, "capabilities": {}})
            ack = await dev.recv()
            assert "blob" in ack["data"]["gateway_features"]

            png = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32
            task = asyncio.create_task(gw.send_command("android-test", "cutout", {"x": 0.5, "y": 0.5}, timeout=5))
            cmd = await dev.recv()
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"width": 4, "height": 4, "payload_follows": True, "payload_type": "image/png"}})
            dev.writer.write(FrameEncoder.encode_blob(png))
            await dev.writer.drain()
            result = await task
            assert result["success"] and result["image"] == png
            assert result["data"]["mime_type"] == "image/png"

            mp4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 64
            task = asyncio.create_task(gw.send_command("android-test", "cutout", {"x": 0.5, "y": 0.5}, timeout=5))
            cmd = await dev.recv()
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"payload_follows": True, "payload_type": "video/mp4"}})
            dev.writer.write(FrameEncoder.encode_blob(mp4))
            await dev.writer.drain()
            result = await task
            assert result["success"] and result["data"]["mime_type"] == "video/mp4"

            # A payload that does not match its declared type fails the command, not the connection.
            task = asyncio.create_task(gw.send_command("android-test", "cutout", {"x": 0.5, "y": 0.5}, timeout=5))
            cmd = await dev.recv()
            await dev.send({"type": "response", "request_id": cmd["request_id"], "success": True,
                            "data": {"payload_follows": True, "payload_type": "image/png"}})
            dev.writer.write(FrameEncoder.encode_blob(b"not a png"))
            await dev.writer.drain()
            result = await task
            assert not result["success"] and result["error"]["code"] == "CAPTURE_FAILED"

            # Classic JPEG path still works on the same connection.
            task = asyncio.create_task(gw.capture("android-test", timeout=5))
            await asyncio.sleep(1.6)  # capture cooldown after the failed command
            cmd = await dev.recv()
            await dev.reply_capture(cmd, b"\xff\xd8ok")
            result = await task
            assert result["success"] and result["image"] == b"\xff\xd8ok"
        finally:
            await gw.stop()

    asyncio.run(scenario())
