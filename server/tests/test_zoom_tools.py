"""Full-resolution kept captures and local MCP zooms without sockets."""

import asyncio
import base64
import io

from PIL import Image

from android_camera_mcp.gateway.api import ApiServer
from android_camera_mcp.gateway.capture_cache import CaptureCache
from android_camera_mcp.gateway.server import GatewayServer
from android_camera_mcp.mcp_server.gateway_client import GatewayClient
from android_camera_mcp.mcp_server.tools import create_mcp_server


def _jpeg() -> bytes:
    image = Image.new("RGB", (4000, 3000), (32, 92, 168))
    output = io.BytesIO()
    image.save(output, format="JPEG", quality=94)
    return output.getvalue()


def _contents(mcp, name, args):
    result = asyncio.run(mcp.call_tool(name, args))
    return result[0] if isinstance(result, tuple) else result


class FakeBackend:
    def __init__(self, jpeg):
        self.jpeg = jpeg
        self.gateway = GatewayServer()
        self.captures = []
        self.phone_params = []
        self.zooms = []

        async def send_command(device_id, action, params, timeout, was_capture):
            self.phone_params.append(dict(params))
            return {
                "success": True,
                "request_id": "one-shutter",
                "data": {"width": 4000, "height": 3000, "camera_id": "0"},
                "image": self.jpeg,
            }

        self.gateway.send_command = send_command

    async def capture(self, device_id, **kwargs):
        self.captures.append(kwargs)
        return await self.gateway.capture(device_id, **kwargs)

    async def zoom(self, capture_id, **kwargs):
        self.zooms.append((capture_id, kwargs))
        return await self.gateway.zoom(capture_id, **kwargs)


def test_kept_capture_requests_full_resolution_and_returns_display_copy():
    backend = FakeBackend(_jpeg())
    result = asyncio.run(backend.capture(
        "phone", keep=True, width=800, height=600, max_dimension=1600,
        crop_x=0.25, crop_y=0.25, crop_w=0.5, crop_h=0.5,
    ))
    assert result["success"]
    assert result["data"]["kept"] is True
    assert result["data"]["width"] == 1600
    assert result["data"]["height"] == 1200
    assert result["data"]["full_width"] == 4000
    assert result["data"]["full_height"] == 3000
    assert result["data"]["full_bytes"] == len(backend.jpeg)
    assert result["image"] != backend.jpeg
    assert not {"width", "height", "max_dimension"} & backend.phone_params[0].keys()
    assert backend.phone_params[0]["crop_x"] == 0.25


def test_gateway_zoom_crops_at_source_resolution_and_original_is_identical():
    backend = FakeBackend(_jpeg())
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {"device_id": "phone"})
    zoom = asyncio.run(backend.zoom(
        capture_id, crop_x=0.25, crop_y=0, crop_w=0.25, crop_h=0.25,
    ))
    assert zoom["success"]
    assert (zoom["data"]["width"], zoom["data"]["height"]) == (1000, 750)
    assert zoom["data"]["source_width"] == 4000
    assert zoom["data"]["source_height"] == 3000
    assert zoom["data"]["crop"] == {"x": 0.25, "y": 0.0, "w": 0.25, "h": 0.25}
    untouched = asyncio.run(backend.zoom(capture_id, original=True))
    assert untouched["image"] == backend.jpeg
    assert (untouched["data"]["width"], untouched["data"]["height"]) == (4000, 3000)


def test_mcp_crop_cell_is_inside_explicit_crop():
    backend = FakeBackend(_jpeg())
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {"device_id": "phone"})
    mcp = create_mcp_server(backend)
    content = _contents(mcp, "camera_zoom", {
        "capture_id": capture_id,
        "crop_x": 0.25, "crop_y": 0.25, "crop_w": 0.5, "crop_h": 0.5,
        "crop_cell": "A1", "grid": "2x2",
    })
    assert len([item for item in content if item.type == "image"]) == 1
    crop = backend.zooms[0][1]
    assert (crop["crop_x"], crop["crop_y"], crop["crop_w"], crop["crop_h"]) == (
        0.25, 0.25, 0.25, 0.25
    )
    assert "Zoom 1000x750 from capture" in content[0].text


