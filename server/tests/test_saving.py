"""Local JPEG saving and archive behavior for MCP image tools."""

import asyncio
import base64
import json
from datetime import datetime
from pathlib import Path

import pytest

from android_camera_mcp.cli import build_parser
from android_camera_mcp.mcp_server import saving
from android_camera_mcp.mcp_server.saving import (
    CaptureArchive,
    archive_from_env_or_arg,
    resolve_save_path,
    save_jpeg,
)
from android_camera_mcp.mcp_server.tools import create_mcp_server

JPEG = b"\xff\xd8\x00\x01\xff\xd9"


def test_relative_path_creates_nested_directories(tmp_path):
    path = resolve_save_path("docs/wiring/step3.JPG", tmp_path)
    assert path == tmp_path / "docs/wiring/step3.JPG"
    assert save_jpeg(JPEG, path) == path
    assert path.read_bytes() == JPEG


def test_parent_escape_is_rejected(tmp_path):
    with pytest.raises(ValueError, match="working directory"):
        resolve_save_path("../outside.jpg", tmp_path)


def test_absolute_path_outside_root_is_rejected(tmp_path):
    with pytest.raises(ValueError, match="working directory"):
        resolve_save_path(str(tmp_path.parent / "outside.jpg"), tmp_path / "project")


def test_absolute_path_in_extra_save_dir_is_allowed(tmp_path, monkeypatch):
    extra = tmp_path / "shared"
    root = tmp_path / "project"
    monkeypatch.setenv("ANDROID_CAMERA_MCP_SAVE_DIRS", str(extra))
    assert resolve_save_path(str(extra / "bench.jpeg"), root) == extra / "bench.jpeg"


def test_wrong_extension_is_rejected(tmp_path):
    with pytest.raises(ValueError, match=r"\.jpg or \.jpeg"):
        resolve_save_path("docs/bench.png", tmp_path)


def test_save_refuses_existing_file_then_overwrites(tmp_path):
    path = tmp_path / "photo.jpg"
    path.write_bytes(b"old")
    with pytest.raises(FileExistsError, match="already exists"):
        save_jpeg(JPEG, path)
    assert path.read_bytes() == b"old"
    assert save_jpeg(JPEG, path, overwrite=True) == path
    assert path.read_bytes() == JPEG


def test_atomic_save_leaves_no_temp_file(tmp_path):
    path = tmp_path / "nested/photo.jpg"
    save_jpeg(JPEG, path)
    assert list(path.parent.iterdir()) == [path]


def test_archive_writes_jpeg_and_index(tmp_path):
    archive = CaptureArchive(tmp_path)
    path = archive.add(
        JPEG, "camera_capture", "phone-1",
        {"width": 2, "height": 3, "request_id": "req-7", "params": {"zoom_ratio": 2, "crop_x": None}},
    )
    assert path is not None
    assert path.read_bytes() == JPEG
    entry = json.loads((path.parent / "index.jsonl").read_text(encoding="utf-8"))
    assert set(entry) == {
        "ts", "tool", "device_id", "file", "width", "height", "bytes", "request_id", "params"
    }
    assert path.parent.name == datetime.fromisoformat(entry["ts"]).date().isoformat()
    assert entry["tool"] == "camera_capture"
    assert entry["device_id"] == "phone-1"
    assert entry["file"] == path.name
    assert entry["width"] == 2 and entry["height"] == 3
    assert entry["bytes"] == len(JPEG)
    assert entry["request_id"] == "req-7"
    assert entry["params"] == {"zoom_ratio": 2}


def test_archive_adds_suffix_on_name_collision(tmp_path, monkeypatch):
    class FixedDateTime:
        @staticmethod
        def now():
            return datetime(2026, 1, 2, 3, 4, 5, 123000)

    monkeypatch.setattr(saving, "datetime", FixedDateTime)
    archive = CaptureArchive(tmp_path)
    first = archive.add(JPEG, "camera_capture", None, {})
    second = archive.add(JPEG, "camera_capture", None, {})
    assert first is not None and second is not None
    assert first.name == "030405_123_camera_capture.jpg"
    assert second.name == "030405_123_camera_capture_2.jpg"
    assert len((first.parent / "index.jsonl").read_text(encoding="utf-8").splitlines()) == 2


