"""MCP close-ups cut from one full-resolution gateway capture."""

from __future__ import annotations

import re
import time
from typing import Any, Callable, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import TextContent

from ..gateway.capture_image import normalized_crop
from ..imaging import cell_to_crop, parse_grid


def _grid(grid: Optional[str]) -> str:
    if grid is None or grid is False:
        return "8x6"
    if grid is True:
        return "auto"
    if not isinstance(grid, str):
        raise ValueError("grid must be 'auto' or COLSxROWS")
    value = grid.strip().lower()
    if value in ("", "false"):
        return "8x6"
    return "auto" if value == "true" else value


def _region(
    crop_x: Optional[float], crop_y: Optional[float],
    crop_w: Optional[float], crop_h: Optional[float],
    crop_cell: Optional[str], grid: Optional[str],
) -> tuple[float, float, float, float]:
    base = normalized_crop(crop_x, crop_y, crop_w, crop_h)
    spec = _grid(grid)
    cols, rows = parse_grid(spec)
    if crop_cell is None:
        return base
    return normalized_crop(*cell_to_crop(crop_cell, cols, rows, base=base))


def _tiles(spec: str) -> tuple[int, int]:
    match = re.fullmatch(r"([1-4])[xX]([1-4])", spec.strip())
    if not match:
        raise ValueError("tiles must be COLSxROWS, with each dimension 1..4")
    return int(match.group(1)), int(match.group(2))


def _box_text(crop: Dict[str, Any]) -> str:
    return (
        f"{crop['x']:.6g},{crop['y']:.6g} "
        f"{crop['w']:.6g}x{crop['h']:.6g}"
    )


def _line(result: Dict[str, Any], timing_text: Callable[[Dict[str, Any]], str]) -> str:
    data = result.get("data") or {}
    crop = data.get("crop") or {"x": 0, "y": 0, "w": 1, "h": 1}
    return (
        f"Zoom {data.get('width')}x{data.get('height')} from capture "
        f"{data.get('capture_id')} (source {data.get('source_width')}x{data.get('source_height')}), "
        f"crop {_box_text(crop)}{timing_text(result)}"
    )


