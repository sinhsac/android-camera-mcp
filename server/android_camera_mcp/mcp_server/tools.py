"""MCP tool definitions for the Android Camera system.

Design goals:
- Every tool returns a clear text/image result; never hangs the AI on a dead phone.
- Calls for one phone are queued in order by the gateway, so an agent that
  fires a control and a capture back to back gets both done instead of a
  RATE_LIMITED error.
- Controls are capability-aware: the phone reports what the active camera
  supports and answers UNSUPPORTED_CONTROL for anything else.
- Each result carries a timing line (queue / phone / transfer) for debugging.

The tools talk to a "backend" with the GatewayServer method surface:
list_devices, get_device, status, capture, preview, stream_*, send_command.
In normal use this is a GatewayClient that forwards calls to the gateway daemon.
"""

from __future__ import annotations

import base64
import json
import logging
import time
from typing import Any, Dict, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.types import ImageContent, TextContent

from .gateway_client import GatewayUnavailable

logger = logging.getLogger("mcp_camera")

# Most LLM vision inputs are downscaled to ~1.5K px anyway. Sending full
# 12+ MP images only costs upload time and can exceed client image limits.
DEFAULT_MAX_DIMENSION = 1600
PREVIEW_MAX_DIMENSION = 640

INSTRUCTIONS = """\
Control Android phones acting as remote cameras on the local network.

Workflow:
1. Call camera_list first to get the device_id.
2. Call ONE camera tool at a time and wait for its result. Look at the returned
   image before deciding the next action; do not fire captures in parallel or
   in a loop.
3. Calls for the same phone are queued in order and a capture that comes too
   early waits for the ~1.5 s cooldown, so you never need to retry for pacing.
   RATE_LIMITED only means several calls are already queued: wait for them.
4. camera_preview gives a fast low-resolution frame for framing checks.
   camera_capture gives a full-quality still. To inspect a region without
   transferring a huge image: preview → choose crop_x/y/w/h (0..1) →
   camera_capture with those crop_* and max_dimension=1600. The phone crops
   before upload. zoom_ratio zooms the optics/digital FOV first; crop zooms
   further into the resulting frame.
8. Prefer camera_analyze first when you need text, meter readings, labels or
   barcodes: OCR and barcodes run on the phone and return JSON (boxes + text)
   with no large image. Use the returned crop boxes with camera_capture.
   stats.exposure / stats.focus tell you whether to enable torch or refocus.
5. To watch a scene over time: camera_stream_start, then camera_stream_frame
   (pass after_sequence from the previous frame to get a newer one), then
   camera_stream_stop. A stream also stops by itself after duration_s, or when
   no frame was requested for idle_timeout_s.
6. On DEVICE_OFFLINE, REQUEST_TIMEOUT or GATEWAY_UNAVAILABLE: wait a few
   seconds and call camera_list before retrying once. Do not loop.
7. Controls not listed for the active camera return UNSUPPORTED_CONTROL.
9. LEDs, LCD/OLED screens and instruments: auto exposure blows out bright
   LEDs and screens flicker. If the camera lists manual_exposure, use
   camera_set_exposure(iso=100, exposure_time_ms=2..10) for LEDs and
   antibanding="50hz"/"60hz" (mains frequency) against flicker; camera_status
   shows what auto exposure chose under settings.measured. To read one
   component, focus on it: camera_set_focus(x=..., y=...) (focus_point) or
   focus_x/focus_y on camera_capture. Return with mode="auto" /
   camera_set_focus("continuous").
"""


def _err_text(result: Dict[str, Any]) -> str:
    err = result.get("error") or {}
    return f"[{err.get('code', 'UNKNOWN')}] {err.get('message', 'unknown error')}"


def _gateway_error(e: Exception) -> str:
    if isinstance(e, GatewayUnavailable):
        return f"[GATEWAY_UNAVAILABLE] {e}"
    return f"[GATEWAY_ERROR] {e}"


def _timing_text(result: Dict[str, Any]) -> str:
    t = result.get("timing") or {}
    if not t:
        return ""
    parts = [f"total {t.get('total_ms')} ms"]
    for key, label in (("queue_ms", "queued"), ("device_ms", "phone"), ("transfer_ms", "transfer")):
        if t.get(key):
            parts.append(f"{label} {t[key]} ms")
    return " (" + ", ".join(parts) + ")"