def test_tiles_return_four_labelled_images_and_source_boxes():
    backend = FakeBackend(_jpeg())
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {"device_id": "phone"})
    content = _contents(create_mcp_server(backend), "camera_zoom", {
        "capture_id": capture_id, "tiles": "2x2",
    })
    assert [item.text.split(":", 1)[0] for item in content if item.type == "text"] == [
        "Tile A1", "Tile B1", "Tile A2", "Tile B2"
    ]
    assert len([item for item in content if item.type == "image"]) == 4
    assert "crop 0,0 0.5x0.5" in content[0].text
    assert "crop 0.5,0.5 0.5x0.5" in content[6].text


def test_tiles_save_the_selected_region_and_reject_oversized_grid(tmp_path):
    backend = FakeBackend(_jpeg())
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {"device_id": "phone"})
    mcp = create_mcp_server(backend, save_root=tmp_path)
    content = _contents(mcp, "camera_zoom", {
        "capture_id": capture_id, "crop_x": 0, "crop_y": 0, "crop_w": 0.5, "crop_h": 0.5,
        "tiles": "2x2", "save_to": "region.jpg",
    })
    assert len([item for item in content if item.type == "image"]) == 4
    assert "saved to region.jpg" in content[0].text
    with Image.open(tmp_path / "region.jpg") as saved:
        assert saved.size == (1600, 1200)
    assert backend.phone_params == []
    invalid = _contents(mcp, "camera_zoom", {"capture_id": capture_id, "tiles": "5x5"})
    assert "INVALID_ARGUMENT" in invalid[0].text


def test_expired_capture_id_is_a_tool_error():
    now = [0.0]
    backend = FakeBackend(_jpeg())
    backend.gateway.capture_cache = CaptureCache(ttl_s=5, clock=lambda: now[0])
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {})
    now[0] = 5.0
    content = _contents(create_mcp_server(backend), "camera_zoom", {"capture_id": capture_id})
    assert len(content) == 1
    assert "INVALID_ARGUMENT" in content[0].text
    assert "unknown or expired capture_id" in content[0].text


def test_save_original_writes_identical_bytes_for_zoom_and_kept_capture(tmp_path):
    backend = FakeBackend(_jpeg())
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {"device_id": "phone"})
    mcp = create_mcp_server(backend, save_root=tmp_path)
    content = _contents(mcp, "camera_zoom", {
        "capture_id": capture_id, "crop_cell": "B2", "grid": "2x2",
        "save_to": "zoom-original.jpg", "save_original": True,
    })
    assert "saved to zoom-original.jpg" in content[0].text
    assert (tmp_path / "zoom-original.jpg").read_bytes() == backend.jpeg
    capture = _contents(mcp, "camera_capture", {
        "device_id": "phone", "keep": True, "save_to": "capture-original.jpg",
    })
    assert "capture_id=cap-" in capture[0].text
    assert "saved to capture-original.jpg" in capture[0].text
    assert (tmp_path / "capture-original.jpg").read_bytes() == backend.jpeg
    assert backend.captures[-1]["keep"] is True


def test_zoom_api_and_client_encode_and_decode_image_without_sockets():
    backend = FakeBackend(_jpeg())
    capture_id = backend.gateway.capture_cache.put("phone", backend.jpeg, {})
    api = ApiServer(backend.gateway)
    kept = asyncio.run(api._call("capture", {
        "device_id": "phone", "keep": True, "max_dimension": 1600,
    }))
    assert kept["success"] and kept["data"]["capture_id"].startswith("cap-")
    assert "image_b64" in kept
    assert "max_dimension" not in backend.phone_params[0]
    encoded = asyncio.run(api._call("zoom", {"capture_id": capture_id, "crop_x": 0, "crop_y": 0,
                                              "crop_w": 0.25, "crop_h": 0.25}))
    assert encoded["success"]
    assert encoded["data"]["width"] == 1000
    assert base64.b64decode(encoded["image_b64"])[:2] == b"\xff\xd8"
    client = GatewayClient()

    async def fake_call(method, params, timeout):
        assert method == "zoom" and params["capture_id"] == capture_id
        return dict(encoded)

    client._call = fake_call
    decoded = asyncio.run(client.zoom(capture_id))
    assert decoded["image"][:2] == b"\xff\xd8"