def register_zoom_tools(
    mcp: FastMCP,
    backend: Any,
    *,
    image_contents: Callable[[Dict[str, Any], str], List[Any]],
    persist: Callable[..., str],
    err_text: Callable[[Dict[str, Any]], str],
    timing_text: Callable[[Dict[str, Any]], str],
    gateway_error: Callable[[Exception], str],
    trace: Callable[..., None],
    missing_feature: Callable[[str, str], Any],
) -> None:
    """Register camera_zoom with the common MCP image and saving helpers."""
    del missing_feature  # Zoom is entirely gateway-side and needs no phone feature.

    async def _fetch(capture_id: str, crop: tuple[float, float, float, float],
                     max_dimension: int, jpeg_quality: int, original: bool = False) -> Dict[str, Any]:
        started = time.monotonic()
        try:
            result = await backend.zoom(
                capture_id=capture_id,
                crop_x=crop[0], crop_y=crop[1], crop_w=crop[2], crop_h=crop[3],
                max_dimension=max_dimension, jpeg_quality=jpeg_quality, original=original,
            )
        except Exception as exc:
            trace("camera_zoom", None, started, error=exc)
            raise
        trace("camera_zoom", None, started, result)
        return result

    @mcp.tool()
    async def camera_zoom(
        capture_id: str,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        crop_cell: Optional[str] = None,
        grid: Optional[str] = None,
        tiles: Optional[str] = None,
        max_dimension: int = 1600,
        jpeg_quality: int = 90,
        save_to: Optional[str] = None,
        overwrite: bool = False,
        save_original: bool = False,
    ) -> list:
        """Zoom into a kept still without another phone capture.

        Coordinates are normalized over the full upright JPEG. A crop_cell
        selects a cell inside an explicit crop, using grid=8x6 by default.
        tiles=2x2 (up to 4x4) returns one native-pixel crop per labelled tile.
        With tiles and save_to, the selected whole region is saved. Set
        save_original=true to save the untouched full JPEG instead.
        """
        try:
            region = _region(crop_x, crop_y, crop_w, crop_h, crop_cell, grid)
            tile_shape = _tiles(tiles) if tiles is not None else None
            if max_dimension < 1 or not 1 <= jpeg_quality <= 100:
                raise ValueError("max_dimension must be positive and jpeg_quality must be in 1..100")
        except (TypeError, ValueError) as exc:
            return [TextContent(type="text", text=f"Zoom failed: [INVALID_ARGUMENT] {exc}")]

        params = {
            "capture_id": capture_id, "crop_x": region[0], "crop_y": region[1],
            "crop_w": region[2], "crop_h": region[3], "tiles": tiles,
            "max_dimension": max_dimension, "jpeg_quality": jpeg_quality,
            "save_to": save_to, "overwrite": overwrite, "save_original": save_original,
        }

        async def _save_result(display: Dict[str, Any]) -> str:
            device_id = (display.get("data") or {}).get("device_id") or ""
            if save_to is None:
                return persist(display, "camera_zoom", device_id, {**params, "save_to": None})
            if save_original:
                try:
                    original = await _fetch(capture_id, region, max_dimension, jpeg_quality, original=True)
                except Exception as exc:
                    return f", save failed: {gateway_error(exc)}"
                if not original.get("success"):
                    return f", save failed: {err_text(original)}"
                persist(display, "camera_zoom", device_id, {**params, "save_to": None})
                return persist(original, "camera_zoom", device_id, params, returned_image=False)
            return persist(display, "camera_zoom", device_id, params)

        if tile_shape is None:
            try:
                result = await _fetch(capture_id, region, max_dimension, jpeg_quality)
            except Exception as exc:
                return [TextContent(type="text", text=f"Zoom failed: {gateway_error(exc)}")]
            if not result.get("success"):
                return [TextContent(type="text", text=f"Zoom failed: {err_text(result)}{timing_text(result)}")]
            note = await _save_result(result)
            return [TextContent(type="text", text=_line(result, timing_text) + note),
                    *image_contents(result, "Zoom")[1:]]

        cols, rows = tile_shape
        x, y, w, h = region
        contents: list = []
        for row in range(rows):
            for col in range(cols):
                left = x + w * col / cols
                top = y + h * row / rows
                right = x + w * (col + 1) / cols
                bottom = y + h * (row + 1) / rows
                tile_crop = (left, top, right - left, bottom - top)
                try:
                    result = await _fetch(capture_id, tile_crop, max_dimension, jpeg_quality)
                except Exception as exc:
                    return [TextContent(type="text", text=f"Zoom failed: {gateway_error(exc)}")]
                if not result.get("success"):
                    return [TextContent(type="text", text=f"Zoom failed: {err_text(result)}{timing_text(result)}")]
                device_id = (result.get("data") or {}).get("device_id") or ""
                persist(result, "camera_zoom", device_id, {**params, "save_to": None})
                label = f"{chr(ord('A') + col)}{row + 1}"
                contents.append(TextContent(type="text", text=f"Tile {label}: {_line(result, timing_text)}"))
                contents.extend(image_contents(result, "Zoom")[1:])
        if save_to is not None:
            try:
                saved = await _fetch(capture_id, region, max_dimension, jpeg_quality, original=save_original)
            except Exception as exc:
                note = f", save failed: {gateway_error(exc)}"
            else:
                if saved.get("success"):
                    device_id = (saved.get("data") or {}).get("device_id") or ""
                    note = persist(saved, "camera_zoom", device_id, params, returned_image=False)
                else:
                    note = f", save failed: {err_text(saved)}"
            contents[0] = TextContent(type="text", text=contents[0].text + note)
        return contents
