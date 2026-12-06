"""Optional on-device AI tools: model management and object cut-out.

Models run on the phone (MediaPipe, GPU/NPU/CPU) and are off by default.
camera_ml lists, enables (downloads + benchmarks) and disables them;
camera_cutout isolates one object from a cluttered bench.
"""

from __future__ import annotations

import json
import time
from typing import Any, Callable, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import TextContent

from ..imaging import cell_to_crop, parse_grid

_ACTIONS = ("status", "enable", "disable", "download", "benchmark", "delete", "blur_faces")


def _format_status(d: Dict[str, Any]) -> str:
    dev = d.get("device") or {}
    lines = [
        f"On-device AI: tier {d.get('tier')} — {dev.get('soc')}, {dev.get('ram_mb')} MB RAM, "
        f"GPU {dev.get('gpu')}, GLES {dev.get('gles')}, OpenCL {dev.get('opencl')}, "
        f"Play Services {dev.get('play_services')}; always_blur_faces={d.get('always_blur_faces')}"
    ]
    if d.get("stream_stopped"):
        lines.append("The running stream was stopped: stream frames cannot be face-blurred.")
    for m in d.get("models") or []:
        if not isinstance(m, dict):
            continue
        bench = m.get("benchmark") or {}
        speed = f", {bench.get('backend')} {bench.get('p50_ms')} ms" if bench else ""
        lines.append(
            f"- {m.get('id')}: {'ON' if m.get('enabled') else 'off'}, {m.get('state')}, {m.get('size_mb')} MB"
            f"{', recommended' if m.get('recommended') else ''}{speed} — {m.get('title')}"
        )
    return "\n".join(lines)


