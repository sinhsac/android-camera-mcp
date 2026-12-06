"""camera_capture clarity options: focus_on_crop, ensure_sharp, stack."""

import asyncio
from typing import Any, Dict

from test_bench_tools import FakeBackend, _call, _jpeg

from android_camera_mcp.gateway.server import GatewayServer

CLARITY = {
    "focus_on_crop": {"mode": "auto", "focused": True, "point": {"x": 0.5, "y": 0.5}, "held": True},
    "ensure_sharp": {"note": "stack drops blurred frames itself"},
    "stack": {
        "requested": 4, "used": 3, "contrast": 31.2, "reduced_for_memory": False,
        "frames": [
            {"used": True, "reference": True, "score": 1.21},
            {"used": True, "shift": [1, 0], "residual": 3.1, "score": 1.1},
            {"used": False, "why": "blurred", "score": 0.4},
            {"used": True, "shift": [0, -1], "residual": 2.9, "score": 1.0},
        ],
    },
    "focus_restored": "continuous",
}


class CaptureBackend(FakeBackend):
    def __init__(self, features, data=None):
        super().__init__(features)
        self.captures = []
        self.data = data or {}

    async def capture(self, device_id: str, **kwargs: Any) -> Dict[str, Any]:
        self.captures.append(kwargs)
        return {"success": True, "data": {"width": 64, "height": 48, "camera_id": "0", **self.data}, "image": _jpeg()}


def test_clarity_options_reach_the_phone_and_are_summarised():
    b = CaptureBackend(["crop", "clarity"], {"clarity": CLARITY})
    text = _call(b, "camera_capture", {
        "device_id": "d", "crop_x": 0.4, "crop_y": 0.4, "crop_w": 0.2, "crop_h": 0.2,
        "focus_on_crop": True, "ensure_sharp": True, "stack": 4,
    })
    kw = b.captures[0]
    assert kw["focus_on_crop"] is True and kw["ensure_sharp"] is True and kw["stack"] == 4
    assert "focused on the crop" in text
    assert "stacked 3/4 stills (dropped: blurred)" in text


def test_ensure_sharp_note_flags_blur():
    data = {"clarity": {"ensure_sharp": {"attempts": 3, "scores": [0.12, 0.2, 0.15], "kept": 2, "steady": False, "flat": False}}}
    b = CaptureBackend(["clarity"], data)
    text = _call(b, "camera_capture", {"device_id": "d", "ensure_sharp": True})
    assert "kept shot 2 of 3 (sharpness [0.12, 0.2, 0.15])" in text and "vibration or motion" in text
    assert "stack" not in b.captures[0] and "focus_on_crop" not in b.captures[0]


def test_clarity_needs_a_new_phone_app_and_valid_stack():
    old = CaptureBackend(["crop"])
    assert "UNSUPPORTED" in _call(old, "camera_capture", {"device_id": "d", "stack": 3})
    assert "UNSUPPORTED" in _call(old, "camera_capture", {"device_id": "d", "focus_on_crop": True})
    assert old.captures == []
    b = CaptureBackend(["clarity"])
    assert "INVALID_ARGUMENT" in _call(b, "camera_capture", {"device_id": "d", "stack": 9})
    assert b.captures == []
    # Default capture on an old app sends none of the new params.
    _call(old, "camera_capture", {"device_id": "d"})
    assert not {"focus_on_crop", "ensure_sharp", "stack"} & set(old.captures[0])


def test_clarity_with_target_goes_to_the_phone():
    b = FakeBackend(["target", "clarity"], {"capture": {"data": {"width": 64, "height": 48}, "image": _jpeg()}})
    _call(b, "camera_capture", {"device_id": "d", "target": True, "stack": 2, "focus_on_crop": True})
    action, params, _ = b.commands[-1]
    assert action == "capture" and params["target"] is True and params["stack"] == 2 and params["focus_on_crop"] is True


def test_gateway_forwards_only_set_clarity_params():
    gw = GatewayServer.__new__(GatewayServer)
    sent = []

    async def send_command(device_id, action, params=None, timeout=0.0, was_capture=False):
        sent.append(params)
        return {"success": True, "data": {}}

    gw.send_command = send_command  # type: ignore[assignment]
    asyncio.run(gw.capture("d", stack=3, focus_on_crop=True))
    assert sent[-1]["stack"] == 3 and sent[-1]["focus_on_crop"] is True and "ensure_sharp" not in sent[-1]
    asyncio.run(gw.capture("d", stack=1))
    assert "stack" not in sent[-1]
    bad = asyncio.run(gw.capture("d", stack=12))
    assert not bad["success"] and len(sent) == 2
