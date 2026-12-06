"""camera_target_* tools and target=true on other tools, with a fake backend."""

import asyncio
from typing import Any, Dict

from test_bench_tools import NEW_FEATURES, FakeBackend, _call, _jpeg

FEATURES = NEW_FEATURES + ["target"]

STATUS = {
    "active": True, "state": "ok", "score": 0.91, "box": {"x": 0.2, "y": 0.4, "w": 0.25, "h": 0.3},
    "center": {"x": 0.325, "y": 0.55}, "velocity_per_s": {"x": 0.05, "y": 0.0}, "tracking_fps": 24.5,
    "tracked_frames": 120, "follow_focus": True, "resegment": True, "resegments": 1,
    "trajectory": [[0, 0.3, 0.55], [5000, 0.325, 0.55]], "width": 64, "height": 48, "camera_id": "0",
}


def test_target_set_with_box_cell_returns_selection_frame():
    b = FakeBackend(FEATURES, {"target_set": {"data": STATUS, "image": _jpeg()}})
    text = _call(b, "camera_target_set", {"device_id": "d", "box_cell": "B2:C3", "grid": "4x4"})
    action, params, _ = b.commands[0]
    assert action == "target_set"
    assert params["box"] == {"x": 0.25, "y": 0.25, "w": 0.5, "h": 0.5}
    assert params["follow_focus"] is True and params["resegment"] is True
    assert "Selected. Target ok" in text and "tracking 24.5 fps" in text


def test_target_set_validation_and_old_apps():
    b = FakeBackend(FEATURES)
    assert "exactly one" in _call(b, "camera_target_set", {"device_id": "d"})
    assert "exactly one" in _call(b, "camera_target_set", {"device_id": "d", "x": 0.5, "y": 0.5, "label": "cup"})
    assert "INVALID_ARGUMENT" in _call(b, "camera_target_set", {"device_id": "d", "box": {"x": 0.9, "y": 0.9, "w": 0.3, "h": 0.3}})
    assert b.commands == []
    old = FakeBackend(NEW_FEATURES)
    assert "UNSUPPORTED" in _call(old, "camera_target_set", {"device_id": "d", "box": {"x": 0.1, "y": 0.1, "w": 0.2, "h": 0.2}})
    assert "UNSUPPORTED" in _call(old, "camera_capture", {"device_id": "d", "target": True})


def test_target_status_lost_and_inactive():
    lost = dict(STATUS, state="lost")
    b = FakeBackend(FEATURES, {"target_status": {"data": lost}})
    text = _call(b, "camera_target_status", {"device_id": "d"})
    assert "Target lost" in text and "LOST" in text and "path from 0.3,0.55" in text
    b2 = FakeBackend(FEATURES, {"target_status": {"data": {"active": False}}})
    assert "No target selected" in _call(b2, "camera_target_status", {"device_id": "d"})


def test_target_true_routes_to_phone():
    b = FakeBackend(FEATURES, {"capture": {"data": {"width": 64, "height": 48, "camera_id": "0"}, "image": _jpeg()},
                               "burst": {"data": {"width": 64, "height": 48, "frames": 4}, "image": _jpeg()},
                               "cutout": {"data": {"width": 64, "height": 48}, "image": _jpeg()},
                               "wait_change": {"data": {"reason": "changed", "elapsed_ms": 10}}})
    _call(b, "camera_capture", {"device_id": "d", "target": True, "isolate": True, "target_margin": 0.3, "max_dimension": 0})
    action, params, _ = b.commands[-1]
    assert action == "capture" and params["target"] is True and params["isolate"] is True
    assert params["target_margin"] == 0.3 and "max_dimension" not in params
    _call(b, "camera_burst", {"device_id": "d", "target": True, "frames": 4})
    assert b.commands[-1][0] == "burst" and b.commands[-1][1]["target"] is True
    _call(b, "camera_cutout", {"device_id": "d", "target": True})
    assert b.commands[-1][0] == "cutout" and b.commands[-1][1]["target"] is True
    _call(b, "camera_wait", {"device_id": "d", "target": True, "include_image": False})
    assert b.commands[-1][0] == "wait_change" and b.commands[-1][1]["target"] is True


def test_clip_returns_keyframes_and_saves_mp4(tmp_path):
    from android_camera_mcp.mcp_server.tools import create_mcp_server

    mp4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 32
    clip_data = {"width": 64, "height": 48, "camera_id": "0", "clip_id": "clip-ab12cd34", "frames": 90,
                 "duration_ms": 2990, "fps": 30.0, "video_width": 1280, "video_height": 960, "video_bytes": len(mp4),
                 "keyframe_times_ms": [0, 400, 800], "mp4_available": True}
    b = FakeBackend(FEATURES + ["clip"], {"clip": {"data": clip_data, "image": _jpeg()},
                                          "clip_get": {"data": {"mime_type": "video/mp4", "clip_id": "clip-ab12cd34"}, "image": mp4}})
    mcp = create_mcp_server(b, save_root=tmp_path)
    res = asyncio.run(mcp.call_tool("camera_clip", {"device_id": "d", "seconds": 3, "crop_cell": "A1", "grid": "2x2", "save_to": "clips/servo.mp4"}))
    content = res[0] if isinstance(res, tuple) else res
    text = content[0].text
    assert b.commands[0][0] == "clip" and b.commands[0][1]["crop_w"] == 0.5 and b.commands[0][2] >= 33
    assert b.commands[1] == ("clip_get", {"clip_id": "clip-ab12cd34"}, 90.0)
    assert "90 frames" in text and "saved to clips/servo.mp4" in text and "camera_clip_frames" in text
    assert (tmp_path / "clips" / "servo.mp4").read_bytes() == mp4
    images = [c for c in content if getattr(c, "type", "") == "image"]
    assert len(images) == 1 and images[0].mimeType == "image/jpeg"  # keyframes only, never the MP4


def test_clip_without_save_does_not_fetch_video_and_frames_tool():
    clip_data = {"clip_id": "clip-1", "frames": 10, "mp4_available": True, "width": 64, "height": 48}
    b = FakeBackend(FEATURES + ["clip"], {"clip": {"data": clip_data, "image": _jpeg()},
                                          "clip_frames": {"data": {"width": 64, "height": 48}, "image": _jpeg()}})
    _call(b, "camera_clip", {"device_id": "d"})
    assert [c[0] for c in b.commands] == ["clip"]
    _call(b, "camera_clip_frames", {"device_id": "d", "clip_id": "clip-1", "at_ms": [0, 500]})
    assert b.commands[-1][0] == "clip_frames" and b.commands[-1][1]["at_ms"] == [0, 500]
    assert "INVALID_ARGUMENT" in _call(b, "camera_clip_frames", {"device_id": "d", "clip_id": "clip-1", "at_ms": []})
    old = FakeBackend(FEATURES)
    assert "UNSUPPORTED" in _call(old, "camera_clip", {"device_id": "d"})


def test_target_clear_checks_the_phone_app():
    old = FakeBackend(NEW_FEATURES)
    assert "UNSUPPORTED" in _call(old, "camera_target_clear", {"device_id": "d"})
    assert old.commands == []
    b = FakeBackend(FEATURES, {"target_clear": {"data": {"cleared": True}}})
    assert "Target cleared." in _call(b, "camera_target_clear", {"device_id": "d"})
    assert b.commands[-1][0] == "target_clear"
