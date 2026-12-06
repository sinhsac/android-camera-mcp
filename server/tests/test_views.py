"""Saved camera views and scene matching without a phone or sockets."""

import asyncio
import base64
import io
import json
import random

import pytest
from PIL import Image

from android_camera_mcp.imaging import match_score, reference_thumb
from android_camera_mcp.mcp_server.tools import create_mcp_server
from android_camera_mcp.mcp_server.views import ViewStore


def jpeg(seed=1, flat=None):
    if flat is None:
        random_bytes = random.Random(seed).randbytes(64 * 48)
        image = Image.frombytes("L", (64, 48), random_bytes)
    else:
        image = Image.new("L", (64, 48), flat)
    output = io.BytesIO()
    image.save(output, format="JPEG", quality=95)
    return output.getvalue()


SETTINGS = {
    "camera_id": "0", "zoom_ratio": 1.0, "torch": False, "flash_mode": "off",
    "focus": {"mode": "continuous"},
    "exposure": {
        "mode": "auto", "exposure_compensation": 0, "iso": 150,
        "exposure_time_ns": 8_000_000, "shutter": "1/125 s",
        "ae_lock": False, "awb_lock": False, "antibanding": "default",
    },
    "measured": {"iso": 160},
}


class FakeBackend:
    def __init__(self, image=None, settings=None):
        self.image = image if image is not None else jpeg()
        self.settings = SETTINGS if settings is None else settings
        self.calls = []
        self.fail_action = None

    async def status(self, device_id):
        self.calls.append(("status", device_id))
        data = {"camera_id": "0"}
        if self.settings is not False:
            data["settings"] = self.settings
        return {"success": True, "data": data}

    async def send_command(self, device_id, action, params=None, timeout=10.0):
        self.calls.append((action, dict(params or {})))
        if action == self.fail_action:
            return {"success": False, "error": {"code": "CAMERA_BUSY", "message": "busy"}}
        return {"success": True, "data": {}}

    async def preview(self, device_id, **kwargs):
        self.calls.append(("preview", kwargs))
        return self._image_result()

    async def capture(self, device_id, **kwargs):
        self.calls.append(("capture", kwargs))
        return self._image_result()

    async def analyze(self, device_id, **kwargs):
        self.calls.append(("analyze", kwargs))
        result = self._image_result()
        result["data"].update({"summary": "ok", "text": "ok"})
        return result

    def _image_result(self):
        return {"success": True, "data": {"width": 64, "height": 48, "camera_id": "0"}, "image": self.image}


def call(mcp, tool, **args):
    result = asyncio.run(mcp.call_tool(tool, {"device_id": "phone-1", **args}))
    return result[0] if isinstance(result, tuple) else result


def text(mcp, tool, **args):
    return call(mcp, tool, **args)[0].text


def saved_view(name="pins", **changes):
    view = {
        "name": name, "note": "MCU header", "saved_at": "2026-12-04T00:00:00+00:00",
        "camera_id": "0", "zoom_ratio": 1.0, "torch": False,
        "focus": {"mode": "continuous"},
        "exposure": {
            "mode": "auto", "exposure_compensation": 0, "ae_lock": False,
            "awb_lock": False, "antibanding": "default",
        },
        "crop": None, "reference": reference_thumb(jpeg()),
    }
    view.update(changes)
    return view


def test_view_store_round_trip_device_isolation_and_delete(tmp_path):
    store = ViewStore(tmp_path)
    store.save("phone-1", saved_view(name="Pins"))
    assert store.get("phone-1", "PINS")["name"] == "pins"
    assert store.list("other") == []
    assert (tmp_path / "phone-1.json").exists()
    assert store.delete("phone-1", "pins") is True
    assert store.delete("phone-1", "pins") is False
    assert store.list("phone-1") == []


def test_view_store_uses_safe_filename_for_device_id(tmp_path):
    store = ViewStore(tmp_path)
    store.save("../other/phone", saved_view())
    assert store.get("../other/phone", "pins")["name"] == "pins"
    assert len(list(tmp_path.glob("*.json"))) == 1
    assert not (tmp_path.parent / "other").exists()


@pytest.mark.parametrize("name", ["", "bad name", ".hidden", "a/b", "a" * 41, "écran"])
def test_view_store_rejects_invalid_names(tmp_path, name):
    store = ViewStore(tmp_path)
    with pytest.raises(ValueError):
        store.save("phone", saved_view(name=name))


def test_view_store_tolerates_corrupt_file_and_replaces_atomically(tmp_path, monkeypatch, caplog):
    path = tmp_path / "phone.json"
    path.write_text("broken JSON", encoding="utf-8")
    store = ViewStore(tmp_path)
    assert store.list("phone") == []
    assert "Could not read camera views" in caplog.text
    import android_camera_mcp.mcp_server.views as views_module

    real_replace = views_module.os.replace
    replacements = []

    def observe_replace(source, target):
        assert source.exists() and source.parent == tmp_path
        assert target == path
        replacements.append(source)
        real_replace(source, target)

    monkeypatch.setattr(views_module.os, "replace", observe_replace)
    store.save("phone", saved_view())
    assert len(replacements) == 1
    assert not replacements[0].exists()
    assert json.loads(path.read_text(encoding="utf-8"))["pins"]["name"] == "pins"


