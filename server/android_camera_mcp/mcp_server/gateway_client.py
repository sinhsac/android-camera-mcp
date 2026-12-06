"""Client for the gateway's local control API (see gateway/api.py).

Exposes the same async methods as GatewayServer, so the MCP tools do not
care whether they talk to a gateway in another process.
"""

from __future__ import annotations

import asyncio
import base64
import itertools
import json
import logging
import struct
import time
from typing import Any, Dict, List, Optional

from ..protocol.framing import FrameEncoder, MessageKind

logger = logging.getLogger("mcp_camera.client")

API_MAX_FRAME_SIZE = 64 * 1024 * 1024
# Extra time on top of the device command timeout for local hops.
_TIMEOUT_MARGIN_S = 10.0


class GatewayUnavailable(Exception):
    """The gateway daemon is not running or not reachable."""


class GatewayClient:
    def __init__(self, host: str = "127.0.0.1", port: int = 8766, connect_timeout: float = 3.0):
        self.host = host
        self.port = port
        self.connect_timeout = connect_timeout
        self._ids = itertools.count(1)

    async def _call(self, method: str, params: Dict[str, Any], timeout: float) -> Any:
        t0 = time.monotonic()
        try:
            reader, writer = await asyncio.wait_for(
                asyncio.open_connection(self.host, self.port, limit=1024 * 1024),
                timeout=self.connect_timeout,
            )
        except (OSError, asyncio.TimeoutError) as e:
            raise GatewayUnavailable(
                f"Cannot reach the camera gateway at {self.host}:{self.port} ({e}). "
                "Start it with: python main.py gateway"
            ) from e

        req_id = next(self._ids)
        req = {"id": req_id, "method": method, "params": params}
        try:
            writer.write(
                FrameEncoder.encode_json(
                    json.dumps(req, separators=(",", ":")).encode("utf-8"),
                    max_size=API_MAX_FRAME_SIZE,
                )
            )
            await writer.drain()
            resp = await asyncio.wait_for(self._read_one(reader), timeout=timeout)
        except asyncio.TimeoutError as e:
            raise GatewayUnavailable(
                f"Gateway did not answer '{method}' within {timeout:.0f}s"
            ) from e
        except (OSError, EOFError, asyncio.IncompleteReadError) as e:
            raise GatewayUnavailable(f"Gateway connection failed: {e}") from e
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

        logger.debug(
            "API %s id=%s answered in %d ms", method, req_id, (time.monotonic() - t0) * 1000
        )
        if not resp.get("ok"):
            err = resp.get("error") or {}
            raise RuntimeError(err.get("message", "gateway API error"))
        return resp.get("result")

    @staticmethod
    async def _read_one(reader: asyncio.StreamReader) -> Dict[str, Any]:
        # Read exactly one frame: header, then the whole body in one call.
        header = await reader.readexactly(4)
        (length,) = struct.unpack(">I", header)
        if length == 0 or length > API_MAX_FRAME_SIZE:
            raise EOFError(f"invalid frame length from gateway: {length}")
        body = await reader.readexactly(length)
        if body[0] != MessageKind.JSON:
            raise EOFError("unexpected frame kind from gateway")
        return json.loads(body[1:].decode("utf-8"))

    @staticmethod
    def _decode_result(result: Dict[str, Any]) -> Dict[str, Any]:
        b64 = result.pop("image_b64", None)
        result["image"] = base64.b64decode(b64) if b64 else None
        return result

    # ---- Same surface as GatewayServer ----

    async def list_devices(self) -> List[Dict[str, Any]]:
        return await self._call("list_devices", {}, timeout=_TIMEOUT_MARGIN_S)

    async def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        return await self._call(
            "get_device", {"device_id": device_id}, timeout=_TIMEOUT_MARGIN_S
        )

    async def status(self, device_id: str) -> Dict[str, Any]:
        result = await self._call(
            "status", {"device_id": device_id}, timeout=5.0 + _TIMEOUT_MARGIN_S
        )
        return self._decode_result(result)

    async def capture(self, device_id: str, timeout: float = 45.0, **kwargs: Any) -> Dict[str, Any]:
        params = {k: v for k, v in kwargs.items() if v is not None}
        params["device_id"] = device_id
        params["timeout"] = timeout
        result = await self._call("capture", params, timeout=timeout + _TIMEOUT_MARGIN_S)
        return self._decode_result(result)

    async def zoom(self, capture_id: str, **kwargs: Any) -> Dict[str, Any]:
        params = {k: v for k, v in kwargs.items() if v is not None}
        params["capture_id"] = capture_id
        result = await self._call("zoom", params, timeout=_TIMEOUT_MARGIN_S)
        return self._decode_result(result)

    async def analyze(self, device_id: str, timeout: float = 30.0, **kwargs: Any) -> Dict[str, Any]:
        params = {k: v for k, v in kwargs.items() if v is not None}
        params["device_id"] = device_id
        params["timeout"] = timeout
        result = await self._call("analyze", params, timeout=timeout + _TIMEOUT_MARGIN_S)
        return self._decode_result(result)

    async def preview(
        self,
        device_id: str,
        max_dimension: int = 640,
        jpeg_quality: int = 70,
        timeout: float = 15.0,
        **kwargs: Any,
    ) -> Dict[str, Any]:
        params = {
            "device_id": device_id,
            "max_dimension": max_dimension,
            "jpeg_quality": jpeg_quality,
            "timeout": timeout,
        }
        for k, v in kwargs.items():
            if v is not None:
                params[k] = v
        result = await self._call(
            "preview",
            params,
            # preview may fall back to a capture with timeout + 10s
            timeout=timeout + 10.0 + _TIMEOUT_MARGIN_S,
        )
        return self._decode_result(result)

    async def stream_start(self, device_id: str, **kwargs: Any) -> Dict[str, Any]:
        params = {k: v for k, v in kwargs.items() if v is not None}
        params["device_id"] = device_id
        result = await self._call("stream_start", params, timeout=15.0 + _TIMEOUT_MARGIN_S)
        return self._decode_result(result)

    async def stream_frame(
        self, device_id: str, after_sequence: Optional[int] = None, wait_s: float = 5.0
    ) -> Dict[str, Any]:
        result = await self._call(
            "stream_frame",
            {"device_id": device_id, "after_sequence": after_sequence, "wait_s": wait_s},
            timeout=wait_s + _TIMEOUT_MARGIN_S,
        )
        return self._decode_result(result)

    async def stream_stop(self, device_id: str) -> Dict[str, Any]:
        result = await self._call(
            "stream_stop", {"device_id": device_id}, timeout=5.0 + _TIMEOUT_MARGIN_S
        )
        return self._decode_result(result)

    async def send_command(
        self,
        device_id: str,
        action: str,
        params: Optional[Dict[str, Any]] = None,
        timeout: float = 30.0,
    ) -> Dict[str, Any]:
        result = await self._call(
            "send_command",
            {
                "device_id": device_id,
                "action": action,
                "params": params or {},
                "timeout": timeout,
            },
            timeout=timeout + _TIMEOUT_MARGIN_S,
        )
        return self._decode_result(result)
