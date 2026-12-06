"""camera_probe / camera_burst / camera_wait / camera_ml / camera_cutout with a fake backend."""

import asyncio
import io
from typing import Any, Dict, List, Optional

from PIL import Image

from android_camera_mcp.mcp_server.tools import create_mcp_server

NEW_FEATURES = ["probe", "burst", "wait_change", "wait_hands", "ml", "cutout", "privacy_blur", "settings"]


def _jpeg() -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (64, 48), (40, 90, 160)).save(buf, format="JPEG")
    return buf.getvalue()


class FakeBackend:
    def __init__(self, features: List[str], replies: Optional[Dict[str, Dict[str, Any]]] = None):
        self.features = features
        self.replies = replies or {}
        self.commands: List[tuple] = []

    async def get_device(self, device_id: str) -> Dict[str, Any]:
        return {"device_id": device_id, "camera_id": "0", "capabilities": {"controls": [], "features": self.features}}

    async def send_command(self, device_id: str, action: str, params=None, timeout: float = 10.0):
        self.commands.append((action, dict(params or {}), timeout))
        reply = self.replies.get(action, {})
        return {"success": True, "request_id": "r1", "data": dict(reply.get("data", {})), "image": reply.get("image")}


def _call(backend: FakeBackend, tool: str, args: Dict[str, Any], tmp_path=None) -> str:
    mcp = create_mcp_server(backend, save_root=tmp_path) if tmp_path else create_mcp_server(backend)
    result = asyncio.run(mcp.call_tool(tool, args))
    content = result[0] if isinstance(result, tuple) else result
    return "\n".join(getattr(c, "text", "") for c in content)


PROBE_DATA = {
    "frames": 150, "duration_ms": 4990, "fps": 30.0, "camera_id": "0",
    "rois": [{"id": "led", "box": {"x": 0.1, "y": 0.2, "w": 0.05, "h": 0.05}, "state": "blinking",
              "color": "red", "frequency_hz": 1.02, "duty": 0.5, "period_ms": 980.0, "period_jitter_ms": 12.0,
              "lit": None, "brightness": {"mean": 120, "min": 30, "max": 210}, "edges_ms": [100, 590],
              "warnings": []}],
}


def test_probe_sends_regions_and_formats_result():
    b = FakeBackend(NEW_FEATURES, {"probe": {"data": PROBE_DATA}})
    text = _call(b, "camera_probe", {"device_id": "d", "regions": [{"id": "led", "x": 0.1, "y": 0.2, "w": 0.05, "h": 0.05}], "duration_s": 5})
    action, params, timeout = b.commands[0]
    assert action == "probe"
    assert params["rois"] == [{"id": "led", "x": 0.1, "y": 0.2, "w": 0.05, "h": 0.05}]
    assert params["duration_s"] == 5
    assert timeout > 5
    assert "led" in text and "blinking" in text and "1.02 Hz" in text and "duty 50%" in text


def test_probe_accepts_grid_cells():
    b = FakeBackend(NEW_FEATURES, {"probe": {"data": PROBE_DATA}})
    _call(b, "camera_probe", {"device_id": "d", "regions": [{"cell": "B2"}], "grid": "4x4"})
    roi = b.commands[0][1]["rois"][0]
    assert roi == {"id": "roi1", "x": 0.25, "y": 0.25, "w": 0.25, "h": 0.25}


def test_probe_validates_and_respects_old_apps():
    b = FakeBackend(NEW_FEATURES)
    assert "INVALID_ARGUMENT" in _call(b, "camera_probe", {"device_id": "d", "regions": [{"x": 0.9, "y": 0.9, "w": 0.5, "h": 0.5}]})
    assert "INVALID_ARGUMENT" in _call(b, "camera_probe", {"device_id": "d", "regions": []})
    old = FakeBackend(["preview_frame", "stream"])
    assert "UNSUPPORTED" in _call(old, "camera_probe", {"device_id": "d", "regions": [{"x": 0, "y": 0, "w": 0.1, "h": 0.1}]})
    assert b.commands == [] and old.commands == []


def test_burst_returns_sheet_and_saves(tmp_path):
    data = {"width": 64, "height": 48, "camera_id": "0", "frames": 4, "cols": 2, "rows": 2, "fps": 5.0,
            "frame_times_ms": [0, 200, 400, 600]}
    b = FakeBackend(NEW_FEATURES, {"burst": {"data": data, "image": _jpeg()}})
    text = _call(b, "camera_burst", {"device_id": "d", "frames": 4, "fps": 5, "crop_cell": "A1", "grid": "2x2", "save_to": "burst.jpg"}, tmp_path)
    action, params, _ = b.commands[0]
    assert action == "burst" and params["frames"] == 4
    assert (params["crop_x"], params["crop_y"], params["crop_w"], params["crop_h"]) == (0.0, 0.0, 0.5, 0.5)
    assert "frame times ms: [0, 200, 400, 600]" in text
    assert (tmp_path / "burst.jpg").read_bytes() == _jpeg()


