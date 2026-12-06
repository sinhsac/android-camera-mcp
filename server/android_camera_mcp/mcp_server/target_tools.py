"""Target tools: select one object and keep following it.

The phone tracks the target on its live stream (~20-30 fps template
tracking, periodic re-segmentation when the segmenter is enabled). Other
tools accept target=true to crop to it, follow it during a burst, wait on its
region, or cut it out (camera_capture(target=true, isolate=true)).
"""

from __future__ import annotations

import time
from typing import Any, Callable, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import TextContent

from ..imaging import cell_to_crop, parse_grid


def _status_text(d: Dict[str, Any]) -> str:
    box = d.get("box") or {}
    center = d.get("center") or {}
    vel = d.get("velocity_per_s")
    traj = d.get("trajectory") or []
    parts = [
        f"Target {d.get('state')} (score {d.get('score')})",
        f"box {box.get('x')},{box.get('y')} {box.get('w')}x{box.get('h')}" if box else "",
        f"center {center.get('x')},{center.get('y')}" if center else "",
        f"moving {vel.get('x')},{vel.get('y')} per s (frame widths/heights)" if isinstance(vel, dict) else "",
        f"tracking {d.get('tracking_fps')} fps over {d.get('tracked_frames')} frames",
        f"follow_focus={d.get('follow_focus')}, resegment={d.get('resegment')} ({d.get('resegments')} refreshes)",
    ]
    text = ", ".join(p for p in parts if p)
    if len(traj) >= 2:
        first, last = traj[0], traj[-1]
        text += f"; path from {first[1]},{first[2]} (t={first[0]} ms) to {last[1]},{last[2]} (t={last[0]} ms)"
    if d.get("state") == "lost":
        text += ". LOST: occluded or moved too fast — it is searched for again automatically; or select it again."
    return text


def register_target_tools(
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
    """Add camera_target_set / camera_target_status / camera_target_clear."""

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
    async def camera_target_set(
        device_id: str,
        box: Optional[Dict[str, float]] = None,
        box_cell: Optional[str] = None,
        x: Optional[float] = None,
        y: Optional[float] = None,
        cell: Optional[str] = None,
        label: Optional[str] = None,
        from_pointing: bool = False,
        grid: Optional[str] = None,
        follow_focus: bool = True,
        resegment: bool = True,
        include_image: bool = True,
    ) -> list:
        """Select ONE object and keep following it on the phone, so later calls
        can look only at it (target=true on camera_capture / camera_preview /
        camera_analyze / camera_burst / camera_wait / camera_cutout).

        Select with exactly one of (frame coords 0..1):
          box={"x","y","w","h"} or box_cell="C4:E6" — works without any model;
          x/y or cell — a point on it (needs the 'segmenter' model);
          label — a detected COCO class (needs 'objects');
          from_pointing=true — the person points at it (needs 'gestures' and
          'segmenter').
        follow_focus keeps focus/exposure on the target as it moves; resegment
        refreshes its outline every few seconds (segmenter). Returns the frame
        with the selected box drawn — check it is the right object.
        Tracking follows rigid objects at bench/robot speeds; it reports
        "lost" when the object is covered or moves too fast and keeps
        searching. camera_target_status shows where it is and how it moves.
        """
        missing = await missing_feature(device_id, "target")
        if missing:
            return [TextContent(type="text", text=f"Target failed: {missing}")]

        def fail(msg: str) -> list:
            return [TextContent(type="text", text=f"Target failed: [INVALID_ARGUMENT] {msg}")]

        params: Dict[str, Any] = {}
        try:
            cols, rows = parse_grid(grid or "8x6")
            if box_cell:
                bx, by, bw, bh = cell_to_crop(box_cell, cols, rows)
                box = {"x": bx, "y": by, "w": bw, "h": bh}
            if cell:
                cx, cy, cw, ch = cell_to_crop(cell, cols, rows)
                x, y = cx + cw / 2, cy + ch / 2
        except ValueError as e:
            return fail(str(e))
        chosen = [n for n, v in (("box", box), ("point", x is not None or y is not None), ("label", label), ("from_pointing", from_pointing)) if v]
        if len(chosen) != 1:
            return fail("choose exactly one of box (or box_cell), x/y (or cell), label, from_pointing")
        if chosen[0] == "box":
            try:
                b = {k: float(box[k]) for k in ("x", "y", "w", "h")}  # type: ignore[index]
            except (KeyError, TypeError, ValueError):
                return fail('box must be {"x":..,"y":..,"w":..,"h":..} in 0..1')
            if b["w"] <= 0 or b["h"] <= 0 or b["x"] < 0 or b["y"] < 0 or b["x"] + b["w"] > 1.0001 or b["y"] + b["h"] > 1.0001:
                return fail("box must lie inside the image (0..1)")
            params["box"] = b
        elif chosen[0] == "point":
            if x is None or y is None or not (0 <= x <= 1 and 0 <= y <= 1):
                return fail("x and y must both be in 0..1")
            params.update({"x": float(x), "y": float(y)})
        elif chosen[0] == "label":
            params["label"] = str(label)
        else:
            params["from_pointing"] = True
        params.update({"follow_focus": bool(follow_focus), "resegment": bool(resegment), "include_image": bool(include_image)})
        result = await _send("camera_target_set", device_id, "target_set", params, timeout=90.0 if from_pointing else 30.0)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Target failed: {err_text(result)}{timing_text(result)}")]
        d = result.get("data") or {}
        text = "Selected. " + _status_text(d) + timing_text(result)
        if not result.get("image"):
            return [TextContent(type="text", text=text)]
        contents = image_contents(result, "Selection frame")
        contents[0] = TextContent(type="text", text=text + "\n" + contents[0].text)
        return contents

    @mcp.tool()
    async def camera_target_status(device_id: str, include_image: bool = False) -> list:
        """Where the tracked target is now: state (ok | weak | lost), box and
        centre (0..1), velocity, recent path, tracking rate. include_image=true
        adds a frame with the target outlined."""
        missing = await missing_feature(device_id, "target")
        if missing:
            return [TextContent(type="text", text=f"Target failed: {missing}")]
        result = await _send("camera_target_status", device_id, "target_status", {"include_image": bool(include_image)}, timeout=15.0)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Target failed: {err_text(result)}{timing_text(result)}")]
        d = result.get("data") or {}
        if not d.get("active"):
            return [TextContent(type="text", text="No target selected (camera_target_set).")]
        text = _status_text(d) + timing_text(result)
        if not result.get("image"):
            return [TextContent(type="text", text=text)]
        contents = image_contents(result, "Target frame")
        contents[0] = TextContent(type="text", text=text + "\n" + contents[0].text)
        return contents

    @mcp.tool()
    async def camera_target_clear(device_id: str) -> str:
        """Stop following the target."""
        missing = await missing_feature(device_id, "target")
        if missing:
            return f"Failed: {missing}"
        result = await _send("camera_target_clear", device_id, "target_clear", {}, timeout=10.0)
        if not result.get("success"):
            return f"Failed: {err_text(result)}"
        return "Target cleared."
