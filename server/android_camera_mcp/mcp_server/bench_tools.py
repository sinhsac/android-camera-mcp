"""Time-based "bench" tools: LED probe, burst contact sheet, wait for change.

These run on the phone's live analysis stream (~30 fps) and return numbers
or one composite image, so an agent can check blinking LEDs, a moving
mechanism or a screen update without pulling dozens of frames.
"""

from __future__ import annotations

import json
import time
from typing import Any, Callable, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import TextContent

from ..imaging import cell_to_crop, parse_grid

# Seconds the gateway may wait beyond the phone-side duration (first frame,
# encoding, transfer).
_MARGIN_S = 12.0


def _region_from(spec: Dict[str, Any], index: int, grid: Optional[str]) -> Dict[str, Any]:
    """One probe region: {id?, x, y, w, h} or {id?, cell: "C4" | "C4:E6"}."""
    rid = str(spec.get("id") or f"roi{index + 1}")
    if spec.get("cell"):
        cols, rows = parse_grid(spec.get("grid") or grid or "8x6")
        x, y, w, h = cell_to_crop(str(spec["cell"]), cols, rows)
    else:
        try:
            x, y, w, h = (float(spec[k]) for k in ("x", "y", "w", "h"))
        except (KeyError, TypeError, ValueError):
            raise ValueError(f"region {rid}: give x, y, w, h (0..1) or cell")
    if w <= 0 or h <= 0 or x < 0 or y < 0 or x + w > 1.0001 or y + h > 1.0001:
        raise ValueError(f"region {rid}: must lie inside the image (0..1)")
    return {"id": rid, "x": round(x, 4), "y": round(y, 4), "w": round(w, 4), "h": round(h, 4)}


def _area(
    x: Optional[float], y: Optional[float], w: Optional[float], h: Optional[float],
    crop_cell: Optional[str], grid: Optional[str],
) -> Optional[Dict[str, float]]:
    """Optional region from x/y/w/h or a grid cell; None means the whole frame."""
    if crop_cell:
        cols, rows = parse_grid(grid or "8x6")
        base = (x, y, w, h) if None not in (x, y, w, h) else None
        cx, cy, cw, ch = cell_to_crop(crop_cell, cols, rows, base)
        return {"x": cx, "y": cy, "w": cw, "h": ch}
    vals = (x, y, w, h)
    if all(v is None for v in vals):
        return None
    if any(v is None for v in vals):
        raise ValueError("x, y, w and h must be set together")
    return {"x": float(x), "y": float(y), "w": float(w), "h": float(h)}


def _fmt_region(r: Dict[str, Any]) -> str:
    box = r.get("box") or {}
    parts = [f"- {r.get('id')} [{box.get('x')},{box.get('y')} {box.get('w')}x{box.get('h')}]: {r.get('state')}"]
    if r.get("color"):
        parts.append(str(r["color"]))
    if r.get("frequency_hz") is not None:
        parts.append(f"{r['frequency_hz']:.2f} Hz")
    if r.get("duty") is not None and r.get("state") == "blinking":
        parts.append(f"duty {r['duty'] * 100:.0f}%")
    if r.get("period_ms") is not None:
        jitter = r.get("period_jitter_ms")
        parts.append(f"period {r['period_ms']:.0f} ms" + (f" ±{jitter:.0f}" if jitter is not None else ""))
    if r.get("lit") is not None:
        parts.append("lit" if r["lit"] else "dark")
    b = r.get("brightness") or {}
    parts.append(f"brightness {b.get('mean')} ({b.get('min')}-{b.get('max')})")
    if r.get("state") in ("turned_on", "turned_off") and r.get("edges_ms"):
        parts.append(f"at {r['edges_ms'][0]} ms")
    line = " ".join(parts)
    for w in r.get("warnings") or []:
        line += f"\n    warning: {w}"
    return line