def _describe_cameras(caps: Dict[str, Any]) -> str:
    cams = caps.get("cameras")
    if not isinstance(cams, list) or not cams:
        return str(caps.get("camera_ids"))
    parts = []
    for c in cams:
        if isinstance(c, dict):
            parts.append(f"{c.get('id')}({c.get('facing')})")
    return ", ".join(parts)


def _describe_health(health: Any) -> str:
    if not isinstance(health, dict) or not health:
        return ""
    parts = []
    if health.get("battery_pct") is not None:
        plug = " charging" if health.get("charging") else ""
        parts.append(f"battery {health['battery_pct']}%{plug}")
    if health.get("thermal"):
        parts.append(f"thermal {health['thermal']}")
    return " " + ", ".join(parts) if parts else ""


def _image_contents(result: Dict[str, Any], label: str) -> List[Any]:
    data = result.get("data") or {}
    image = result.get("image")
    extra = ""
    if data.get("source"):
        extra += f", source={data['source']}"
    if data.get("sequence") is not None:
        extra += f", sequence={data['sequence']}, age={data.get('age_ms')} ms"
    contents: List[Any] = [
        TextContent(
            type="text",
            text=(
                f"{label} {data.get('width')}x{data.get('height')} JPEG, "
                f"camera_id={data.get('camera_id')}, "
                f"{len(image) if image else 0} bytes{extra}{_timing_text(result)}"
            ),
        )
    ]
    if image:
        contents.append(
            ImageContent(
                type="image",
                data=base64.b64encode(image).decode("ascii"),
                mimeType="image/jpeg",
            )
        )
    else:
        contents.append(TextContent(type="text", text="(No JPEG payload received)"))
    return contents


def _trace(tool: str, device_id: Optional[str], t0: float, result: Any = None, error: Any = None) -> None:
    ms = int((time.monotonic() - t0) * 1000)
    if error is not None:
        logger.warning("tool %s device=%s failed after %d ms: %s", tool, device_id, ms, error)
        return
    if isinstance(result, dict):
        ok = result.get("success")
        code = None if ok else (result.get("error") or {}).get("code")
        logger.info(
            "tool %s device=%s req=%s %s in %d ms",
            tool, device_id, result.get("request_id", "-"), "OK" if ok else code, ms,
        )
    else:
        logger.info("tool %s device=%s done in %d ms", tool, device_id, ms)