def register_ml_tools(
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
    """Add camera_ml and camera_cutout to ``mcp``."""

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
    async def camera_ml(
        device_id: str,
        action: str = "status",
        model: Optional[str] = None,
        enabled: Optional[bool] = None,
    ) -> str:
        """Manage the phone's optional on-device AI models (all off by default).

        action:
          status — device tier (basic/standard/high), GPU, and each model's
            state, size, whether it is recommended for this phone and its
            measured speed (backend gpu/npu/cpu, p50 ms).
          enable — download (pinned by SHA-256) if needed, benchmark GPU/NPU/
            CPU, and switch the model on. Can take 10-60 s the first time.
          disable | download | benchmark | delete — as named.
          blur_faces — enabled=true/false: always pixelate faces in every
            image the phone sends (needs the 'faces' model).
        model: gestures (hands, pointing, Thumb_Up...), faces (privacy blur),
          segmenter (camera_cutout), objects (COCO object detection).
        Once enabled: camera_analyze(detect=["hands","faces","objects"]),
        camera_cutout(...), camera_wait(mode="hands_clear"|"gesture"|"pointing"),
        privacy_blur=true on image tools.
        """
        missing = await missing_feature(device_id, "ml")
        if missing:
            return f"Failed: {missing}"
        action = (action or "status").lower().strip()
        if action not in _ACTIONS:
            return f"Failed: [INVALID_ARGUMENT] action must be one of {', '.join(_ACTIONS)}"
        params: Dict[str, Any] = {"op": action}
        if action not in ("status", "blur_faces"):
            if not model:
                return "Failed: [INVALID_ARGUMENT] model is required (gestures | faces | segmenter | objects)"
            params["model"] = model.strip().lower()
        if action == "blur_faces":
            params["enabled"] = True if enabled is None else bool(enabled)
        timeout = 120.0 if action in ("enable", "download", "benchmark") else 20.0
        result = await _send("camera_ml", device_id, "ml", params, timeout=timeout)
        if not result.get("success"):
            return f"Failed: {err_text(result)}{timing_text(result)}"
        return _format_status(result.get("data") or {}) + timing_text(result)

    @mcp.tool()
    async def camera_cutout(
        device_id: str,
        x: Optional[float] = None,
        y: Optional[float] = None,
        cell: Optional[str] = None,
        box: Optional[Dict[str, float]] = None,
        box_cell: Optional[str] = None,
        label: Optional[str] = None,
        from_pointing: bool = False,
        target: bool = False,
        grid: Optional[str] = None,
        background: Optional[str] = None,
        tight: bool = True,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        max_dimension: int = 2048,
        feather_px: int = 1,
        refine: bool = True,
        still: bool = True,
        privacy_blur: Optional[bool] = None,
        save_to: Optional[str] = None,
        overwrite: bool = False,
    ) -> list:
        """Cut ONE object out of a cluttered scene and remove its background
        (on-device segmentation + edge refinement at full resolution).

        Select the object (frame coords 0..1) with one of:
          x/y — a point on the object; cell — centre of a grid cell;
          box={"x","y","w","h"} or box_cell="C4:E6" — a box around it (best
          for elongated parts); label — a detected object class (COCO, e.g.
          "cup", "bottle", "cell phone"); from_pointing=true — the person
          points at it with the index finger, then takes the hand away.
        background: transparent (PNG, default when supported) | white | black
          | blur | dim. tight=true crops to the object plus a margin.
        max_dimension: long edge of the result (default 2048; 0 = native
          sensor resolution of the object region). crop_* captures only that
          region. feather_px softens the border; refine=false skips edge
          refinement. save_to: use .png for transparent results.
        Needs the 'segmenter' model (camera_ml(action="enable",
        model="segmenter")). Thin wires and transparent objects segment
        poorly — use a box or a plain crop for those.
        """
        missing = await missing_feature(device_id, "cutout")
        if missing:
            return [TextContent(type="text", text=f"Cut-out failed: {missing}")]

        def fail(msg: str) -> list:
            return [TextContent(type="text", text=f"Cut-out failed: [INVALID_ARGUMENT] {msg}")]

        params: Dict[str, Any] = {}
        try:
            cols, rows = parse_grid(grid or "8x6")
            if cell:
                cx, cy, cw, ch = cell_to_crop(cell, cols, rows)
                x, y = cx + cw / 2, cy + ch / 2
            if box_cell:
                bx, by, bw, bh = cell_to_crop(box_cell, cols, rows)
                box = {"x": bx, "y": by, "w": bw, "h": bh}
        except ValueError as e:
            return fail(str(e))
        chosen = [n for n, v in (("point", x is not None or y is not None), ("box", box), ("label", label), ("from_pointing", from_pointing), ("target", target)) if v]
        if len(chosen) != 1:
            return fail("choose exactly one of x/y (or cell), box (or box_cell), label, from_pointing, target")
        if chosen[0] == "point":
            if x is None or y is None or not (0 <= x <= 1 and 0 <= y <= 1):
                return fail("x and y must both be in 0..1")
            params.update({"x": float(x), "y": float(y)})
        elif chosen[0] == "box":
            try:
                b = {k: float(box[k]) for k in ("x", "y", "w", "h")}  # type: ignore[index]
            except (KeyError, TypeError, ValueError):
                return fail('box must be {"x":..,"y":..,"w":..,"h":..} in 0..1')
            if b["w"] <= 0 or b["h"] <= 0 or b["x"] < 0 or b["y"] < 0 or b["x"] + b["w"] > 1.0001 or b["y"] + b["h"] > 1.0001:
                return fail("box must lie inside the image (0..1)")
            params["box"] = b
        elif chosen[0] == "label":
            params["label"] = str(label)
        elif chosen[0] == "target":
            gate = await missing_feature(device_id, "target")
            if gate:
                return [TextContent(type="text", text=f"Cut-out failed: {gate}")]
            params["target"] = True
        else:
            params["from_pointing"] = True
        if background is not None:
            background = background.lower().strip()
            if background not in ("transparent", "white", "black", "blur", "dim"):
                return fail("background must be transparent | white | black | blur | dim")
            params["background"] = background
        params.update({
            "tight": bool(tight),
            "max_dimension": 0 if not max_dimension or max_dimension <= 0 else max(320, min(8192, int(max_dimension))),
            "feather_px": max(0, min(20, int(feather_px))),
            "refine": bool(refine),
            "still": bool(still),
        })
        crops = (crop_x, crop_y, crop_w, crop_h)
        if any(v is not None for v in crops):
            if any(v is None for v in crops):
                return fail("crop_x/y/w/h must be set together")
            params.update({"crop_x": crop_x, "crop_y": crop_y, "crop_w": crop_w, "crop_h": crop_h})
        if privacy_blur:
            params["privacy_blur"] = True
        timeout = 100.0 if from_pointing else 60.0
        result = await _send("camera_cutout", device_id, "cutout", params, timeout=timeout)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Cut-out failed: {err_text(result)}{timing_text(result)}")]
        contents = image_contents(result, "Cut-out")
        d = result.get("data") or {}
        box_out = d.get("object_box_frame") or d.get("object_box") or {}
        note = persist(result, "camera_cutout", device_id, {"save_to": save_to, "overwrite": overwrite, **params})
        sel = d.get("selection") or {}
        extra = (
            f"object box {box_out.get('x')},{box_out.get('y')} {box_out.get('w')}x{box_out.get('h')} (frame coords), "
            f"area {float(d.get('area_fraction') or 0) * 100:.1f}% of the captured image, background {d.get('background')}, "
            f"from a {d.get('source_width')}x{d.get('source_height')} capture, "
            f"segmentation {d.get('segment_ms')} ms, refinement {d.get('refine_ms')} ms"
            + (f", selected {json.dumps(sel)}" if sel else "")
            + (f", pointed at {d['pointed_at']}" if d.get("pointed_at") else "")
            + (f", faces blurred {d['faces_blurred']}" if d.get("faces_blurred") else "")
            + (f"; note: {d['note']}" if d.get("note") else "")
        )
        contents[0] = TextContent(type="text", text=contents[0].text + note + "\n" + extra)
        return contents