def test_archive_failure_returns_none(tmp_path, caplog):
    blocked_root = tmp_path / "not_a_directory"
    blocked_root.write_text("blocked", encoding="utf-8")
    assert CaptureArchive(blocked_root).add(JPEG, "camera_capture", None, {}) is None
    assert "Could not archive" in caplog.text


def test_archive_from_env_or_arg(tmp_path, monkeypatch):
    monkeypatch.setenv("HOME", str(tmp_path))
    monkeypatch.delenv("ANDROID_CAMERA_MCP_ARCHIVE", raising=False)
    assert archive_from_env_or_arg(None) is None
    for value in ("1", "true", "TRUE"):
        monkeypatch.setenv("ANDROID_CAMERA_MCP_ARCHIVE", value)
        assert archive_from_env_or_arg(None).root == tmp_path / ".android-camera-mcp/captures"
    custom = tmp_path / "custom"
    monkeypatch.setenv("ANDROID_CAMERA_MCP_ARCHIVE", str(custom))
    assert archive_from_env_or_arg(None).root == custom
    cli_path = tmp_path / "cli"
    assert archive_from_env_or_arg(str(cli_path)).root == cli_path
    monkeypatch.setenv("ANDROID_CAMERA_MCP_ARCHIVE", "")
    assert archive_from_env_or_arg(None) is None


def test_cli_archive_option(tmp_path):
    parser = build_parser()
    assert parser.parse_args(["mcp"]).archive is None
    assert parser.parse_args(["mcp", "--archive"]).archive == str(saving.DEFAULT_ARCHIVE_DIR)
    assert parser.parse_args(["mcp", "--archive", str(tmp_path)]).archive == str(tmp_path)


class FakeBackend:
    def __init__(self, analyze_image=JPEG):
        self.analyze_image = analyze_image

    def _image_result(self):
        return {
            "success": True,
            "request_id": "req-2",
            "data": {"width": 2, "height": 3, "camera_id": "0"},
            "image": JPEG,
        }

    async def capture(self, device_id: str, **kwargs):
        return self._image_result()

    async def preview(self, device_id: str, **kwargs):
        return self._image_result()

    async def stream_frame(self, device_id: str, **kwargs):
        return self._image_result()

    async def analyze(self, device_id: str, **kwargs):
        result = self._image_result()
        result["data"]["summary"] = "analyzed"
        result["image"] = self.analyze_image
        return result


def _call(backend: FakeBackend, tool: str, args: dict, *, save_root: Path, archive=None):
    mcp = create_mcp_server(backend, archive=archive, save_root=save_root)
    result = asyncio.run(mcp.call_tool(tool, args))
    return result[0] if isinstance(result, tuple) else result


def _returned_jpeg(contents):
    images = [item for item in contents if item.type == "image"]
    assert len(images) == 1
    return base64.b64decode(images[0].data)


def test_capture_save_to_writes_exact_bytes(tmp_path):
    contents = _call(
        FakeBackend(), "camera_capture", {"device_id": "phone-1", "save_to": "out/a.jpg"},
        save_root=tmp_path,
    )
    assert (tmp_path / "out/a.jpg").read_bytes() == JPEG
    assert "saved to out/a.jpg" in contents[0].text
    assert _returned_jpeg(contents) == JPEG


def test_capture_existing_file_returns_image_and_save_failure(tmp_path):
    path = tmp_path / "out/a.jpg"
    path.parent.mkdir()
    path.write_bytes(b"old")
    contents = _call(
        FakeBackend(), "camera_capture", {"device_id": "phone-1", "save_to": "out/a.jpg"},
        save_root=tmp_path,
    )
    assert path.read_bytes() == b"old"
    assert "save failed: file already exists" in contents[0].text
    assert _returned_jpeg(contents) == JPEG


def test_capture_archives_even_when_save_fails(tmp_path):
    archive = CaptureArchive(tmp_path / "archive")
    contents = _call(
        FakeBackend(), "camera_capture", {"device_id": "phone-1", "save_to": "bad.png"},
        save_root=tmp_path, archive=archive,
    )
    assert "save failed:" in contents[0].text
    archived = list((tmp_path / "archive").glob("*/*.jpg"))
    assert len(archived) == 1 and archived[0].read_bytes() == JPEG
    entry = json.loads((archived[0].parent / "index.jsonl").read_text(encoding="utf-8"))
    assert entry["params"]["save_to"] == "bad.png"