def test_wait_change_numbers_only():
    data = {"triggered": True, "reason": "changed", "elapsed_ms": 1234, "changed_fraction": 0.042,
            "max_changed_fraction": 0.05, "frames": 40, "changed_box": {"x": 0.2, "y": 0.3, "w": 0.1, "h": 0.1},
            "camera_moving": False}
    b = FakeBackend(NEW_FEATURES, {"wait_change": {"data": data}})
    text = _call(b, "camera_wait", {"device_id": "d", "mode": "change", "x": 0.1, "y": 0.1, "w": 0.5, "h": 0.5, "include_image": False, "timeout_s": 10})
    action, params, timeout = b.commands[0]
    assert action == "wait_change" and params["mode"] == "change" and params["w"] == 0.5
    assert timeout >= 10
    assert "changed after 1234 ms" in text and "4.2%" in text


def test_wait_hand_modes_need_the_feature_and_pass_gesture():
    data = {"triggered": True, "reason": "gesture", "elapsed_ms": 900, "checks": 7,
            "hands": [{"handedness": "Right", "gesture": "Thumb_Up", "pointing": False}]}
    b = FakeBackend(NEW_FEATURES, {"wait_change": {"data": data}})
    text = _call(b, "camera_wait", {"device_id": "d", "mode": "gesture", "gesture": "Thumb_Up", "include_image": False})
    assert b.commands[0][1]["gesture"] == "Thumb_Up"
    assert "gesture=Thumb_Up" in text
    old = FakeBackend(["probe", "burst", "wait_change"])
    assert "UNSUPPORTED" in _call(old, "camera_wait", {"device_id": "d", "mode": "pointing"})
    assert "INVALID_ARGUMENT" in _call(b, "camera_wait", {"device_id": "d", "mode": "dance"})


def test_camera_ml_status_and_enable():
    status = {"tier": "high", "device": {"soc": "SDM845", "ram_mb": 7600, "gpu": "Adreno (TM) 630", "gles": 32},
              "always_blur_faces": False,
              "models": [{"id": "gestures", "title": "Hands", "enabled": True, "state": "ready", "size_mb": 8.4,
                          "recommended": True, "benchmark": {"backend": "gpu", "p50_ms": 21.5}}]}
    b = FakeBackend(NEW_FEATURES, {"ml": {"data": status}})
    text = _call(b, "camera_ml", {"device_id": "d"})
    assert b.commands[0][1] == {"op": "status"}
    assert "tier high" in text and "gestures: ON" in text and "gpu 21.5 ms" in text
    _call(b, "camera_ml", {"device_id": "d", "action": "enable", "model": "Gestures"})
    action, params, timeout = b.commands[1]
    assert params == {"op": "enable", "model": "gestures"} and timeout >= 60
    assert "INVALID_ARGUMENT" in _call(b, "camera_ml", {"device_id": "d", "action": "enable"})
    assert "INVALID_ARGUMENT" in _call(b, "camera_ml", {"device_id": "d", "action": "explode", "model": "faces"})


def test_cutout_from_cell_centre(tmp_path):
    data = {"width": 64, "height": 48, "camera_id": "0", "object_box": {"x": 0.3, "y": 0.3, "w": 0.2, "h": 0.2},
            "area_fraction": 0.04, "segment_ms": 80}
    b = FakeBackend(NEW_FEATURES, {"cutout": {"data": data, "image": _jpeg()}})
    text = _call(b, "camera_cutout", {"device_id": "d", "cell": "B2", "grid": "4x4", "background": "blur"}, tmp_path)
    action, params, _ = b.commands[0]
    assert action == "cutout"
    assert abs(params["x"] - 0.375) < 1e-9 and abs(params["y"] - 0.375) < 1e-9
    assert params["background"] == "blur"
    assert "object box 0.3,0.3 0.2x0.2" in text
    assert "INVALID_ARGUMENT" in _call(b, "camera_cutout", {"device_id": "d"})


def test_privacy_blur_is_refused_by_old_apps():
    old = FakeBackend(["preview_frame", "stream"])
    text = _call(old, "camera_burst", {"device_id": "d", "privacy_blur": True})
    assert "UNSUPPORTED" in text


class ImageBackend(FakeBackend):
    """Adds the capture / analyze surface used by the image tools."""

    def __init__(self, features, analyze_data=None):
        super().__init__(features)
        self.captures: List[Dict[str, Any]] = []
        self.analyzes: List[Dict[str, Any]] = []
        self.analyze_data = analyze_data or {}

    async def capture(self, device_id: str, **kwargs):
        self.captures.append({k: v for k, v in kwargs.items() if v is not None})
        return {"success": True, "request_id": "c", "data": {"width": 64, "height": 48, "camera_id": "0"}, "image": _jpeg()}

    async def analyze(self, device_id: str, **kwargs):
        self.analyzes.append({k: v for k, v in kwargs.items() if v is not None})
        return {"success": True, "request_id": "a", "data": dict(self.analyze_data)}


