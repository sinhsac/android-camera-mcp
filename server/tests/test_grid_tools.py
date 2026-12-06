"""MCP grid overlay and labelled crop behavior with a fake backend."""

import asyncio
import base64
import io

import pytest
from PIL import Image

from android_camera_mcp.mcp_server.saving import CaptureArchive
from android_camera_mcp.mcp_server.tools import create_mcp_server


class FakeBackend:
    def __init__(self, jpeg: bytes):
        self.jpeg = jpeg
        with Image.open(io.BytesIO(jpeg)) as image:
            self.size = image.size
        self.calls = []

    def _result(self):
        return {
            "success": True,
            "request_id": "req-grid",
            "data": {"width": self.size[0], "height": self.size[1], "camera_id": "0"},
            "image": self.jpeg,
        }

    async def capture(self, device_id, **kwargs):
        self.calls.append(("capture", device_id, kwargs))
        return self._result()

    async def preview(self, device_id, **kwargs):
        self.calls.append(("preview", device_id, kwargs))
        return self._result()

    async def stream_frame(self, device_id, **kwargs):
        self.calls.append(("stream_frame", device_id, kwargs))
        return self._result()

    async def analyze(self, device_id, **kwargs):
        self.calls.append(("analyze", device_id, kwargs))
        return self._result()


@pytest.fixture
def backend():
    output = io.BytesIO()
    Image.new("RGB", (400, 300), (110, 110, 110)).save(output, format="JPEG")
    return FakeBackend(output.getvalue())


def _call(backend, tool, args, *, save_root=None, archive=None):
    mcp = create_mcp_server(backend, save_root=save_root, archive=archive)
    result = asyncio.run(mcp.call_tool(tool, {"device_id": "phone-1", **args}))
    return result[0] if isinstance(result, tuple) else result


def _image_bytes(contents):
    images = [item for item in contents if item.type == "image"]
    assert len(images) == 1
    return base64.b64decode(images[0].data)


def test_capture_grid_changes_returned_image_but_not_saved_or_archived_bytes(backend, tmp_path):
    archive = CaptureArchive(tmp_path / "archive")
    contents = _call(
        backend, "camera_capture", {"grid": "8x6", "save_to": "bench.jpg"},
        save_root=tmp_path, archive=archive,
    )
    assert _image_bytes(contents) != backend.jpeg
    assert (tmp_path / "bench.jpg").read_bytes() == backend.jpeg
    archived = list((tmp_path / "archive").glob("*/*.jpg"))
    assert len(archived) == 1 and archived[0].read_bytes() == backend.jpeg
    assert "grid=8x6 (columns A-H, rows 1-6)" in contents[0].text
    assert 'grid="8x6"' in contents[0].text
    assert "grid" not in backend.calls[0][2]


@pytest.mark.parametrize("tool", ["camera_preview", "camera_stream_frame"])
@pytest.mark.parametrize("grid", ["auto", "true"])
def test_preview_and_stream_grid_only_changes_returned_image(backend, tool, grid):
    contents = _call(backend, tool, {"grid": grid})
    assert _image_bytes(contents) != backend.jpeg
    assert "grid=8x6" in contents[0].text


@pytest.mark.parametrize("tool", ["camera_capture", "camera_preview"])
def test_capture_and_preview_cell_crop_is_sent_to_phone(backend, tool):
    contents = _call(backend, tool, {"crop_cell": "B2", "grid": "4x4"})
    kwargs = backend.calls[0][2]
    assert tuple(kwargs[key] for key in ("crop_x", "crop_y", "crop_w", "crop_h")) == (
        0.25, 0.25, 0.25, 0.25
    )
    assert "crop_cell B2 -> crop 0.250,0.250 0.250x0.250" in contents[0].text


def test_auto_grid_uses_result_aspect():
    output = io.BytesIO()
    Image.new("RGB", (400, 200), (110, 110, 110)).save(output, format="JPEG")
    backend = FakeBackend(output.getvalue())
    contents = _call(backend, "camera_preview", {"grid": "auto"})
    assert "grid=8x4 (columns A-H, rows 1-4)" in contents[0].text


@pytest.mark.parametrize("off", ["false", ""])
def test_off_grid_preserves_returned_jpeg(backend, off):
    contents = _call(backend, "camera_capture", {"grid": off})
    assert _image_bytes(contents) == backend.jpeg
    assert "grid=" not in contents[0].text


def test_capture_cell_crop_maps_inside_explicit_base_crop(backend):
    _call(
        backend, "camera_capture",
        {"crop_cell": "B2", "grid": "4x4", "crop_x": 0.1, "crop_y": 0.2,
         "crop_w": 0.4, "crop_h": 0.6},
    )
    kwargs = backend.calls[0][2]
    assert tuple(kwargs[key] for key in ("crop_x", "crop_y", "crop_w", "crop_h")) == pytest.approx(
        (0.2, 0.35, 0.1, 0.15)
    )


@pytest.mark.parametrize("tool", ["camera_capture", "camera_preview", "camera_analyze"])
def test_invalid_crop_cell_returns_argument_error_without_backend_call(backend, tool):
    contents = _call(backend, tool, {"crop_cell": "Z99"})
    assert "[INVALID_ARGUMENT]" in contents[0].text
    assert backend.calls == []


@pytest.mark.parametrize("tool", ["camera_capture", "camera_preview", "camera_stream_frame"])
def test_invalid_grid_returns_argument_error_without_backend_call(backend, tool):
    contents = _call(backend, tool, {"grid": "27x6"})
    assert "[INVALID_ARGUMENT]" in contents[0].text
    assert backend.calls == []


def test_analyze_cell_crop_uses_default_grid(backend):
    contents = _call(backend, "camera_analyze", {"crop_cell": "C4"})
    kwargs = backend.calls[0][2]
    assert tuple(kwargs[key] for key in ("crop_x", "crop_y", "crop_w", "crop_h")) == pytest.approx(
        (0.25, 0.5, 0.125, 1 / 6)
    )
    assert "crop_cell C4 -> crop 0.250,0.500 0.125x0.167" in contents[0].text.splitlines()[0]