@pytest.mark.parametrize(
    ("tool", "args"),
    [
        ("camera_preview", {}),
        ("camera_stream_frame", {}),
        ("camera_analyze", {"include_image": True}),
    ],
)
def test_archive_all_returned_image_tools(tmp_path, tool, args):
    archive = CaptureArchive(tmp_path / "archive")
    contents = _call(
        FakeBackend(), tool, {"device_id": "phone-1", **args},
        save_root=tmp_path, archive=archive,
    )
    assert _returned_jpeg(contents) == JPEG
    archived = list((tmp_path / "archive").glob("*/*.jpg"))
    assert len(archived) == 1 and archived[0].read_bytes() == JPEG
    entry = json.loads((archived[0].parent / "index.jsonl").read_text(encoding="utf-8"))
    assert entry["tool"] == tool


def test_save_root_defaults_to_cwd_at_call_time(tmp_path, monkeypatch):
    mcp = create_mcp_server(FakeBackend())
    monkeypatch.chdir(tmp_path)
    result = asyncio.run(mcp.call_tool("camera_capture", {"device_id": "phone-1", "save_to": "out/a.jpg"}))
    contents = result[0] if isinstance(result, tuple) else result
    assert (tmp_path / "out/a.jpg").read_bytes() == JPEG
    assert "saved to out/a.jpg" in contents[0].text


def test_extra_save_dir_is_reported_as_absolute_path(tmp_path, monkeypatch):
    extra = tmp_path / "extra"
    root = tmp_path / "project"
    monkeypatch.setenv("ANDROID_CAMERA_MCP_SAVE_DIRS", str(extra))
    path = extra / "bench.jpg"
    contents = _call(
        FakeBackend(), "camera_capture", {"device_id": "phone-1", "save_to": str(path)},
        save_root=root,
    )
    assert path.read_bytes() == JPEG
    assert f"saved to {path}" in contents[0].text


def test_preview_save_to(tmp_path):
    contents = _call(
        FakeBackend(), "camera_preview", {"device_id": "phone-1", "save_to": "out/preview.jpeg"},
        save_root=tmp_path,
    )
    assert (tmp_path / "out/preview.jpeg").read_bytes() == JPEG
    assert "saved to out/preview.jpeg" in contents[0].text
    assert _returned_jpeg(contents) == JPEG


def test_stream_frame_save_to(tmp_path):
    contents = _call(
        FakeBackend(), "camera_stream_frame", {"device_id": "phone-1", "save_to": "out/frame.jpg"},
        save_root=tmp_path,
    )
    assert (tmp_path / "out/frame.jpg").read_bytes() == JPEG
    assert "saved to out/frame.jpg" in contents[0].text


def test_analyze_saves_backend_image_without_returning_it(tmp_path):
    contents = _call(
        FakeBackend(), "camera_analyze", {"device_id": "phone-1", "save_to": "out/analyzed.jpg"},
        save_root=tmp_path,
    )
    assert (tmp_path / "out/analyzed.jpg").read_bytes() == JPEG
    assert "saved to out/analyzed.jpg" in contents[0].text.splitlines()[0]
    assert all(item.type != "image" for item in contents)


def test_analyze_without_backend_image_explains_include_image(tmp_path):
    contents = _call(
        FakeBackend(analyze_image=None), "camera_analyze",
        {"device_id": "phone-1", "save_to": "out/analyzed.jpg"}, save_root=tmp_path,
    )
    assert "save failed: no image (use include_image=true)" in contents[0].text.splitlines()[0]
    assert not (tmp_path / "out/analyzed.jpg").exists()


def test_save_path_extension_follows_payload_type(tmp_path):
    assert resolve_save_path("cut/coconut.png", tmp_path, "image/png").suffix == ".png"
    assert resolve_save_path("clips/a.mp4", tmp_path, "video/mp4").suffix == ".mp4"
    with pytest.raises(ValueError):
        resolve_save_path("cut/coconut.jpg", tmp_path, "image/png")
    with pytest.raises(ValueError):
        resolve_save_path("clips/a.png", tmp_path, "video/mp4")


def test_archive_uses_suffix(tmp_path):
    archive = CaptureArchive(tmp_path)
    path = archive.add(b"\x89PNG\r\n\x1a\nxx", "camera_cutout", "d", {"params": {}}, suffix=".png")
    assert path is not None and path.suffix == ".png" and path.read_bytes().startswith(b"\x89PNG")