def test_view_store_failed_replace_preserves_previous_file(tmp_path, monkeypatch):
    store = ViewStore(tmp_path)
    store.save("phone", saved_view())
    path = tmp_path / "phone.json"
    original = path.read_bytes()
    import android_camera_mcp.mcp_server.views as views_module

    def fail_replace(source, target):
        raise OSError("replace failed")

    monkeypatch.setattr(views_module.os, "replace", fail_replace)
    with pytest.raises(OSError, match="replace failed"):
        store.save("phone", saved_view(note="new"))
    assert path.read_bytes() == original
    assert list(tmp_path.glob("*.tmp")) == []


def test_reference_thumb_and_matching():
    original = jpeg(1)
    reference = reference_thumb(original)
    assert (reference["w"], reference["h"]) == (64, 48)
    assert len(base64.b64decode(reference["data"])) == 64 * 48
    assert match_score(reference, original) == pytest.approx(1.0)
    with Image.open(io.BytesIO(original)) as image:
        shifted = Image.new("L", image.size)
        shifted.paste(image, (1, 0))
    output = io.BytesIO()
    shifted.save(output, format="JPEG", quality=95)
    assert match_score(reference, output.getvalue()) > 0.8
    assert match_score(reference, jpeg(2)) < 0.5
    assert match_score(reference_thumb(jpeg(flat=110)), jpeg(flat=112)) == 1.0
    assert match_score(reference_thumb(jpeg(flat=110)), jpeg(flat=180)) == 0.0
    assert match_score(reference_thumb(jpeg(flat=110)), original) == 0.0


def test_view_save_stores_replayable_settings_crop_and_reference(tmp_path):
    backend = FakeBackend()
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    result = text(mcp, "camera_view_save", name="PINS", note="Header", crop_cell="B2", grid="4x4")
    view = ViewStore(tmp_path).get("phone-1", "pins")
    assert "Saved view pins" in result
    assert view["crop"] == {"x": 0.25, "y": 0.25, "w": 0.25, "h": 0.25}
    assert view["camera_id"] == "0" and view["zoom_ratio"] == 1.0
    assert view["focus"] == {"mode": "continuous"}
    assert view["exposure"] == {
        "mode": "auto", "exposure_compensation": 0, "ae_lock": False, "awb_lock": False,
        "antibanding": "default",
    }
    assert "measured" not in view and "flash_mode" not in view and "shutter" not in view["exposure"]
    assert view["reference"]["w"] == 64
    assert backend.calls[-1] == ("preview", {
        "max_dimension": 320, "crop_x": 0.25, "crop_y": 0.25,
        "crop_w": 0.25, "crop_h": 0.25,
    })


def test_view_save_requires_phone_settings(tmp_path):
    backend = FakeBackend(settings=False)
    result = text(create_mcp_server(backend, views_dir=tmp_path), "camera_view_save", name="pins")
    assert "no settings" in result and "update the phone app" in result
    assert [call[0] for call in backend.calls] == ["status"]


def test_refresh_only_replaces_reference(tmp_path):
    backend = FakeBackend()
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    text(mcp, "camera_view_save", name="pins", note="Original", crop_x=0.1, crop_y=0.2, crop_w=0.5, crop_h=0.4)
    store = ViewStore(tmp_path)
    before = store.get("phone-1", "pins")
    backend.image = jpeg(2)
    result = text(mcp, "camera_view_save", name="pins", note="Ignored", refresh=True)
    after = store.get("phone-1", "pins")
    assert "Refreshed reference" in result
    assert before["reference"] != after["reference"]
    before.pop("reference")
    after.pop("reference")
    assert before == after
    assert backend.calls[-1][1]["crop_x"] == 0.1


def test_view_apply_orders_only_changed_commands_and_stops_on_failure(tmp_path):
    backend = FakeBackend()
    view = saved_view(
        camera_id="1", zoom_ratio=2.0, torch=True,
        focus={"mode": "manual", "distance": 0.5},
        exposure={
            "mode": "manual", "iso": 100, "exposure_time_ns": 2_000_000,
            "ae_lock": False, "awb_lock": True, "antibanding": "50hz",
        },
    )
    ViewStore(tmp_path).save("phone-1", view)
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    assert "applied" in text(mcp, "camera_view_apply", name="pins")
    assert backend.calls == [
        ("status", "phone-1"),
        ("select_camera", {"camera_id": "1"}),
        ("set_zoom", {"zoom_ratio": 2.0}),
        ("set_focus", {"mode": "manual", "distance": 0.5}),
        ("set_exposure", {
            "iso": 100, "exposure_time_ns": 2_000_000,
            "ae_lock": False, "awb_lock": True, "antibanding": "50hz",
        }),
        ("set_torch", {"enabled": True}),
    ]
    backend.calls.clear()
    backend.fail_action = "set_focus"
    assert "focus failed: [CAMERA_BUSY]" in text(mcp, "camera_view_apply", name="pins")
    assert [call[0] for call in backend.calls] == ["status", "select_camera", "set_zoom", "set_focus"]