def test_privacy_blur_capture_fails_closed_on_old_apps():
    old = ImageBackend(["preview_frame"])
    text = _call(old, "camera_capture", {"device_id": "d", "privacy_blur": True})
    assert "UNSUPPORTED" in text and "privacy_blur" in text
    assert old.captures == []
    new = ImageBackend(NEW_FEATURES)
    _call(new, "camera_capture", {"device_id": "d", "privacy_blur": True})
    assert new.captures[0]["privacy_blur"] is True


def test_analyze_detect_is_forwarded_and_formatted():
    data = {"width": 640, "height": 480, "source": "preview_frame", "summary": "ok",
            "hands": [{"handedness": "Left", "gesture": "Thumb_Up", "gesture_score": 0.71, "pointing": False,
                       "index_tip": {"x": 0.4, "y": 0.3}, "box": {"x": 0.3, "y": 0.2, "w": 0.2, "h": 0.3}}],
            "objects": [{"label": "cup", "score": 0.6, "box": {"x": 0.1, "y": 0.1, "w": 0.1, "h": 0.1}}]}
    b = ImageBackend(NEW_FEATURES, analyze_data=data)
    text = _call(b, "camera_analyze", {"device_id": "d", "detect": ["hands", "objects"], "ocr": False})
    assert b.analyzes[0]["detect"] == ["hands", "objects"]
    assert "gesture=Thumb_Up" in text and "Object cup" in text
    old = ImageBackend(["preview_frame"])
    assert "UNSUPPORTED" in _call(old, "camera_analyze", {"device_id": "d", "detect": ["hands"]})
    assert old.analyzes == []


def _png() -> bytes:
    buf = io.BytesIO()
    Image.new("RGBA", (32, 24), (200, 120, 40, 128)).save(buf, format="PNG")
    return buf.getvalue()


def test_cutout_selection_modes_and_png(tmp_path):
    data = {"width": 32, "height": 24, "camera_id": "0", "mime_type": "image/png",
            "object_box": {"x": 0.25, "y": 0.25, "w": 0.25, "h": 0.25}, "area_fraction": 0.05,
            "background": "transparent", "source_width": 4032, "source_height": 3024, "segment_ms": 120, "refine_ms": 80}
    b = FakeBackend(NEW_FEATURES, {"cutout": {"data": data, "image": _png()}})
    mcp = create_mcp_server(b, save_root=tmp_path)
    result = asyncio.run(mcp.call_tool("camera_cutout", {"device_id": "d", "box_cell": "B2:B2", "grid": "4x4", "save_to": "cut/part.png"}))
    content = result[0] if isinstance(result, tuple) else result
    assert b.commands[0][1]["box"] == {"x": 0.25, "y": 0.25, "w": 0.25, "h": 0.25}
    images = [c for c in content if getattr(c, "type", "") == "image"]
    assert images and images[0].mimeType == "image/png"
    assert "PNG" in content[0].text and "saved to cut/part.png" in content[0].text and "from a 4032x3024 capture" in content[0].text
    assert (tmp_path / "cut" / "part.png").read_bytes() == _png()

    _call(b, "camera_cutout", {"device_id": "d", "label": "cup"})
    assert b.commands[1][1]["label"] == "cup"
    _call(b, "camera_cutout", {"device_id": "d", "from_pointing": True})
    assert b.commands[2][1]["from_pointing"] is True and b.commands[2][2] >= 90
    _call(b, "camera_cutout", {"device_id": "d", "x": 0.5, "y": 0.5, "max_dimension": 0})
    assert b.commands[3][1]["max_dimension"] == 0 and "background" not in b.commands[3][1]
    n = len(b.commands)
    assert "exactly one" in _call(b, "camera_cutout", {"device_id": "d", "x": 0.5, "y": 0.5, "label": "cup"})
    assert "INVALID_ARGUMENT" in _call(b, "camera_cutout", {"device_id": "d", "box": {"x": 0.9, "y": 0.9, "w": 0.5, "h": 0.5}})
    assert "INVALID_ARGUMENT" in _call(b, "camera_cutout", {"device_id": "d", "x": 0.5, "y": 0.5, "background": "rainbow"})
    assert len(b.commands) == n


def test_png_saved_with_jpg_name_is_refused_but_image_returned(tmp_path):
    data = {"width": 32, "height": 24, "camera_id": "0", "mime_type": "image/png", "object_box": {}}
    b = FakeBackend(NEW_FEATURES, {"cutout": {"data": data, "image": _png()}})
    text = _call(b, "camera_cutout", {"device_id": "d", "x": 0.5, "y": 0.5, "save_to": "part.jpg"}, tmp_path)
    assert "save failed" in text and ".png" in text
    assert not (tmp_path / "part.jpg").exists()
