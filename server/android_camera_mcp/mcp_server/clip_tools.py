"""Short video clips: a real MP4 for the human, keyframes for the agent.

The phone records H.264 from its live stream. The agent gets a labelled
keyframe sheet (it cannot watch video) and can pull exact frames by time;
the MP4 itself is written to the project with save_to and never enters the
model context.
"""

from __future__ import annotations

import time
from typing import Any, Callable, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import TextContent

from ..imaging import cell_to_crop, parse_grid


def register_clip_tools(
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
    """Add camera_clip and camera_clip_frames."""

    async def _send(tool: str, device_id: str, action: str, params: Dict[str, Any], timeout: float) -> Dict[str, Any]:
        t0 = time.monotonic()
        try:
            result = await backend.send_command(device_id, action, params=params, timeout=timeout)
        except Exception as e:
            trace(tool, device_id, t0, error=e)
            return {"success": False, "error": {"code": "GATEWAY_ERROR", "message": gateway_error(e)}}
        trace(tool, device_id, t0, result)
        return result

    @mcp.tool()
    async def camera_clip(
        device_id: str,
        seconds: float = 3.0,
        fps: int = 30,
        max_dimension: int = 1280,
        keyframes: int = 8,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        crop_cell: Optional[str] = None,
        grid: Optional[str] = None,
        target: bool = False,
        save_to: Optional[str] = None,
        overwrite: bool = False,
    ) -> list:
        """Record a short video clip (0.5-15 s, up to 30 fps, H.264 MP4) on the
        phone. You get a labelled keyframe sheet (frames evenly spread over the
        clip, each with its time in ms) and a clip_id; use camera_clip_frames
        to look at exact moments. save_to="clips/name.mp4" writes the real
        video into the project for the human (it is not shown to you).

        max_dimension: long edge of the video (320-1920). crop_* / crop_cell
        (+grid) record only that region; target=true records a region that
        follows the tracked target (camera_target_set). Start the action
        (flash, command, motion) right before or in parallel with this call.
        """
        missing = await missing_feature(device_id, "clip")
        if missing:
            return [TextContent(type="text", text=f"Clip failed: {missing}")]
        params: Dict[str, Any] = {
            "seconds": max(0.5, min(15.0, float(seconds))),
            "fps": max(5, min(30, int(fps))),
            "max_dimension": max(320, min(1920, int(max_dimension))),
            "keyframes": max(2, min(16, int(keyframes))),
        }
        try:
            if crop_cell:
                cols, rows = parse_grid(grid or "8x6")
                base = (crop_x, crop_y, crop_w, crop_h) if None not in (crop_x, crop_y, crop_w, crop_h) else None
                crop_x, crop_y, crop_w, crop_h = cell_to_crop(crop_cell, cols, rows, base)  # type: ignore[arg-type]
        except ValueError as e:
            return [TextContent(type="text", text=f"Clip failed: [INVALID_ARGUMENT] {e}")]
        crops = (crop_x, crop_y, crop_w, crop_h)
        if any(v is not None for v in crops):
            if any(v is None for v in crops):
                return [TextContent(type="text", text="Clip failed: [INVALID_ARGUMENT] crop_x/y/w/h must be set together")]
            params.update({"crop_x": crop_x, "crop_y": crop_y, "crop_w": crop_w, "crop_h": crop_h})
        if target:
            gate = await missing_feature(device_id, "target")
            if gate:
                return [TextContent(type="text", text=f"Clip failed: {gate}")]
            params["target"] = True
        result = await _send("camera_clip", device_id, "clip", params, timeout=params["seconds"] + 30.0)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Clip failed: {err_text(result)}{timing_text(result)}")]
        d = result.get("data") or {}
        contents = image_contents(result, "Clip keyframes")
        text = (
            f"Clip {d.get('clip_id')}: {d.get('frames')} frames, {d.get('duration_ms')} ms at {d.get('fps')} fps, "
            f"{d.get('video_width')}x{d.get('video_height')}, {d.get('video_bytes')} bytes MP4; "
            f"keyframes at ms {d.get('keyframe_times_ms')}"
            + (f"; started {d['host_started_at']}" if d.get("host_started_at") else "")
        )
        if save_to is not None:
            if not d.get("mp4_available"):
                text += "; save failed: this gateway cannot transfer video (update the gateway)"
            else:
                video = await _send("camera_clip", device_id, "clip_get", {"clip_id": d.get("clip_id")}, timeout=90.0)
                if video.get("success"):
                    text += persist(video, "camera_clip", device_id, {"save_to": save_to, "overwrite": overwrite})
                else:
                    text += f"; save failed: {err_text(video)}"
        text += f". Look closer with camera_clip_frames(clip_id=\"{d.get('clip_id')}\", at_ms=[...])."
        contents[0] = TextContent(type="text", text=text + "\n" + contents[0].text)
        return contents

    @mcp.tool()
    async def camera_clip_frames(
        device_id: str,
        clip_id: str,
        at_ms: List[int],
        max_dimension: int = 960,
    ) -> list:
        """Exact frames from a recorded clip (camera_clip) at the given times
        in ms from its start — one image, or a labelled sheet for several
        (max 16). The phone keeps the last 3 clips."""
        missing = await missing_feature(device_id, "clip")
        if missing:
            return [TextContent(type="text", text=f"Clip frames failed: {missing}")]
        if not isinstance(at_ms, list) or not 1 <= len(at_ms) <= 16:
            return [TextContent(type="text", text="Clip frames failed: [INVALID_ARGUMENT] at_ms must list 1..16 times")]
        params = {"clip_id": clip_id, "at_ms": [max(0, int(t)) for t in at_ms], "max_dimension": max(160, min(1920, int(max_dimension)))}
        result = await _send("camera_clip_frames", device_id, "clip_frames", params, timeout=30.0)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Clip frames failed: {err_text(result)}{timing_text(result)}")]
        return image_contents(result, f"Clip {clip_id} frames at {params['at_ms']} ms")