def create_mcp_server(backend: Any) -> FastMCP:
    mcp = FastMCP("android-camera", instructions=INSTRUCTIONS)

    async def _control(
        tool: str, device_id: str, action: str, params: Dict[str, Any], timeout: float = 10.0
    ) -> Dict[str, Any]:
        t0 = time.monotonic()
        try:
            result = await backend.send_command(device_id, action, params=params, timeout=timeout)
        except Exception as e:
            _trace(tool, device_id, t0, error=e)
            code = "GATEWAY_UNAVAILABLE" if isinstance(e, GatewayUnavailable) else "GATEWAY_ERROR"
            return {"success": False, "error": {"code": code, "message": str(e)}}
        _trace(tool, device_id, t0, result)
        return result

    async def _missing_controls(
        device_id: str, needed: List[str], camera_id: Optional[str] = None,
    ) -> Optional[str]:
        """Error text when the camera does not report every control in
        `needed`, else None. Older app versions ignore parameters they do not
        know, so this is checked here instead of trusting a silent success.

        The active camera is checked, or the `camera_id` camera when the call
        switches to it first (its entry in capabilities.cameras). Unknown or
        offline devices and unknown camera ids pass; the command itself
        reports those."""
        if not needed:
            return None
        try:
            info = await backend.get_device(device_id)
        except Exception:
            return None
        if not info:
            return None
        caps = info.get("capabilities") or {}
        controls = caps.get("controls") or []
        which = f"Active camera {info.get('camera_id')}"
        hint = "pick another camera with camera_select_lens"
        if camera_id is not None:
            entry = next(
                (c for c in caps.get("cameras") or []
                 if isinstance(c, dict) and str(c.get("id")) == str(camera_id)),
                None,
            )
            if entry is not None:
                controls = entry.get("controls") or []
                which = f"Camera {camera_id}"
                hint = "choose a camera_id whose controls include it (see camera_info)"
            elif str(camera_id) != str(info.get("camera_id")):
                return None
        missing = [c for c in needed if c not in controls]
        if not missing:
            return None
        return (
            f"[UNSUPPORTED_CONTROL] {which} does not report "
            f"{', '.join(missing)} (controls: {controls}). Update the phone app or {hint}."
        )

    async def _image_call(tool: str, device_id: str, label: str, coro: Any) -> list:
        t0 = time.monotonic()
        try:
            result = await coro
        except Exception as e:
            _trace(tool, device_id, t0, error=e)
            return [TextContent(type="text", text=f"{label} failed: {_gateway_error(e)}")]
        _trace(tool, device_id, t0, result)
        if not result.get("success"):
            return [
                TextContent(
                    type="text", text=f"{label} failed: {_err_text(result)}{_timing_text(result)}"
                )
            ]
        return _image_contents(result, label)

    # ---- Discovery ----

    @mcp.tool()
    async def camera_list() -> str:
        """List connected Android camera agents, online status and capabilities.

        Call this before any capture. Devices without a recent heartbeat are marked offline.
        """
        t0 = time.monotonic()
        try:
            devices = await backend.list_devices()
        except Exception as e:
            _trace("camera_list", None, t0, error=e)
            return _gateway_error(e)
        _trace("camera_list", None, t0)
        if not devices:
            return (
                "No Android camera agents are currently connected. "
                "Open the app on the phone and connect to this gateway."
            )
        lines = []
        for d in devices:
            online = "online" if d.get("online") else "OFFLINE/stale"
            caps = d.get("capabilities") or {}
            stream = d.get("stream")
            stream_txt = f" streaming={stream.get('stream_id')}" if stream else ""
            lines.append(
                f"- {d['device_id']}: {d.get('device_name')} [{online}] "
                f"app={d.get('app_version')} state={d.get('state')} "
                f"active_camera={d.get('camera_id')} "
                f"cameras=[{_describe_cameras(caps)}] "
                f"controls={caps.get('controls')}{stream_txt}{_describe_health(d.get('health'))}"
            )
        return "Connected devices:\n" + "\n".join(lines)

    @mcp.tool()
    async def camera_info(device_id: str) -> str:
        """Detailed info for a device: per-camera capabilities (zoom range,
        exposure range, flash, manual focus), active camera, stream, queue,
        battery/thermal and pending commands."""
        t0 = time.monotonic()
        try:
            info = await backend.get_device(device_id)
        except Exception as e:
            _trace("camera_info", device_id, t0, error=e)
            return _gateway_error(e)
        _trace("camera_info", device_id, t0)
        if not info:
            return f"Device '{device_id}' is not connected. Use camera_list."
        return json.dumps(info, indent=2, default=str)

    @mcp.tool()
    async def camera_status(device_id: str) -> str:
        """Ask the phone for its live state: idle/capturing/streaming, active
        camera, battery, charging, thermal status and app uptime."""
        t0 = time.monotonic()
        try:
            result = await backend.status(device_id)
        except Exception as e:
            _trace("camera_status", device_id, t0, error=e)
            return _gateway_error(e)
        _trace("camera_status", device_id, t0, result)
        if not result.get("success"):
            return f"Failed: {_err_text(result)}"
        return json.dumps(result.get("data") or {}, indent=2, default=str) + _timing_text(result)

    # ---- Capture ----

    @mcp.tool()
    async def camera_capture(
        device_id: str,
        camera_id: Optional[str] = None,
        max_dimension: int = DEFAULT_MAX_DIMENSION,
        width: Optional[int] = None,
        height: Optional[int] = None,
        jpeg_quality: int = 90,
        zoom_ratio: Optional[float] = None,
        torch: Optional[bool] = None,
        flash_mode: Optional[str] = None,
        focus_mode: Optional[str] = None,
        exposure_compensation: Optional[int] = None,
        preset: Optional[str] = None,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        focus_x: Optional[float] = None,
        focus_y: Optional[float] = None,
    ) -> list:
        """Capture a JPEG still, optionally cropped on the phone, and return it.

        Calls are queued per phone; a capture within ~1.5 s of the previous
        one waits for the cooldown automatically.
        Size: the image is downscaled to fit within max_dimension on its long
        edge (default 1600) and within width x height if given. Aspect ratio is
        kept and the image is never upscaled. Use max_dimension=0 for the full
        sensor resolution (large and slow).
        camera_id: switch to this camera before capturing (see camera_info).
        flash_mode: off | auto | on (if the camera has a flash)
        focus_mode: auto (one AF scan) | continuous
        exposure_compensation: integer EV steps within the camera's range
        preset: optional profile applied on the phone before explicit params —
          general | document | macro | low_light. Explicit args always win.
        crop_x/y/w/h: normalized ROI in upright image coords (0..1). Cropped
        on the phone before transfer — only the region is sent. When set,
        max_dimension applies to the cropped region. Typical workflow:
        camera_preview → decide ROI → camera_capture(crop_*, max_dimension=1600).
        Combine with zoom_ratio for optical/digital zoom into the scene first.
        focus_x/focus_y: focus and meter on this point (0..1, same upright
        coords as crop_*) before the shot; the focus is then held there. Needs
        focus_point in the controls of the camera used (camera_id if given).
        """
        if focus_x is not None or focus_y is not None:
            if focus_x is None or focus_y is None:
                return [TextContent(type="text", text="Capture failed: [INVALID_ARGUMENT] focus_x and focus_y must be set together")]
            missing = await _missing_controls(device_id, ["focus_point"], camera_id=camera_id)
            if missing:
                return [TextContent(type="text", text=f"Capture failed: {missing}")]
        return await _image_call(
            "camera_capture",
            device_id,
            "Capture",
            backend.capture(
                device_id=device_id,
                camera_id=camera_id,
                width=width,
                height=height,
                max_dimension=max_dimension if max_dimension and max_dimension > 0 else None,
                jpeg_quality=jpeg_quality,
                zoom_ratio=zoom_ratio,
                torch=torch,
                flash_mode=flash_mode,
                focus_mode=focus_mode,
                exposure_compensation=exposure_compensation,
                preset=preset,
                crop_x=crop_x,
                crop_y=crop_y,
                crop_w=crop_w,
                crop_h=crop_h,
                focus_x=focus_x,
                focus_y=focus_y,
            ),
        )

    @mcp.tool()
    async def camera_preview(
        device_id: str,
        max_dimension: int = PREVIEW_MAX_DIMENSION,
        jpeg_quality: int = 70,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
    ) -> list:
        """Fast low-resolution frame (default 640 px long edge) to check framing
        before a full capture. Taken from the live camera feed without the
        still-capture sequence, so it is much faster than camera_capture.
        max_dimension: 160-1280.
        crop_*: optional normalized ROI cropped on the phone (same coords as
        camera_capture) — useful to verify a region before a high-res crop."""
        return await _image_call(
            "camera_preview",
            device_id,
            "Preview",
            backend.preview(
                device_id=device_id,
                max_dimension=max_dimension,
                jpeg_quality=jpeg_quality,
                crop_x=crop_x,
                crop_y=crop_y,
                crop_w=crop_w,
                crop_h=crop_h,
            ),
        )


    @mcp.tool()
    async def camera_analyze(
        device_id: str,
        max_dimension: int = 1280,
        still: bool = False,
        include_image: bool = False,
        ocr: bool = True,
        barcodes: bool = True,
        stats: bool = True,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
    ) -> list:
        """On-device scene analysis: OCR, barcodes and exposure/focus hints.

        Runs entirely on the phone (ML Kit). By default returns structured text
        only — no JPEG — so it is cheap to call often.
        text_blocks / barcodes include normalized boxes (x,y,w,h in 0..1) you
        can pass to camera_capture as crop_* to fetch a high-res ROI.
        stats.exposure is dark|ok|bright; stats.focus is blurry|soft|sharp.
        still=true forces a full still instead of a live preview frame.
        include_image=true also returns the analyzed JPEG (larger payload).
        """
        t0 = time.monotonic()
        try:
            result = await backend.analyze(
                device_id=device_id,
                max_dimension=max_dimension,
                still=still,
                include_image=include_image,
                ocr=ocr,
                barcodes=barcodes,
                stats=stats,
                crop_x=crop_x,
                crop_y=crop_y,
                crop_w=crop_w,
                crop_h=crop_h,
            )
        except Exception as e:
            _trace("camera_analyze", device_id, t0, error=e)
            return [TextContent(type="text", text=f"Analyze failed: {_gateway_error(e)}")]
        _trace("camera_analyze", device_id, t0, result)
        if not result.get("success"):
            return [
                TextContent(
                    type="text",
                    text=f"Analyze failed: {_err_text(result)}{_timing_text(result)}",
                )
            ]
        data = result.get("data") or {}
        summary = data.get("summary") or "(no summary)"
        lines = [
            f"Analyze {data.get('width')}x{data.get('height')} "
            f"source={data.get('source')} box_space={data.get('box_space')} "
            f"analyze_ms={data.get('analyze_ms')}{_timing_text(result)}",
            summary,
        ]
        blocks = data.get("text_blocks") or []
        if blocks:
            lines.append("Text blocks (use x,y,w,h as crop_*):")
            for b in blocks[:25]:
                if not isinstance(b, dict):
                    continue
                lines.append(
                    f"  [{b.get('x')},{b.get('y')} {b.get('w')}x{b.get('h')}] {b.get('text')}"
                )
        codes = data.get("barcodes") or []
        if codes:
            lines.append("Barcodes:")
            for c in codes:
                if not isinstance(c, dict):
                    continue
                lines.append(
                    f"  {c.get('format')}: {c.get('text')} "
                    f"box=({c.get('x')},{c.get('y')},{c.get('w')},{c.get('h')})"
                )
        st = data.get("stats") or {}
        if st:
            lines.append(
                f"Stats: exposure={st.get('exposure')} focus={st.get('focus')} "
                f"brightness={st.get('brightness')} contrast={st.get('contrast')} "
                f"sharpness={st.get('sharpness')}"
            )
            for h in st.get("hints") or []:
                lines.append(f"  hint: {h}")
        lines.append(
            "JSON: "
            + json.dumps(
                {
                    "text": data.get("text"),
                    "text_blocks": blocks,
                    "barcodes": codes,
                    "stats": st,
                    "box_space": data.get("box_space"),
                    "crop": data.get("crop"),
                },
                ensure_ascii=False,
            )[:8000]
        )
        contents: List[Any] = [TextContent(type="text", text="\n".join(lines))]
        if include_image and result.get("image"):
            contents.extend(_image_contents(result, "Analyze frame")[1:])
        return contents

    # ---- Streaming ----

    @mcp.tool()
    async def camera_stream_start(
        device_id: str,
        fps: float = 1.0,
        max_dimension: int = 640,
        jpeg_quality: int = 70,
        duration_s: float = 60.0,
        idle_timeout_s: float = 30.0,
    ) -> str:
        """Start a temporary low-FPS preview stream. Then read frames with
        camera_stream_frame and end with camera_stream_stop.

        fps: 0.2-5. max_dimension: 160-1280. duration_s: 5-300 (auto stop).
        idle_timeout_s: 5-120; the stream stops when no frame is requested for
        this long. The gateway only keeps the newest frame."""
        t0 = time.monotonic()
        try:
            result = await backend.stream_start(
                device_id,
                fps=fps,
                max_dimension=max_dimension,
                jpeg_quality=jpeg_quality,
                duration_s=duration_s,
                idle_timeout_s=idle_timeout_s,
            )
        except Exception as e:
            _trace("camera_stream_start", device_id, t0, error=e)
            return _gateway_error(e)
        _trace("camera_stream_start", device_id, t0, result)
        if not result.get("success"):
            return f"Failed: {_err_text(result)}"
        d = result.get("data") or {}
        return (
            f"Stream {d.get('stream_id')} started: {d.get('fps')} fps, "
            f"{d.get('max_dimension')} px, stops after {d.get('duration_s')} s "
            f"or {d.get('idle_timeout_s')} s without camera_stream_frame."
        )

    @mcp.tool()
    async def camera_stream_frame(
        device_id: str, after_sequence: Optional[int] = None, wait_s: float = 5.0
    ) -> list:
        """Newest frame of the active stream.

        after_sequence: pass the sequence of the last frame you saw to wait
        (up to wait_s, max 30) for a newer one. Omit it to get the latest
        frame immediately."""
        return await _image_call(
            "camera_stream_frame",
            device_id,
            "Frame",
            backend.stream_frame(device_id, after_sequence=after_sequence, wait_s=wait_s),
        )

    @mcp.tool()
    async def camera_stream_stop(device_id: str) -> str:
        """Stop the preview stream. Safe to call when nothing is streaming."""
        t0 = time.monotonic()
        try:
            result = await backend.stream_stop(device_id)
        except Exception as e:
            _trace("camera_stream_stop", device_id, t0, error=e)
            return _gateway_error(e)
        _trace("camera_stream_stop", device_id, t0, result)
        d = result.get("data") or {}
        if not d.get("was_active"):
            return "No stream was active."
        s = d.get("stream") or {}
        return f"Stream {s.get('stream_id')} stopped after {s.get('frames_received')} frames."

    # ---- Controls ----

    @mcp.tool()
    async def camera_set_zoom(device_id: str, zoom_ratio: float) -> str:
        """Set the zoom ratio on the active camera. The phone clamps it to the
        supported range (see zoom_range in camera_info; values below 1.0 are
        possible on cameras with an ultra-wide range)."""
        result = await _control("camera_set_zoom", device_id, "set_zoom", {"zoom_ratio": zoom_ratio})
        if result.get("success"):
            data = result.get("data") or {}
            return f"Zoom set to {data.get('zoom_ratio', zoom_ratio)}{_timing_text(result)}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_torch(device_id: str, enabled: bool) -> str:
        """Enable or disable the torch (continuous light) on the active camera."""
        result = await _control("camera_set_torch", device_id, "set_torch", {"enabled": enabled})
        if result.get("success"):
            return f"Torch {'ON' if enabled else 'OFF'}{_timing_text(result)}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_flash(device_id: str, mode: str) -> str:
        """Set flash mode for later captures: off | auto | on."""
        mode = mode.lower().strip()
        if mode not in ("off", "auto", "on"):
            return "Invalid mode. Use: off | auto | on"
        result = await _control("camera_set_flash", device_id, "set_flash", {"mode": mode})
        if result.get("success"):
            return f"Flash mode set to {mode}{_timing_text(result)}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_focus(
        device_id: str,
        mode: str = "continuous",
        distance: Optional[float] = None,
        x: Optional[float] = None,
        y: Optional[float] = None,
    ) -> str:
        """Set focus mode.

        continuous: camera keeps focusing on its own (default).
        auto: run one autofocus scan now — at the image center, or at x/y.
        x, y: point to focus and meter on (0..1, upright coords as in crop_*),
        e.g. a chip, LED or display. The focus is held there until the next
        camera_set_focus call. Implies mode=auto. Needs focus_point in the
        camera's controls.
        manual: fixed focus; distance 0.0 = infinity (far) ... 1.0 = closest
        focus distance. Only works if camera_info shows manual_focus=true for
        the active camera; otherwise UNSUPPORTED_CONTROL is returned.
        """
        mode = mode.lower().strip()
        if mode not in ("continuous", "auto", "manual"):
            return "Invalid mode. Use: continuous | auto | manual"
        params: Dict[str, Any] = {"mode": mode}
        if x is not None or y is not None:
            if x is None or y is None:
                return "Failed: [INVALID_ARGUMENT] x and y must be set together"
            if not (0.0 <= x <= 1.0 and 0.0 <= y <= 1.0):
                return "Failed: [INVALID_ARGUMENT] x and y must be in [0,1]"
            if mode == "manual":
                return "Failed: [INVALID_ARGUMENT] x/y focus on a point; use mode=auto (or omit mode)"
            missing = await _missing_controls(device_id, ["focus_point"])
            if missing:
                return f"Failed: {missing}"
            params.update({"mode": "auto", "x": float(x), "y": float(y)})
        if mode == "manual":
            if distance is None:
                return "Manual focus needs distance (0.0 = infinity ... 1.0 = closest)"
            params["distance"] = max(0.0, min(1.0, distance))
        result = await _control("camera_set_focus", device_id, "set_focus", params)
        if result.get("success"):
            data = dict(result.get("data") or {})
            data.pop("timing_ms", None)
            return f"Focus updated: {data}{_timing_text(result)}"
        return f"Failed: {_err_text(result)}"

    @mcp.tool()
    async def camera_set_exposure(
        device_id: str,
        exposure_compensation: Optional[int] = None,
        mode: Optional[str] = None,
        iso: Optional[int] = None,
        exposure_time_ms: Optional[float] = None,
        ae_lock: Optional[bool] = None,
        awb_lock: Optional[bool] = None,
        antibanding: Optional[str] = None,
    ) -> str:
        """Exposure settings for the active camera. Settings stay until changed.

        With only exposure_compensation (or no arguments): EV steps within
        exposure_compensation_range; omitting it returns to 0.
        Manual exposure (needs manual_exposure in the camera's controls):
          iso and/or exposure_time_ms (ranges in camera_info iso_range /
          exposure_time_range_ns). Giving only one keeps the other at the
          last value the camera used. mode="auto" returns to auto exposure.
          Typical LED / screen reading: iso=100, exposure_time_ms=2..10.
        ae_lock / awb_lock: freeze auto exposure / white balance (needs
          ae_lock / awb_lock in controls) so readings stay comparable.
        antibanding: off | 50hz | 60hz | auto — match the mains frequency to
          stop LED lighting and screens from banding or flickering.
        Other settings are left as they are.
        """
        params: Dict[str, Any] = {}
        needed: List[str] = []
        if exposure_compensation is not None:
            params["exposure_compensation"] = exposure_compensation
        if mode is not None:
            mode = mode.lower().strip()
            if mode not in ("auto", "manual"):
                return "Failed: [INVALID_ARGUMENT] mode must be auto | manual"
            params["mode"] = mode
        if iso is not None or exposure_time_ms is not None:
            if mode == "auto":
                return "Failed: [INVALID_ARGUMENT] iso / exposure_time_ms need manual mode"
            if iso is not None:
                if iso <= 0:
                    return "Failed: [INVALID_ARGUMENT] iso must be positive"
                params["iso"] = int(iso)
            if exposure_time_ms is not None:
                if exposure_time_ms <= 0:
                    return "Failed: [INVALID_ARGUMENT] exposure_time_ms must be positive"
                params["exposure_time_ns"] = int(round(exposure_time_ms * 1_000_000))
        if mode == "manual" or "iso" in params or "exposure_time_ns" in params:
            needed.append("manual_exposure")
        if ae_lock is not None:
            params["ae_lock"] = bool(ae_lock)
            if ae_lock:
                needed.append("ae_lock")
        if awb_lock is not None:
            params["awb_lock"] = bool(awb_lock)
            if awb_lock:
                needed.append("awb_lock")
        if antibanding is not None:
            antibanding = antibanding.lower().strip()
            if antibanding not in ("off", "50hz", "60hz", "auto"):
                return "Failed: [INVALID_ARGUMENT] antibanding must be off | 50hz | 60hz | auto"
            params["antibanding"] = antibanding
            needed.append("antibanding")
        missing = await _missing_controls(device_id, needed)
        if missing:
            return f"Failed: {missing}"
        result = await _control("camera_set_exposure", device_id, "set_exposure", params)
        if not result.get("success"):
            return f"Failed: {_err_text(result)}"
        data = result.get("data") or {}
        if "mode" not in data:
            return (
                f"Exposure compensation set to {data.get('exposure_compensation')}"
                f"{_timing_text(result)}"
            )
        if data.get("mode") == "manual":
            ns = data.get("exposure_time_ns") or 0
            text = (
                f"Exposure: manual ISO {data.get('iso')}, {data.get('shutter')} "
                f"({ns / 1_000_000:.3g} ms)"
            )
        else:
            text = f"Exposure: auto, EV {data.get('exposure_compensation')}"
        text += (
            f", AE lock {'on' if data.get('ae_lock') else 'off'}"
            f", AWB lock {'on' if data.get('awb_lock') else 'off'}"
            f", antibanding {data.get('antibanding')}"
        )
        return text + _timing_text(result)

    @mcp.tool()
    async def camera_select_lens(device_id: str, camera_id: str) -> str:
        """Switch the active camera/lens. camera_id must be one listed in
        camera_info (cameras[].id). Capabilities are refreshed after the switch."""
        result = await _control(
            "camera_select_lens", device_id, "select_camera", {"camera_id": camera_id}, timeout=15.0
        )
        if result.get("success"):
            data = result.get("data") or {}
            return f"Selected camera_id={data.get('camera_id', camera_id)}{_timing_text(result)}"
        return f"Failed: {_err_text(result)}"

    return mcp
