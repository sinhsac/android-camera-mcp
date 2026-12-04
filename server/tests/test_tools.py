"""MCP tool behaviour with a fake gateway backend (no sockets)."""

import asyncio
from typing import Any, Dict, List, Optional

from android_camera_mcp.mcp_server.tools import create_mcp_server

ALL_CONTROLS = [
    "zoom", "torch", "flash", "autofocus", "focus_point", "manual_focus",
    "exposure", "manual_exposure", "ae_lock", "awb_lock", "antibanding",
]
OLD_APP_CONTROLS = ["zoom", "torch", "flash", "autofocus", "manual_focus", "exposure"]


class FakeBackend:
    def __init__(self, controls: List[str], reply: Optional[Dict[str, Any]] = None):
        self.controls = controls
        self.reply = reply or {}
        self.commands: List[tuple] = []
        self.captures: List[Dict[str, Any]] = []

    async def get_device(self, device_id: str) -> Optional[Dict[str, Any]]:
        return {"device_id": device_id, "camera_id": "0", "capabilities": {"controls": self.controls}}

    async def send_command(self, device_id: str, action: str, params=None, timeout: float = 10.0):
        self.commands.append((action, dict(params or {})))
        return {"success": True, "request_id": "req-1", "data": dict(self.reply)}

    async def capture(self, device_id: str, **kwargs: Any) -> Dict[str, Any]:
        self.captures.append({k: v for k, v in kwargs.items() if v is not None})
        return {
            "success": True,
            "request_id": "req-2",
            "data": {"width": 1, "height": 1, "camera_id": "0"},
            "image": b"\xff\xd8\xff\xd9",
        }


def _call(backend: FakeBackend, tool: str, args: Dict[str, Any]) -> str:
    mcp = create_mcp_server(backend)
    result = asyncio.run(mcp.call_tool(tool, args))
    content = result[0] if isinstance(result, tuple) else result
    return "\n".join(getattr(c, "text", "") for c in content)


def test_set_exposure_ev_only_keeps_legacy_message():
    backend = FakeBackend(OLD_APP_CONTROLS, reply={"exposure_compensation": 2})
    text = _call(backend, "camera_set_exposure", {"device_id": "d", "exposure_compensation": 2})
    assert backend.commands == [("set_exposure", {"exposure_compensation": 2})]
    assert "Exposure compensation set to 2" in text


def test_set_exposure_manual_sends_nanoseconds():
    reply = {
        "mode": "manual", "iso": 100, "exposure_time_ns": 2_000_000, "shutter": "1/500 s",
        "exposure_compensation": 0, "ae_lock": False, "awb_lock": True, "antibanding": "50hz",
    }
    backend = FakeBackend(ALL_CONTROLS, reply=reply)
    text = _call(
        backend,
        "camera_set_exposure",
        {"device_id": "d", "iso": 100, "exposure_time_ms": 2, "awb_lock": True, "antibanding": "50HZ"},
    )
    action, params = backend.commands[0]
    assert action == "set_exposure"
    assert params == {"iso": 100, "exposure_time_ns": 2_000_000, "awb_lock": True, "antibanding": "50hz"}
    assert "manual ISO 100, 1/500 s (2 ms)" in text
    assert "AWB lock on" in text and "antibanding 50hz" in text


def test_set_exposure_refuses_controls_an_old_app_does_not_report():
    backend = FakeBackend(OLD_APP_CONTROLS)
    text = _call(backend, "camera_set_exposure", {"device_id": "d", "iso": 200})
    assert "UNSUPPORTED_CONTROL" in text and "manual_exposure" in text
    assert backend.commands == []


def test_set_exposure_validates_arguments():
    backend = FakeBackend(ALL_CONTROLS)
    assert "INVALID_ARGUMENT" in _call(backend, "camera_set_exposure", {"device_id": "d", "mode": "auto", "iso": 100})
    assert "INVALID_ARGUMENT" in _call(backend, "camera_set_exposure", {"device_id": "d", "antibanding": "100hz"})
    assert "INVALID_ARGUMENT" in _call(backend, "camera_set_exposure", {"device_id": "d", "exposure_time_ms": 0})
    assert backend.commands == []


def test_set_exposure_unlock_needs_no_capability():
    backend = FakeBackend(OLD_APP_CONTROLS, reply={"mode": "auto", "exposure_compensation": 0})
    _call(backend, "camera_set_exposure", {"device_id": "d", "ae_lock": False})
    assert backend.commands == [("set_exposure", {"ae_lock": False})]


def test_set_focus_point_implies_auto():
    backend = FakeBackend(ALL_CONTROLS, reply={"mode": "auto", "focused": True})
    _call(backend, "camera_set_focus", {"device_id": "d", "x": 0.25, "y": 0.75})
    assert backend.commands == [("set_focus", {"mode": "auto", "x": 0.25, "y": 0.75})]


def test_set_focus_point_checks_capability_and_range():
    backend = FakeBackend(OLD_APP_CONTROLS)
    assert "UNSUPPORTED_CONTROL" in _call(backend, "camera_set_focus", {"device_id": "d", "x": 0.5, "y": 0.5})
    backend = FakeBackend(ALL_CONTROLS)
    assert "INVALID_ARGUMENT" in _call(backend, "camera_set_focus", {"device_id": "d", "x": 0.5})
    assert "INVALID_ARGUMENT" in _call(backend, "camera_set_focus", {"device_id": "d", "x": 1.5, "y": 0.5})
    assert backend.commands == []


def test_capture_forwards_focus_point():
    backend = FakeBackend(ALL_CONTROLS)
    _call(backend, "camera_capture", {"device_id": "d", "focus_x": 0.1, "focus_y": 0.9})
    assert backend.captures[0]["focus_x"] == 0.1
    assert backend.captures[0]["focus_y"] == 0.9


def test_capture_focus_point_on_old_app_is_refused():
    backend = FakeBackend(OLD_APP_CONTROLS)
    text = _call(backend, "camera_capture", {"device_id": "d", "focus_x": 0.1, "focus_y": 0.9})
    assert "UNSUPPORTED_CONTROL" in text
    assert backend.captures == []
