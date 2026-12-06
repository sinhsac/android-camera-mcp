"""TCP Gateway that accepts Android Camera Agent connections.

Resilience design:
- Every device connection is tracked as a DeviceConnection. Registry entries,
  pending requests and JPEG payloads are tied to the connection they came from,
  so a reconnect never loses the new registration and a late reply from an old
  socket is discarded.
- A capture completes only when its JPEG frame has arrived (or the request
  times out). No fixed "wait 2s for the image" window.
- Commands for one device are queued FIFO and run one at a time; a capture
  that comes too early waits for the cooldown instead of failing.
- Every command carries timeout_ms, so the phone abandons work the gateway
  no longer waits for.
- A framing error closes the connection; Android reconnects with a clean stream.
- Connections that send nothing for HEARTBEAT_STALE_S are closed by the janitor.
- MCP callers always get a structured result and never wait forever.

Logging: one INFO line per command with request_id and timing, so a slow
capture can be traced to queueing, the phone, or the transfer.
"""

from __future__ import annotations

import asyncio
import logging
import time
from typing import Any, Dict, List, Optional, Set

from ..protocol.framing import FrameDecoder, FramingError, MessageKind
from ..protocol.messages import CommandMessage, ErrorCodes, parse_control

from .connection import AwaitingPayload, DeviceConnection
from .capture_cache import CaptureCache
from .capture_image import normalized_crop, preview_jpeg, zoom_jpeg
from .log_store import DeviceLogStore
from .rate_limit import RateLimited, RateLimiter
from .registry import DeviceInfo, DeviceRegistry
from .session import SessionManager, error_result
from . import stream as streams
from .stream import StreamState

logger = logging.getLogger("gateway")

# Android sends a heartbeat every 10s. A connection silent for this long is dead.
HEARTBEAT_STALE_S = 45.0
JANITOR_INTERVAL_S = 2.0
READ_CHUNK = 256 * 1024

# Actions the Android agent implements. Anything else is rejected here.
ALLOWED_ACTIONS = {
    "get_status",
    "capture",
    "preview_frame",
    "analyze",
    "set_zoom",
    "set_focus",
    "set_exposure",
    "set_torch",
    "set_flash",
    "select_camera",
    "stream_start",
    "stream_stop",
    "probe",
    "burst",
    "wait_change",
    "ml",
    "cutout",
    "target_set",
    "target_status",
    "target_clear",
    "clip",
    "clip_get",
    "clip_frames",
}

# Light, read-only or stop actions skip the per-device queue so they are
# never stuck behind a slow capture.
UNQUEUED_ACTIONS = {"get_status", "stream_stop"}

JPEG_MAGIC = b"\xff\xd8"

# What this gateway understands beyond protocol v1 basics; sent in the
# register ack so phones only use newer frame kinds when supported.
GATEWAY_FEATURES = ["blob"]

# Payload types accepted in BLOB frames, with a cheap content check.
BLOB_MAGIC = {
    "image/jpeg": lambda b: b.startswith(JPEG_MAGIC),
    "image/png": lambda b: b.startswith(b"\x89PNG\r\n\x1a\n"),
    "video/mp4": lambda b: len(b) > 12 and b[4:8] == b"ftyp",
}

# Minimum phone-side budget for a capture: the phone's 20 s camera watchdog
# plus encode and upload time. Queue wait is cut short to keep this reserve.
CAPTURE_MIN_DEVICE_S = 25.0

# A stream frame younger than this answers camera_preview without touching the camera.
PREVIEW_FROM_STREAM_MAX_AGE_S = 2.0


def _ms(seconds: float) -> int:
    return int(seconds * 1000)