def test_view_apply_resends_auto_focus_point_even_when_unchanged(tmp_path):
    backend = FakeBackend(settings={**SETTINGS, "focus": {"mode": "auto", "point": {"x": 0.4, "y": 0.6}}})
    ViewStore(tmp_path).save("phone-1", saved_view(focus={"mode": "auto", "point": {"x": 0.4, "y": 0.6}}))
    text(create_mcp_server(backend, views_dir=tmp_path), "camera_view_apply", name="pins")
    assert backend.calls == [("status", "phone-1"), ("set_focus", {"mode": "auto", "x": 0.4, "y": 0.6})]


def test_view_apply_skips_matching_values_and_changes_only_exposure(tmp_path):
    backend = FakeBackend()
    ViewStore(tmp_path).save("phone-1", saved_view())
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    text(mcp, "camera_view_apply", name="pins")
    assert backend.calls == [("status", "phone-1")]
    backend.calls.clear()
    ViewStore(tmp_path).save("phone-1", saved_view(exposure={
        "mode": "auto", "exposure_compensation": 2,
        "ae_lock": True, "awb_lock": False, "antibanding": "50hz",
    }))
    text(mcp, "camera_view_apply", name="pins")
    assert backend.calls == [
        ("status", "phone-1"),
        ("set_exposure", {
            "mode": "auto", "exposure_compensation": 2,
            "ae_lock": True, "awb_lock": False, "antibanding": "50hz",
        }),
    ]


def test_capture_applies_view_crop_and_reports_match_or_warning(tmp_path):
    backend = FakeBackend()
    ViewStore(tmp_path).save("phone-1", saved_view(crop={"x": 0.1, "y": 0.2, "w": 0.5, "h": 0.4}))
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    assert "; view pins match 1.00" in text(mcp, "camera_capture", view="pins")
    kwargs = backend.calls[-1][1]
    assert tuple(kwargs[f"crop_{key}"] for key in ("x", "y", "w", "h")) == (0.1, 0.2, 0.5, 0.4)
    backend.image = jpeg(2)
    warning = text(mcp, "camera_capture", view="pins")
    assert "WARNING view pins match" in warning and "rig may have moved" in warning


def test_crop_cell_inside_view_crop_and_unknown_view_never_calls_backend(tmp_path):
    backend = FakeBackend()
    ViewStore(tmp_path).save("phone-1", saved_view(crop={"x": 0.1, "y": 0.2, "w": 0.5, "h": 0.4}))
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    result = text(mcp, "camera_capture", view="pins", crop_cell="B2", grid="4x4")
    kwargs = backend.calls[-1][1]
    assert tuple(kwargs[f"crop_{key}"] for key in ("x", "y", "w", "h")) == pytest.approx((0.225, 0.3, 0.125, 0.1))
    assert "view pins match" not in result
    backend.calls.clear()
    assert "[INVALID_ARGUMENT] unknown view 'missing' (known: pins)" in text(mcp, "camera_capture", view="missing")
    assert backend.calls == []


def test_preview_and_analyze_use_view_and_match_returned_images(tmp_path):
    backend = FakeBackend()
    ViewStore(tmp_path).save("phone-1", saved_view())
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    assert "view pins match 1.00" in text(mcp, "camera_preview", view="pins")
    assert "view pins match 1.00" in text(mcp, "camera_analyze", view="pins")


def test_view_list_and_delete(tmp_path):
    backend = FakeBackend()
    ViewStore(tmp_path).save("phone-1", saved_view())
    mcp = create_mcp_server(backend, views_dir=tmp_path)
    listing = text(mcp, "camera_view_list")
    assert "pins: MCU header" in listing and "zoom 1.0" in listing and "saved_at" in listing
    assert "Deleted view pins" in text(mcp, "camera_view_delete", name="PINS")
    assert "No saved views" in text(mcp, "camera_view_list")
    assert backend.calls == []


def test_view_directory_environment_override(tmp_path, monkeypatch):
    monkeypatch.setenv("ANDROID_CAMERA_MCP_VIEWS_DIR", str(tmp_path))
    backend = FakeBackend()
    mcp = create_mcp_server(backend)
    assert "Saved view pins" in text(mcp, "camera_view_save", name="pins")
    assert (tmp_path / "phone-1.json").exists()