def register_bench_tools(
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
    """Add camera_probe, camera_burst and camera_wait to ``mcp``."""

    async def _send(tool: str, device_id: str, action: str, params: Dict[str, Any], timeout: float) -> Dict[str, Any]:
        t0 = time.monotonic()
        try:
            result = await backend.send_command(device_id, action, params=params, timeout=timeout)
        except Exception as e:  # gateway down / API error
            trace(tool, device_id, t0, error=e)
            return {"success": False, "error": {"code": "GATEWAY_ERROR", "message": gateway_error(e)}}
        trace(tool, device_id, t0, result)
        return result

    @mcp.tool()
    async def camera_probe(
        device_id: str,
        regions: List[Dict[str, Any]],
        duration_s: float = 5.0,
        grid: Optional[str] = None,
        min_contrast: Optional[float] = None,
        series: bool = False,
    ) -> str:
        """Watch up to 8 small regions (LEDs, indicators) for a few seconds on
        the phone and report, per region: state (blinking | steady |
        turned_on | turned_off | changing), colour, blink frequency (Hz),
        duty cycle, period and on/off timing (pattern_ms), brightness.
        No image is transferred, so it is cheap to repeat.

        regions: [{"id": "led1", "x": .., "y": .., "w": .., "h": ..}] in 0..1
          upright image coords (from camera_preview / camera_analyze boxes), or
          [{"id": "led1", "cell": "C4"}] using the labelled grid (grid="8x6"
          or the value printed on a grid image). Keep regions tight around the
          light.
        duration_s: 0.5-30 (default 5). Frames are sampled at ~30 fps, so
          blink rates up to ~12 Hz are measurable; PWM dimming reads as steady.
        For reliable colour and on/off, use a short manual exposure first
        (camera_set_exposure iso=100 exposure_time_ms=1..4) when the camera
        lists manual_exposure; bright LEDs otherwise saturate to white.
        series=true adds up to 120 [t_ms, brightness] samples per region.
        """
        missing = await missing_feature(device_id, "probe")
        if missing:
            return f"Probe failed: {missing}"
        if not isinstance(regions, list) or not 1 <= len(regions) <= 8:
            return "Probe failed: [INVALID_ARGUMENT] regions must be a list of 1..8 regions"
        try:
            rois = [_region_from(r if isinstance(r, dict) else {}, i, grid) for i, r in enumerate(regions)]
        except ValueError as e:
            return f"Probe failed: [INVALID_ARGUMENT] {e}"
        duration = max(0.5, min(30.0, float(duration_s)))
        params: Dict[str, Any] = {"rois": rois, "duration_s": duration, "series": bool(series)}
        if min_contrast is not None:
            params["min_contrast"] = float(min_contrast)
        result = await _send("camera_probe", device_id, "probe", params, timeout=duration + _MARGIN_S)
        if not result.get("success"):
            return f"Probe failed: {err_text(result)}{timing_text(result)}"
        d = result.get("data") or {}
        lines = [
            f"Probe {d.get('frames')} frames over {d.get('duration_ms')} ms at {d.get('fps')} fps, "
            f"camera_id={d.get('camera_id')}"
            + (f", started {d['host_started_at']}" if d.get("host_started_at") else "")
            + timing_text(result)
        ]
        lines += [_fmt_region(r) for r in d.get("rois") or [] if isinstance(r, dict)]
        compact = {k: d.get(k) for k in ("frames", "duration_ms", "fps", "host_started_at", "rois")}
        lines.append("JSON: " + json.dumps(compact, separators=(",", ":"))[:12000])
        return "\n".join(lines)

    @mcp.tool()
    async def camera_burst(
        device_id: str,
        frames: int = 8,
        fps: float = 5.0,
        max_dimension: int = 1600,
        jpeg_quality: int = 80,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        crop_cell: Optional[str] = None,
        grid: Optional[str] = None,
        privacy_blur: Optional[bool] = None,
        target: bool = False,
        save_to: Optional[str] = None,
        overwrite: bool = False,
    ) -> list:
        """Capture a short burst from the live feed and return ONE contact-sheet
        image: frames tiled left-to-right, top-to-bottom, each labelled with
        its number and time (+ms). Use it to see motion: a servo sweep, a
        robot turning, a display booting, a relay clicking.

        frames: 2-24 (default 8). fps: 0.5-15 (default 5); the phone samples
        at most ~30 fps. max_dimension: long edge of the whole sheet
        (320-2048, default 1600). crop_*/crop_cell (+grid): limit tiles to a
        region so each tile shows more detail. save_to: also write the sheet
        to a project path.
        """
        missing = await missing_feature(device_id, "burst")
        if missing:
            return [TextContent(type="text", text=f"Burst failed: {missing}")]
        try:
            area = _area(crop_x, crop_y, crop_w, crop_h, crop_cell, grid)
        except ValueError as e:
            return [TextContent(type="text", text=f"Burst failed: [INVALID_ARGUMENT] {e}")]
        n = max(2, min(24, int(frames)))
        rate = max(0.5, min(15.0, float(fps)))
        params: Dict[str, Any] = {
            "frames": n,
            "fps": rate,
            "max_dimension": max(320, min(2048, int(max_dimension))),
            "quality": max(1, min(100, int(jpeg_quality))),
        }
        if area:
            params.update({"crop_x": area["x"], "crop_y": area["y"], "crop_w": area["w"], "crop_h": area["h"]})
        if privacy_blur:
            params["privacy_blur"] = True
        if target:
            gate = await missing_feature(device_id, "target")
            if gate:
                return [TextContent(type="text", text=f"Burst failed: {gate}")]
            params["target"] = True  # tiles follow the tracked target
        result = await _send("camera_burst", device_id, "burst", params, timeout=n / rate + _MARGIN_S)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Burst failed: {err_text(result)}{timing_text(result)}")]
        contents = image_contents(result, "Burst sheet")
        d = result.get("data") or {}
        note = persist(result, "camera_burst", device_id, {"save_to": save_to, "overwrite": overwrite, **params})
        times = d.get("frame_times_ms") or []
        extra = (
            f"{d.get('frames')} frames in a {d.get('cols')}x{d.get('rows')} grid at {d.get('fps')} fps; "
            f"frame times ms: {times}"
            + (f"; started {d['host_started_at']}" if d.get("host_started_at") else "")
        )
        contents[0] = TextContent(type="text", text=contents[0].text + note + "\n" + extra)
        return contents

    @mcp.tool()
    async def camera_wait(
        device_id: str,
        mode: str = "change",
        x: Optional[float] = None,
        y: Optional[float] = None,
        w: Optional[float] = None,
        h: Optional[float] = None,
        crop_cell: Optional[str] = None,
        grid: Optional[str] = None,
        threshold: Optional[float] = None,
        stable_s: float = 1.0,
        timeout_s: float = 20.0,
        include_image: bool = True,
        max_dimension: int = 1280,
        gesture: str = "Thumb_Up",
        privacy_blur: Optional[bool] = None,
        target: bool = False,
        save_to: Optional[str] = None,
        overwrite: bool = False,
    ) -> list:
        """Block until something happens in the scene (or a region), watched on
        the phone at ~30 fps:
        - mode="change": returns when part of the region differs from how it
          looked at the start (e.g. an OLED shows text, an LED turns on, a
          part is placed). Global brightness drift is ignored.
        - mode="stable": returns once nothing has moved for stable_s seconds
          (e.g. a robot or servo has stopped).
        Region: x/y/w/h (0..1) or crop_cell (+grid); default whole frame.
        threshold: fraction of the region that must change (change, default
        0.02) or may still change (stable, default 0.01). timeout_s: 1-60.
        Returns reason (changed | stable | timeout | camera_moving), elapsed
        ms, changed fraction and the changed box (0..1 frame coords), plus a
        before/after image with the change outlined (include_image=false for
        numbers only). camera_moving means most of the frame changed: the
        phone itself moved, so results are not meaningful (e.g. on a robot).
        To catch the effect of an action (flashing firmware, sending a serial
        command), the first frame must be taken before the action: start the
        action in the background with a short delay (e.g. a background shell
        `sleep 2 && make flash`) or as a parallel tool call, then call this.
        Other camera calls for this phone queue until the wait ends.

        With the 'gestures' model enabled (camera_ml), three more modes use
        hand tracking instead of pixels:
        - "hands_clear": until no hand is in view for stable_s (default 0.5)
          — capture the board without the person's hands in the way.
        - "gesture": until a hand shows `gesture` (Thumb_Up, Open_Palm,
          Pointing_Up, Victory, Closed_Fist, Thumb_Down, ILoveYou) — e.g.
          ask the person to give a thumbs-up when they have finished wiring.
        - "pointing": until a pointing index finger is held still; returns
          `point` (0..1) of the fingertip and marks it on the image — the
          person shows you which part they mean.
        """
        missing = await missing_feature(device_id, "wait_change")
        if missing:
            return [TextContent(type="text", text=f"Wait failed: {missing}")]
        mode = (mode or "change").lower().strip()
        hand_modes = ("hands_clear", "gesture", "pointing")
        if mode not in ("change", "stable") + hand_modes:
            return [TextContent(type="text", text="Wait failed: [INVALID_ARGUMENT] mode must be change | stable | hands_clear | gesture | pointing")]
        if mode in hand_modes:
            missing = await missing_feature(device_id, "wait_hands")
            if missing:
                return [TextContent(type="text", text=f"Wait failed: {missing}")]
        try:
            area = _area(x, y, w, h, crop_cell, grid)
        except ValueError as e:
            return [TextContent(type="text", text=f"Wait failed: [INVALID_ARGUMENT] {e}")]
        timeout = max(1.0, min(60.0, float(timeout_s)))
        params: Dict[str, Any] = {
            "mode": mode,
            "stable_s": max(0.2, min(30.0, float(stable_s))),
            "timeout_s": timeout,
            "include_image": bool(include_image),
            "max_dimension": max(320, min(2048, int(max_dimension))),
        }
        if threshold is not None:
            params["threshold"] = max(0.001, min(1.0, float(threshold)))
        if area:
            params.update(area)
        if mode == "gesture":
            params["gesture"] = gesture
        if privacy_blur:
            params["privacy_blur"] = True
        if target:
            gate = await missing_feature(device_id, "target")
            if gate:
                return [TextContent(type="text", text=f"Wait failed: {gate}")]
            params["target"] = True  # region = the tracked target
        result = await _send("camera_wait", device_id, "wait_change", params, timeout=timeout + _MARGIN_S)
        if not result.get("success"):
            return [TextContent(type="text", text=f"Wait failed: {err_text(result)}{timing_text(result)}")]
        d = result.get("data") or {}
        box = d.get("changed_box")
        if mode in hand_modes:
            hands = d.get("hands") or []
            pt = d.get("point")
            summary = (
                f"Wait ({mode}): {d.get('reason')} after {d.get('elapsed_ms')} ms, {d.get('checks')} checks, "
                f"{len(hands)} hand(s) in the last frame"
                + (f", pointing at {pt.get('x')},{pt.get('y')}" if isinstance(pt, dict) else "")
                + "".join(
                    f"; {h.get('handedness')} hand gesture={h.get('gesture')} pointing={h.get('pointing')}"
                    for h in hands if isinstance(h, dict)
                )
                + timing_text(result)
            )
            if not result.get("image"):
                return [TextContent(type="text", text=summary)]
            contents = image_contents(result, "Last frame")
            note = persist(result, "camera_wait", device_id, {"save_to": save_to, "overwrite": overwrite, **params})
            contents[0] = TextContent(type="text", text=summary + "\n" + contents[0].text + note)
            return contents
        summary = (
            f"Wait ({mode}): {d.get('reason')} after {d.get('elapsed_ms')} ms, "
            f"changed {float(d.get('changed_fraction') or 0) * 100:.1f}% "
            f"(max {float(d.get('max_changed_fraction') or 0) * 100:.1f}%), frames {d.get('frames')}"
            + (f", changed box {box.get('x')},{box.get('y')} {box.get('w')}x{box.get('h')}" if isinstance(box, dict) else "")
            + (", CAMERA MOVING" if d.get("camera_moving") else "")
            + (f", started {d['host_started_at']}" if d.get("host_started_at") else "")
            + timing_text(result)
        )
        if not result.get("image"):
            return [TextContent(type="text", text=summary)]
        contents = image_contents(result, "Before/after")
        note = persist(result, "camera_wait", device_id, {"save_to": save_to, "overwrite": overwrite, **params})
        contents[0] = TextContent(type="text", text=summary + "\n" + contents[0].text + note)
        return contents