class GatewayServer:
    """Accepts outbound TCP connections from Android agents and brokers commands."""

    def __init__(
        self,
        host: str = "0.0.0.0",
        port: int = 8765,
        registry: Optional[DeviceRegistry] = None,
        sessions: Optional[SessionManager] = None,
        rate_limiter: Optional[RateLimiter] = None,
        min_capture_interval_s: float = 1.5,
        max_queue_per_device: int = 4,
        # Deprecated alias kept for older callers.
        max_pending_per_device: Optional[int] = None,
        log_store: Optional[DeviceLogStore] = None,
    ):
        self.host = host
        self.port = port
        self.registry = registry or DeviceRegistry()
        self.sessions = sessions or SessionManager()
        self.rate_limiter = rate_limiter or RateLimiter(
            min_capture_interval_s=min_capture_interval_s,
            max_queue=max_queue_per_device,
        )
        self.log_store = log_store or DeviceLogStore()
        self.capture_cache = CaptureCache()
        self._server: Optional[asyncio.AbstractServer] = None
        self._janitor_task: Optional[asyncio.Task] = None
        self._connections: Set[DeviceConnection] = set()
        self._last_rx: Dict[DeviceConnection, float] = {}
        self._streams: Dict[str, StreamState] = {}
        self._last_stream_stop: Dict[str, str] = {}
        self._bg_tasks: Set[asyncio.Task] = set()

    # ---- Lifecycle ----

    async def start(self) -> None:
        self._server = await asyncio.start_server(
            self._handle_client, self.host, self.port
        )
        addrs = ", ".join(str(s.getsockname()) for s in self._server.sockets or [])
        logger.info("Camera Gateway listening on %s", addrs)
        self._janitor_task = asyncio.create_task(self._janitor())

    async def stop(self) -> None:
        if self._janitor_task:
            self._janitor_task.cancel()
            try:
                await self._janitor_task
            except asyncio.CancelledError:
                pass
            self._janitor_task = None
        for task in list(self._bg_tasks):
            task.cancel()
        if self._server:
            self._server.close()
            for conn in list(self._connections):
                await conn.close()
            await self._server.wait_closed()
            self._server = None
        logger.info("Camera Gateway stopped")

    def _spawn(self, coro: Any) -> None:
        task = asyncio.create_task(coro)
        self._bg_tasks.add(task)
        task.add_done_callback(self._bg_tasks.discard)

    async def _janitor(self) -> None:
        """Expire stale requests, close silent connections, stop idle streams."""
        while True:
            try:
                await asyncio.sleep(JANITOR_INTERVAL_S)
                n = await self.sessions.purge_expired()
                if n:
                    logger.debug("Purged %d expired pending requests", n)
                now = time.time()
                for conn, last in list(self._last_rx.items()):
                    if now - last > HEARTBEAT_STALE_S and not conn.closing:
                        logger.info(
                            "Closing %s: nothing received for %.0fs", conn, now - last
                        )
                        await conn.close()
                mono = time.monotonic()
                for device_id, st in list(self._streams.items()):
                    reason = st.expired_reason(mono)
                    if reason:
                        self._end_stream(device_id, reason, notify_device=True)
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Janitor error")

    # ---- Device connection handling ----

    async def _handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        conn = DeviceConnection(
            reader=reader, writer=writer, peer=writer.get_extra_info("peername")
        )
        self._connections.add(conn)
        self._last_rx[conn] = time.time()
        logger.info("New connection %s", conn)
        decoder = FrameDecoder()

        try:
            while True:
                data = await reader.read(READ_CHUNK)
                if not data:
                    break
                self._last_rx[conn] = time.time()
                decoder.feed(data)
                while True:
                    frame = decoder.decode_one()
                    if frame is None:
                        break
                    kind, content = frame
                    if conn.device_id:
                        await self.registry.touch(conn.device_id, conn)
                    if kind == MessageKind.JSON:
                        await self._on_control(conn, content)
                    elif kind == MessageKind.JPEG:
                        await self._on_jpeg(conn, content)
                    elif kind == MessageKind.BLOB:
                        await self._on_jpeg(conn, content, blob=True)
        except FramingError as e:
            logger.warning("Framing error from %s, closing: %s", conn, e)
        except (ConnectionError, OSError) as e:
            logger.info("Connection %s lost: %s", conn, e)
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Client handler error for %s", conn)
        finally:
            await self._cleanup(conn)

    async def _cleanup(self, conn: DeviceConnection) -> None:
        self._connections.discard(conn)
        self._last_rx.pop(conn, None)
        n = await self.sessions.cancel_for_connection(conn)
        if n:
            logger.info("%d in-flight command(s) failed: %s closed", n, conn)
        if conn.device_id:
            st = self._streams.get(conn.device_id)
            if st is not None and st.connection is conn:
                self._end_stream(conn.device_id, "device_disconnected", notify_device=False)
            removed = await self.registry.unregister_if_current(conn.device_id, conn)
            if removed:
                await self.rate_limiter.reset(conn.device_id)
                logger.info("Device %s disconnected", conn.device_id)
            else:
                logger.info(
                    "Old connection %s closed; device is on a newer connection", conn
                )
        await conn.close()

    async def _on_control(self, conn: DeviceConnection, content: bytes) -> None:
        try:
            msg = parse_control(content)
        except Exception as e:
            logger.warning("Invalid JSON control from %s: %s", conn, e)
            return
        if not isinstance(msg, dict):
            logger.warning("JSON control from %s is not an object", conn)
            return

        msg_type = msg.get("type")
        if msg_type == "register":
            await self._handle_register(conn, msg)
            return
        if not conn.device_id:
            logger.debug("Ignoring %s from unregistered %s", msg_type, conn)
            return

        if msg_type == "response":
            await self._handle_response(conn, msg)
        elif msg_type == "heartbeat":
            try:
                await conn.send_json(
                    {"type": "heartbeat_ack", "timestamp_ms": msg.get("timestamp_ms")}
                )
            except Exception as e:
                logger.debug("Heartbeat ack to %s failed: %s", conn, e)
            health = msg.get("health")
            state = msg.get("state")
            phone_ms = msg.get("timestamp_ms")
            if isinstance(phone_ms, (int, float)) and not isinstance(phone_ms, bool):
                await self.registry.note_clock(
                    conn.device_id, float(phone_ms), time.time() * 1000, connection=conn
                )
            await self.registry.update_state(
                conn.device_id,
                connection=conn,
                health=health if isinstance(health, dict) else None,
                state=state if isinstance(state, str) else None,
            )
        elif msg_type == "stream_frame":
            await self._expect_payload(
                conn,
                AwaitingPayload(
                    request_id=str(msg.get("stream_id")), data=msg, kind="stream"
                ),
            )
        elif msg_type == "stream_stopped":
            sid = msg.get("stream_id")
            st = self._streams.get(conn.device_id)
            if st is not None and st.connection is conn and st.stream_id == sid:
                self._end_stream(
                    conn.device_id,
                    f"phone: {msg.get('reason', 'stopped')}",
                    notify_device=False,
                )
        elif msg_type == "status":
            await self.registry.update_state(
                conn.device_id,
                connection=conn,
                state=msg.get("state"),
                camera_id=msg.get("camera_id"),
                stream_id=msg.get("stream_id"),
            )
        elif msg_type == "capabilities":
            caps = msg.get("capabilities")
            await self.registry.update_state(
                conn.device_id,
                connection=conn,
                camera_id=msg.get("camera_id"),
                capabilities=caps if isinstance(caps, dict) else None,
            )
            logger.info(
                "Capabilities updated for %s (camera_id=%s)",
                conn.device_id,
                msg.get("camera_id"),
            )
        elif msg_type == "logs":
            entries = msg.get("entries")
            if not isinstance(entries, list):
                logger.debug("logs message without entries list from %s", conn.device_id)
                return
            accepted = self.log_store.ingest(conn.device_id, entries)
            if accepted:
                try:
                    await conn.send_json(
                        {"type": "logs_ack", "ids": accepted}
                    )
                except Exception as e:
                    logger.debug("logs_ack to %s failed: %s", conn, e)
        else:
            logger.debug("Unhandled control type from %s: %s", conn, msg_type)

    async def _handle_register(
        self, conn: DeviceConnection, msg: Dict[str, Any]
    ) -> None:
        device_id = msg.get("device_id")
        if not device_id or not isinstance(device_id, str):
            logger.warning("Register without device_id from %s", conn)
            return

        if conn.device_id and conn.device_id != device_id:
            await self.registry.unregister_if_current(conn.device_id, conn)

        caps = msg.get("capabilities")
        try:
            protocol_version = int(msg.get("protocol_version", 1))
        except (TypeError, ValueError):
            protocol_version = 1
        now = time.time()
        info = DeviceInfo(
            device_id=device_id,
            device_name=str(msg.get("device_name", "Android Camera")),
            app_version=str(msg.get("app_version", "0.0.0")),
            platform=str(msg.get("platform", "android")),
            capabilities=caps if isinstance(caps, dict) else {},
            protocol_version=protocol_version,
            connected_at=now,
            last_seen=now,
            camera_id=(caps or {}).get("active_camera_id") if isinstance(caps, dict) else None,
            connection=conn,
        )
        conn.device_id = device_id
        replaced = await self.registry.register(info)
        if replaced is not None:
            logger.info("Device %s reconnected; closing old %s", device_id, replaced)
            await replaced.close()

        logger.info(
            "Registered device %s (%s, app %s) on %s cameras=%s features=%s",
            device_id,
            info.device_name,
            info.app_version,
            conn,
            info.capabilities.get("camera_ids"),
            info.capabilities.get("features"),
        )
        try:
            await conn.send_json(
                {
                    "type": "response",
                    "request_id": "register",
                    "success": True,
                    "data": {"message": "registered", "gateway_features": GATEWAY_FEATURES},
                }
            )
        except Exception as e:
            logger.warning("Failed to send register ack to %s: %s", conn, e)

    async def _expect_payload(self, conn: DeviceConnection, awaiting: AwaitingPayload) -> None:
        prev = conn.awaiting_payload
        if prev is not None:
            logger.warning(
                "%s sent a new header before the JPEG for %s (protocol error)",
                conn,
                prev.request_id,
            )
            if prev.kind == "response":
                await self.sessions.complete(
                    prev.request_id,
                    success=False,
                    error={
                        "code": ErrorCodes.CAPTURE_FAILED,
                        "message": "JPEG payload missing (protocol error)",
                    },
                    connection=conn,
                )
        # Even if the request already timed out, remember it so the
        # following JPEG frame is consumed and discarded.
        conn.awaiting_payload = awaiting

    async def _on_blob(
        self, conn: DeviceConnection, awaiting: AwaitingPayload, content: bytes, transfer_ms: int
    ) -> None:
        payload_type = str(awaiting.data.get("payload_type") or "")
        magic = BLOB_MAGIC.get(payload_type)
        ok = awaiting.kind != "stream" and magic is not None and magic(content)
        if not ok:
            error = {
                "code": ErrorCodes.CAPTURE_FAILED,
                "message": f"Device payload is not a valid {payload_type or 'typed'} blob",
            }
            done = await self.sessions.complete(
                awaiting.request_id, success=False, error=error, connection=conn
            )
        else:
            data = dict(awaiting.data)
            data["gateway_transfer_ms"] = transfer_ms
            data["mime_type"] = payload_type
            done = await self.sessions.complete(
                awaiting.request_id, success=True, data=data, image=content, connection=conn
            )
        if done is None:
            logger.info("Late %s payload for %s discarded", payload_type, awaiting.request_id)
        else:
            logger.debug("%s %d bytes for %s in %d ms", payload_type, len(content), awaiting.request_id, transfer_ms)

    async def _handle_response(
        self, conn: DeviceConnection, msg: Dict[str, Any]
    ) -> None:
        request_id = msg.get("request_id")
        if not request_id:
            return
        success = bool(msg.get("success"))
        data = msg.get("data") if isinstance(msg.get("data"), dict) else {}
        error = msg.get("error") if isinstance(msg.get("error"), dict) else None

        if success and data.get("payload_follows"):
            await self._expect_payload(
                conn, AwaitingPayload(request_id=request_id, data=data)
            )
            return

        done = await self.sessions.complete(
            request_id=request_id,
            success=success,
            data=data,
            error=error,
            connection=conn,
        )
        if done is None:
            logger.info("Stale response %s from %s discarded", request_id, conn)

    async def _on_jpeg(self, conn: DeviceConnection, content: bytes, blob: bool = False) -> None:
        """Payload frame for the pending response: a JPEG (kind 0x02) or a
        typed blob (kind 0x03, type from the reply's payload_type)."""
        awaiting = conn.awaiting_payload
        conn.awaiting_payload = None
        if awaiting is None:
            logger.debug("Unexpected payload (%d bytes) from %s discarded", len(content), conn)
            return
        transfer_ms = _ms(time.monotonic() - awaiting.started_at)

        if blob:
            await self._on_blob(conn, awaiting, content, transfer_ms)
            return

        if awaiting.kind == "stream":
            st = self._streams.get(conn.device_id or "")
            if (
                st is None
                or st.connection is not conn
                or st.stream_id != awaiting.request_id
                or not content.startswith(JPEG_MAGIC)
            ):
                logger.debug("Stream frame for %s discarded", awaiting.request_id)
                return
            st.add_frame(content, awaiting.data)
            logger.debug(
                "Stream %s frame #%s %d bytes (%d ms)",
                st.stream_id,
                awaiting.data.get("sequence"),
                len(content),
                transfer_ms,
            )
            return

        if not content.startswith(JPEG_MAGIC):
            done = await self.sessions.complete(
                awaiting.request_id,
                success=False,
                error={
                    "code": ErrorCodes.CAPTURE_FAILED,
                    "message": "Device payload is not a JPEG image",
                },
                connection=conn,
            )
        else:
            data = dict(awaiting.data)
            data["gateway_transfer_ms"] = transfer_ms
            done = await self.sessions.complete(
                awaiting.request_id,
                success=True,
                data=data,
                image=content,
                connection=conn,
            )
        if done is None:
            logger.info(
                "Late JPEG for %s (%d bytes) discarded; request already finished",
                awaiting.request_id,
                len(content),
            )
        else:
            logger.debug(
                "JPEG %d bytes for %s from %s in %d ms",
                len(content),
                awaiting.request_id,
                conn,
                transfer_ms,
            )

    # ---- Public API (used by the internal API server / MCP tools) ----

    def _public(self, dev: DeviceInfo) -> Dict[str, Any]:
        pub = dev.to_public()
        age = time.time() - dev.last_seen
        pub["online"] = (
            dev.connection is not None
            and not dev.connection.closing
            and age < HEARTBEAT_STALE_S
        )
        pub["stale_seconds"] = round(age, 1)
        st = self._streams.get(dev.device_id)
        pub["stream"] = st.public() if st else None
        pub["queue"] = self.rate_limiter.snapshot(dev.device_id)
        return pub

    async def list_devices(self) -> List[Dict[str, Any]]:
        return [self._public(d) for d in await self.registry.list_devices()]

    async def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        dev = await self.registry.get(device_id)
        if not dev:
            return None
        pub = self._public(dev)
        pub["pending_commands"] = await self.sessions.pending_count(device_id)
        return pub

    def _device_reachable(self, dev: DeviceInfo) -> tuple[bool, str]:
        if dev.connection is None or dev.connection.closing:
            return False, "TCP connection is closed"
        age = time.time() - dev.last_seen
        if age > HEARTBEAT_STALE_S:
            return (
                False,
                f"No heartbeat for {age:.0f}s (stale threshold {HEARTBEAT_STALE_S:.0f}s). "
                "Phone may be offline or network is down.",
            )
        return True, ""

    async def send_command(
        self,
        device_id: str,
        action: str,
        params: Optional[Dict[str, Any]] = None,
        timeout: float = 30.0,
        was_capture: bool = False,
    ) -> Dict[str, Any]:
        """Queue a command for the device and wait for its result.

        ``timeout`` is the total budget: queue wait + phone + transfer.
        """
        t0 = time.monotonic()
        if action not in ALLOWED_ACTIONS:
            return error_result(ErrorCodes.UNKNOWN_ACTION, f"Unknown action: {action}")

        if not await self.registry.get(device_id):
            return error_result(
                ErrorCodes.CAMERA_UNAVAILABLE,
                f"Device '{device_id}' is not registered. Call camera_list.",
            )

        queue_ms = 0
        # Time the phone gets at least, whatever the queue wait was. A capture
        # needs room for focus/exposure, encoding and upload; starting it with
        # 2 s left would only make the phone abandon it halfway.
        reserve = min(timeout, CAPTURE_MIN_DEVICE_S if was_capture else 2.0)
        try:
            if action in UNQUEUED_ACTIONS:
                result = await self._send_now(device_id, action, params, timeout)
            else:
                async with self.rate_limiter.slot(
                    device_id, was_capture=was_capture, max_wait_s=max(1.0, timeout - reserve)
                ) as ticket:
                    queue_ms = ticket.queue_wait_ms
                    remaining = timeout - (time.monotonic() - t0)
                    device_timeout = max(remaining, reserve)
                    result = await self._send_now(device_id, action, params, device_timeout)
                    ticket.success = bool(result.get("success"))
        except RateLimited as e:
            result = error_result(ErrorCodes.RATE_LIMITED, str(e))

        self._attach_timing(result, queue_ms, time.monotonic() - t0)
        await self._attach_host_times(device_id, result)
        self._log_result(device_id, action, result)
        return result

    async def _attach_host_times(self, device_id: str, result: Dict[str, Any]) -> None:
        """Add host-clock ISO times next to phone wall-clock fields
        (``captured_at_ms`` -> ``host_captured_at``, ``started_at_ms`` ->
        ``host_started_at``) so frames line up with logs on this machine."""
        data = result.get("data")
        if not isinstance(data, dict):
            return
        keys = [k for k in ("captured_at_ms", "started_at_ms") if isinstance(data.get(k), (int, float))]
        if not keys:
            return
        dev = await self.registry.get(device_id)
        offset = dev.clock_offset_ms if dev else None
        if offset is None:
            return
        data["clock_offset_ms"] = offset
        for key in keys:
            host_ms = float(data[key]) + offset
            data["host_" + key[: -len("_ms")]] = _iso_local(host_ms)

    async def _send_now(
        self,
        device_id: str,
        action: str,
        params: Optional[Dict[str, Any]],
        timeout: float,
    ) -> Dict[str, Any]:
        # Look the device up again: it may have reconnected while queued.
        dev = await self.registry.get(device_id)
        if not dev:
            return error_result(
                ErrorCodes.DEVICE_DISCONNECTED,
                f"Device '{device_id}' disconnected while the command was queued.",
            )
        ok, reason = self._device_reachable(dev)
        if not ok:
            return error_result(ErrorCodes.DEVICE_OFFLINE, reason)

        conn = dev.connection
        pending = await self.sessions.create(
            device_id, action, connection=conn, timeout=timeout
        )
        cmd = CommandMessage(
            request_id=pending.request_id,
            action=action,
            params=params or {},
            timeout_ms=int(timeout * 1000),
        )
        logger.debug("-> %s %s [%s] params=%s", device_id, action, pending.request_id, params)
        try:
            await conn.send_json(cmd)
        except Exception as e:
            await self.sessions.complete(pending.request_id, success=False)
            result = error_result(ErrorCodes.DEVICE_DISCONNECTED, f"Write failed: {e}")
        else:
            result = await self.sessions.wait(pending, timeout=timeout)
        result["request_id"] = pending.request_id
        return result

    @staticmethod
    def _attach_timing(result: Dict[str, Any], queue_ms: int, total_s: float) -> None:
        data = result.get("data") if isinstance(result.get("data"), dict) else {}
        device = data.get("timing_ms") if isinstance(data.get("timing_ms"), dict) else {}
        result["timing"] = {
            "total_ms": _ms(total_s),
            "queue_ms": queue_ms,
            "device_ms": device.get("total"),
            "transfer_ms": data.pop("gateway_transfer_ms", None),
            "device_detail_ms": device or None,
        }

    @staticmethod
    def _log_result(device_id: str, action: str, result: Dict[str, Any]) -> None:
        t = result.get("timing") or {}
        image = result.get("image")
        status = "OK" if result.get("success") else (result.get("error") or {}).get("code")

        def ms(key: str) -> str:
            return "-" if t.get(key) is None else f"{t[key]}ms"

        line = (
            f"{device_id} {action} [{result.get('request_id', '-')}] {status} "
            f"total={ms('total_ms')} queue={ms('queue_ms')} "
            f"device={ms('device_ms')} transfer={ms('transfer_ms')}"
        )
        if image:
            line += f" jpeg={len(image)}B"
        if result.get("success"):
            logger.info(line)
        else:
            logger.warning("%s: %s", line, (result.get("error") or {}).get("message"))

    async def status(self, device_id: str, timeout: float = 5.0) -> Dict[str, Any]:
        """Live status from the phone (state, battery, thermal, stream)."""
        return await self.send_command(device_id, "get_status", timeout=timeout)

    async def capture(
        self,
        device_id: str,
        camera_id: Optional[str] = None,
        width: Optional[int] = None,
        height: Optional[int] = None,
        max_dimension: Optional[int] = None,
        jpeg_quality: int = 90,
        zoom_ratio: Optional[float] = None,
        torch: Optional[bool] = None,
        flash_mode: Optional[str] = None,
        focus_mode: Optional[str] = None,
        exposure_compensation: Optional[int] = None,
        preset: Optional[str] = None,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        focus_x: Optional[float] = None,
        focus_y: Optional[float] = None,
        privacy_blur: Optional[bool] = None,
        timeout: float = 45.0,
        keep: Optional[bool] = None,
        focus_on_crop: Optional[bool] = None,
        ensure_sharp: Optional[bool] = None,
        stack: Optional[int] = None,
    ) -> Dict[str, Any]:
        """Capture a still. width/height/max_dimension are an upper bound; the
        phone downsizes while keeping the aspect ratio and never upscales.

        preset: optional named profile applied on the phone before explicit
        params (general | document | macro | low_light). Explicit args win.

        crop_*: optional normalized ROI (0..1, upright coords). Cropped on the
        phone before JPEG encode so only the region is transferred. When set,
        max_dimension applies to the cropped region.

        focus_x/focus_y: optional normalized point (0..1, upright coords) to
        focus and meter on before the shot. Both must be set together.

        keep: request the full-resolution JPEG, cache it, and return a small
        display copy plus a capture_id for later local zooms.

        focus_on_crop / ensure_sharp / stack (2-8): phone-side clarity options
        (feature "clarity"); see the camera_capture tool.
        """
        params: Dict[str, Any] = {"quality": max(1, min(100, int(jpeg_quality)))}
        size_limits = () if keep else (("width", width), ("height", height))
        for name, value in size_limits:
            if value is not None:
                if int(value) <= 0:
                    return error_result(
                        ErrorCodes.INVALID_ARGUMENT, f"{name} must be positive"
                    )
                params[name] = int(value)
        if max_dimension is not None and not keep:
            if int(max_dimension) <= 0:
                return error_result(
                    ErrorCodes.INVALID_ARGUMENT, "max_dimension must be positive"
                )
            params["max_dimension"] = int(max_dimension)
        if camera_id is not None:
            params["camera_id"] = str(camera_id)
        if zoom_ratio is not None:
            params["zoom_ratio"] = float(zoom_ratio)
        if torch is not None:
            params["torch"] = bool(torch)
        if flash_mode is not None:
            params["flash_mode"] = flash_mode
        if focus_mode is not None:
            params["focus_mode"] = focus_mode
        if exposure_compensation is not None:
            params["exposure_compensation"] = int(exposure_compensation)
        if preset is not None and str(preset).strip():
            params["preset"] = str(preset).strip().lower()
        crop_vals = {
            "crop_x": crop_x,
            "crop_y": crop_y,
            "crop_w": crop_w,
            "crop_h": crop_h,
        }
        if any(v is not None for v in crop_vals.values()):
            for k, v in crop_vals.items():
                if v is None:
                    return error_result(
                        ErrorCodes.INVALID_ARGUMENT,
                        "crop_x, crop_y, crop_w, crop_h must all be set together",
                    )
                params[k] = float(v)
        if focus_x is not None or focus_y is not None:
            if focus_x is None or focus_y is None:
                return error_result(
                    ErrorCodes.INVALID_ARGUMENT, "focus_x and focus_y must be set together"
                )
            fx, fy = float(focus_x), float(focus_y)
            if not (0.0 <= fx <= 1.0 and 0.0 <= fy <= 1.0):
                return error_result(
                    ErrorCodes.INVALID_ARGUMENT, "focus_x / focus_y must be in [0,1]"
                )
            params["focus_x"] = fx
            params["focus_y"] = fy
        if privacy_blur:
            params["privacy_blur"] = True
        if focus_on_crop:
            params["focus_on_crop"] = True
        if ensure_sharp:
            params["ensure_sharp"] = True
        if stack is not None and int(stack) != 1:
            if not 2 <= int(stack) <= 8:
                return error_result(ErrorCodes.INVALID_ARGUMENT, "stack must be 1-8")
            params["stack"] = int(stack)

        result = await self.send_command(
            device_id, "capture", params=params, timeout=timeout, was_capture=True
        )
        if not keep or not result.get("success"):
            return result
        full_jpeg = result.get("image")
        if not full_jpeg:
            return error_result(ErrorCodes.CAPTURE_FAILED, "capture returned no JPEG to keep")
        try:
            display, width, height, full_width, full_height = preview_jpeg(
                full_jpeg, int(max_dimension) if max_dimension else 1600
            )
            capture_id = self.capture_cache.put(
                device_id, full_jpeg, {**(result.get("data") or {}), "device_id": device_id}
            )
        except ValueError as exc:
            return error_result(ErrorCodes.INVALID_ARGUMENT, str(exc))
        except OSError as exc:
            return error_result(ErrorCodes.CAPTURE_FAILED, f"invalid JPEG from phone: {exc}")
        result["image"] = display
        result["data"] = {
            **(result.get("data") or {}),
            "width": width,
            "height": height,
            "capture_id": capture_id,
            "full_width": full_width,
            "full_height": full_height,
            "full_bytes": len(full_jpeg),
            "kept": True,
        }
        return result

    async def zoom(
        self,
        capture_id: str,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        max_dimension: int = 1600,
        jpeg_quality: int = 90,
        original: bool = False,
    ) -> Dict[str, Any]:
        """Return a native-pixel crop from one cached still; never contact the phone."""
        started = time.monotonic()
        cached = self.capture_cache.get(capture_id)
        if cached is None:
            return error_result(
                ErrorCodes.INVALID_ARGUMENT, f"unknown or expired capture_id {capture_id!r}"
            )
        jpeg, meta = cached
        try:
            crop = (0.0, 0.0, 1.0, 1.0) if original else normalized_crop(
                crop_x, crop_y, crop_w, crop_h
            )
            image, width, height, source_width, source_height = zoom_jpeg(
                jpeg, crop, int(max_dimension), int(jpeg_quality), original=original
            )
        except (TypeError, ValueError) as exc:
            return error_result(ErrorCodes.INVALID_ARGUMENT, str(exc))
        except OSError as exc:
            return error_result(ErrorCodes.CAPTURE_FAILED, f"invalid cached JPEG: {exc}")
        x, y, w, h = crop
        return {
            "success": True,
            "data": {
                "capture_id": capture_id,
                "device_id": meta.get("device_id"),
                "width": width,
                "height": height,
                "crop": {"x": x, "y": y, "w": w, "h": h},
                "source_width": source_width,
                "source_height": source_height,
            },
            "image": image,
            "timing": {"total_ms": _ms(time.monotonic() - started)},
        }

    async def preview(
        self,
        device_id: str,
        max_dimension: int = 640,
        jpeg_quality: int = 70,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        privacy_blur: Optional[bool] = None,
        timeout: float = 15.0,
    ) -> Dict[str, Any]:
        """Fast low-resolution frame.

        1. A fresh frame from an active stream (no camera work at all) when no crop.
        2. A frame from the phone's live analysis pipeline (no shutter, ~100 ms).
        3. Fallback for older apps / unsupported cameras: a small still capture.
        """
        max_dimension = int(streams.clamp(int(max_dimension), 160, 1280))
        quality = max(1, min(100, int(jpeg_quality)))
        crop_params: Dict[str, float] = {}
        crop_vals = {
            "crop_x": crop_x,
            "crop_y": crop_y,
            "crop_w": crop_w,
            "crop_h": crop_h,
        }
        if any(v is not None for v in crop_vals.values()):
            for k, v in crop_vals.items():
                if v is None:
                    return error_result(
                        ErrorCodes.INVALID_ARGUMENT,
                        "crop_x, crop_y, crop_w, crop_h must all be set together",
                    )
                crop_params[k] = float(v)

        # Stream cache is full-frame and never blurred; skip it when a crop
        # or face blur is requested.
        if not crop_params and not privacy_blur:
            st = self._streams.get(device_id)
            if st is not None and st.latest is not None:
                if time.monotonic() - st.latest.received_at <= PREVIEW_FROM_STREAM_MAX_AGE_S:
                    st.last_fetch_at = time.monotonic()
                    result = st.frame_result(st.latest)
                    result["data"]["source"] = "stream"
                    result["timing"] = {"total_ms": 0, "queue_ms": 0}
                    return result

        dev = await self.registry.get(device_id)
        features = (dev.capabilities.get("features") if dev else None) or []
        if "preview_frame" in features:
            params = {"max_dimension": max_dimension, "quality": quality, **crop_params}
            if privacy_blur:
                params["privacy_blur"] = True
            result = await self.send_command(
                device_id,
                "preview_frame",
                params=params,
                timeout=timeout,
            )
            code = (result.get("error") or {}).get("code")
            if result.get("success") or code not in (
                ErrorCodes.UNKNOWN_ACTION,
                ErrorCodes.UNSUPPORTED_CONTROL,
            ):
                if result.get("success") and isinstance(result.get("data"), dict):
                    result["data"].setdefault("source", "preview_frame")
                return result
            logger.info("preview_frame unavailable on %s (%s); using capture", device_id, code)

        result = await self.capture(
            device_id,
            max_dimension=max_dimension,
            jpeg_quality=quality,
            crop_x=crop_x,
            crop_y=crop_y,
            crop_w=crop_w,
            crop_h=crop_h,
            privacy_blur=privacy_blur,
            timeout=timeout + 10,
        )
        if result.get("success") and isinstance(result.get("data"), dict):
            result["data"].setdefault("source", "capture")
        return result


    async def analyze(
        self,
        device_id: str,
        max_dimension: int = 1280,
        jpeg_quality: int = 85,
        still: bool = False,
        include_image: bool = False,
        ocr: bool = True,
        barcodes: bool = True,
        stats: bool = True,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        detect: Optional[List[str]] = None,
        privacy_blur: Optional[bool] = None,
        timeout: float = 30.0,
    ) -> Dict[str, Any]:
        """Run on-device OCR / barcode / image-stats analysis on the phone.

        Returns structured JSON (text blocks with boxes, barcodes, exposure
        hints). By default no image payload is transferred.
        """
        max_dimension = int(streams.clamp(int(max_dimension), 320, 2560))
        params: Dict[str, Any] = {
            "max_dimension": max_dimension,
            "quality": max(1, min(100, int(jpeg_quality))),
            "still": bool(still),
            "include_image": bool(include_image),
            "ocr": bool(ocr),
            "barcodes": bool(barcodes),
            "stats": bool(stats),
        }
        crop_vals = {
            "crop_x": crop_x,
            "crop_y": crop_y,
            "crop_w": crop_w,
            "crop_h": crop_h,
        }
        if any(v is not None for v in crop_vals.values()):
            for k, v in crop_vals.items():
                if v is None:
                    return error_result(
                        ErrorCodes.INVALID_ARGUMENT,
                        "crop_x, crop_y, crop_w, crop_h must all be set together",
                    )
                params[k] = float(v)
        if detect:
            params["detect"] = [str(d) for d in detect]
        if privacy_blur:
            params["privacy_blur"] = True
        return await self.send_command(
            device_id, "analyze", params=params, timeout=timeout, was_capture=True
        )

    # ---- Streams ----

    async def stream_start(
        self,
        device_id: str,
        fps: float = 1.0,
        max_dimension: int = 640,
        jpeg_quality: int = 70,
        duration_s: float = 60.0,
        idle_timeout_s: float = 30.0,
        timeout: float = 15.0,
    ) -> Dict[str, Any]:
        fps = streams.clamp(float(fps), streams.MIN_FPS, streams.MAX_FPS)
        max_dimension = int(
            streams.clamp(int(max_dimension), streams.MIN_DIMENSION, streams.MAX_DIMENSION)
        )
        duration_s = streams.clamp(float(duration_s), streams.MIN_DURATION_S, streams.MAX_DURATION_S)
        idle_timeout_s = streams.clamp(float(idle_timeout_s), streams.MIN_IDLE_S, streams.MAX_IDLE_S)
        quality = max(1, min(100, int(jpeg_quality)))

        if device_id in self._streams:
            self._end_stream(device_id, "replaced by a new stream", notify_device=False)

        result = await self.send_command(
            device_id,
            "stream_start",
            params={
                "fps": fps,
                "max_dimension": max_dimension,
                "quality": quality,
                "duration_s": duration_s,
            },
            timeout=timeout,
        )
        if not result.get("success"):
            return result
        data = result.get("data") or {}
        stream_id = data.get("stream_id")
        dev = await self.registry.get(device_id)
        if not stream_id or dev is None or dev.connection is None:
            return error_result(ErrorCodes.INTERNAL_ERROR, "Phone did not return a stream_id")

        st = StreamState(
            device_id=device_id,
            stream_id=str(stream_id),
            connection=dev.connection,
            fps=float(data.get("fps", fps)),
            max_dimension=int(data.get("max_dimension", max_dimension)),
            duration_s=float(data.get("duration_s", duration_s)),
            idle_timeout_s=idle_timeout_s,
        )
        self._streams[device_id] = st
        self._last_stream_stop.pop(device_id, None)
        await self.registry.update_state(device_id, connection=dev.connection, stream_id=st.stream_id)
        logger.info(
            "Stream %s started on %s: %.1f fps, %d px, %.0fs, idle stop %.0fs",
            st.stream_id, device_id, st.fps, st.max_dimension, st.duration_s, idle_timeout_s,
        )
        result["data"] = {**data, **st.public()}
        return result

    async def stream_frame(
        self,
        device_id: str,
        after_sequence: Optional[int] = None,
        wait_s: float = 5.0,
    ) -> Dict[str, Any]:
        """Latest frame of the active stream.

        With after_sequence, wait (up to wait_s) for a frame newer than it.
        """
        st = self._streams.get(device_id)
        if st is None:
            last = self._last_stream_stop.get(device_id)
            hint = f" Last stream ended: {last}." if last else ""
            return error_result(
                ErrorCodes.STREAM_NOT_ACTIVE,
                f"No active stream on '{device_id}'.{hint} Call camera_stream_start.",
            )
        st.last_fetch_at = time.monotonic()
        wait_s = streams.clamp(float(wait_s), 0.0, 30.0)
        deadline = time.monotonic() + wait_s
        while True:
            frame = st.latest
            if frame is not None and (after_sequence is None or frame.sequence > after_sequence):
                st.last_fetch_at = time.monotonic()
                return st.frame_result(frame)
            if st.stopped_reason is not None:
                return error_result(
                    ErrorCodes.STREAM_NOT_ACTIVE, f"Stream ended: {st.stopped_reason}"
                )
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return error_result(
                    ErrorCodes.REQUEST_TIMEOUT,
                    f"No new stream frame within {wait_s:.1f}s "
                    f"(frames received so far: {st.frames_received}).",
                )
            await st.wait_change(remaining)

    async def stream_stop(self, device_id: str) -> Dict[str, Any]:
        """Stop the stream. Idempotent: succeeds when nothing is streaming."""
        st = self._streams.get(device_id)
        stream_id = st.stream_id if st else None
        info = st.public() if st else None
        self._end_stream(device_id, "stopped by request", notify_device=False)
        dev = await self.registry.get(device_id)
        device_reply: Any = None
        if dev is not None:
            reply = await self.send_command(
                device_id, "stream_stop", params={"stream_id": stream_id}, timeout=5.0
            )
            device_reply = reply.get("data") if reply.get("success") else reply.get("error")
        return {
            "success": True,
            "data": {"was_active": st is not None, "stream": info, "device": device_reply},
            "error": None,
            "image": None,
        }

    def _end_stream(self, device_id: str, reason: str, notify_device: bool) -> None:
        st = self._streams.pop(device_id, None)
        if st is None:
            return
        st.stop(reason)
        self._last_stream_stop[device_id] = reason
        logger.info(
            "Stream %s on %s ended (%s) after %d frames",
            st.stream_id, device_id, reason, st.frames_received,
        )
        self._spawn(self.registry.update_state(device_id, connection=st.connection, clear_stream=True))
        if notify_device:
            self._spawn(
                self.send_command(
                    device_id, "stream_stop", params={"stream_id": st.stream_id}, timeout=5.0
                )
            )


def _iso_local(epoch_ms: float) -> str:
    """Local-time ISO 8601 with milliseconds and UTC offset."""
    from datetime import datetime

    return datetime.fromtimestamp(epoch_ms / 1000).astimezone().isoformat(timespec="milliseconds")
