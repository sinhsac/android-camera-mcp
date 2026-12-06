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
import inspect
import json
import logging
import math
import os
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple, Union

from mcp.server.fastmcp import FastMCP
from mcp.types import ImageContent, TextContent

from android_camera_mcp.imaging import (
    cell_to_crop, grid_caption, match_score, overlay_grid, parse_grid, reference_thumb,
)

from .gateway_client import GatewayUnavailable
from .bench_tools import register_bench_tools
from .ml_tools import register_ml_tools
from .zoom_tools import register_zoom_tools
from .target_tools import register_target_tools
from .clip_tools import register_clip_tools
from .prompts import register_prompts
from .saving import SUFFIXES, CaptureArchive, resolve_save_path, save_jpeg
from .views import ViewStore, normalize_name

logger = logging.getLogger("mcp_camera")

# Most LLM vision inputs are downscaled to ~1.5K px anyway. Sending full
# 12+ MP images only costs upload time and can exceed client image limits.
DEFAULT_MAX_DIMENSION = 1600
PREVIEW_MAX_DIMENSION = 640

# Workflow steps for the server instructions. Each step names the tools it
# needs; a step is left out when one of them is not loaded (--toolsets).
# A step's text may be a tuple of parts; a (needs, text) part is only kept
# when its tools are loaded.
_StepText = Union[str, Tuple[Union[str, Tuple[Tuple[str, ...], str]], ...]]
_STEPS: List[Tuple[Tuple[str, ...], _StepText]] = [
    ((), "Call camera_list first to get the device_id."),
    ((), "Call ONE camera tool at a time and wait for its result. Look at the returned\n"
         "   image before deciding the next action; do not fire captures in parallel or\n"
         "   in a loop."),
    ((), "Calls for the same phone are queued in order and a capture that comes too\n"
         "   early waits for the ~1.5 s cooldown, so you never need to retry for pacing.\n"
         "   RATE_LIMITED only means several calls are already queued: wait for them."),
    (("camera_preview", "camera_capture"),
     "camera_preview gives a fast low-resolution frame for framing checks.\n"
     "   camera_capture gives a full-quality still. To inspect a region without\n"
     "   transferring a huge image: preview -> choose crop_x/y/w/h (0..1) ->\n"
     "   camera_capture with those crop_* and max_dimension=1600. The phone crops\n"
     "   before upload. zoom_ratio zooms the optics/digital FOV first; crop zooms\n"
     "   further into the resulting frame."),
    (("camera_capture",),
     "Capture/preview with grid=\"auto\", read the cell labels and reported\n"
     "   grid=COLSxROWS, then camera_capture(crop_cell=\"C4\", grid=\"<same COLSxROWS>\",\n"
     "   max_dimension=1600). The phone crops before uploading the close-up."),
    (("camera_analyze",),
     "Prefer camera_analyze first when you need text, meter readings, labels or\n"
     "   barcodes: OCR and barcodes run on the phone and return JSON (boxes + text)\n"
     "   with no large image. Use the returned crop boxes with camera_capture.\n"
     "   stats.exposure / stats.focus tell you whether to enable torch or refocus."),
    (("camera_set_exposure", "camera_set_focus"), (
     "LEDs, LCD/OLED screens and instruments: auto exposure blows out bright\n"
     "   LEDs and screens flicker. If the camera lists manual_exposure, use\n"
     "   camera_set_exposure(iso=100, exposure_time_ms=2..10) for LEDs and\n"
     "   antibanding=\"50hz\"/\"60hz\" (mains frequency) against flicker",
     (("camera_status",), "; camera_status\n"
      "   shows what auto exposure chose under settings.measured"),
     ". To read one\n"
     "   component, focus on it: camera_set_focus(x=..., y=...) (focus_point) or\n"
     "   focus_x/focus_y on camera_capture. Return with mode=\"auto\" /\n"
     "   camera_set_focus(\"continuous\").")),
    (("camera_stream_start", "camera_stream_frame", "camera_stream_stop"),
     "To watch a scene over time: camera_stream_start, then camera_stream_frame\n"
     "   (pass after_sequence from the previous frame to get a newer one), then\n"
     "   camera_stream_stop. A stream also stops by itself after duration_s, or when\n"
     "   no frame was requested for idle_timeout_s."),
    ((), "On DEVICE_OFFLINE, REQUEST_TIMEOUT or GATEWAY_UNAVAILABLE: wait a few\n"
         "   seconds and call camera_list before retrying once. Do not loop."),
    ((), "Controls not listed for the active camera return UNSUPPORTED_CONTROL."),
    (("camera_probe",),
     "LEDs: do not judge blinking from single photos. camera_probe measures blink Hz,\n"
     "   duty, colour and on/off of small regions at ~30 fps on the phone (numbers only)."),
    (("camera_burst",), "Motion: camera_burst returns one timed contact sheet of live frames."),
    (("camera_wait",),
     "camera_wait blocks until a region changes or the scene is still (with the\n"
     "   gestures model also: hands_clear, a gesture, or pointing)."),
    (("camera_capture", "camera_zoom"),
     "For several close-ups of one instant, take camera_capture(keep=true) once,\n"
     "   then camera_zoom(capture_id=..., crop_cell=...) repeatedly; use tiles to\n"
     "   read a whole board from that same capture."),
    (("camera_view_save",),
     "Save a repeatable camera setup with camera_view_save(name=\"mcu_pins\") after\n"
     "   setting lens, zoom, focus and exposure. Later use camera_capture(view=\"mcu_pins\");\n"
     "   check its match score and re-aim or refresh the reference if the rig moved."),
    (("camera_ml",),
     "Optional on-device AI models (camera_ml; off by default, enable per model) add\n"
     "   camera_analyze(detect=[\"hands\",\"faces\",\"objects\"]) and privacy_blur=true\n"
     "   (pixelate faces before an image leaves the phone)."),
    (("camera_cutout",),
     "camera_cutout isolates ONE object (point, box, grid cell, COCO label or the\n"
     "   person pointing) and removes the background: transparent PNG at full\n"
     "   resolution (needs the phone's segmenter model)."),
    (("camera_target_set",),
     "To focus on ONE object in a cluttered scene: camera_target_set(box=... or\n"
     "   a point/label/pointing) once; the phone keeps tracking it. Then use\n"
     "   target=true on camera_capture (isolate=true removes the background),\n"
     "   camera_preview, camera_analyze, camera_burst (follows it while it moves)\n"
     "   and camera_wait; camera_target_status reports where it is and how it moves."),
    (("camera_clip",),
     "Motion over seconds: camera_clip(seconds=3) records an MP4 (save_to for the\n"
     "   human) and returns a keyframe sheet; camera_clip_frames(clip_id, at_ms=[..])\n"
     "   shows exact moments."),
]

# Which MCP tools belong to which toolset. "core" is the original tool set.
TOOLSETS: Dict[str, Tuple[str, ...]] = {
    "core": (
        "camera_list", "camera_info", "camera_status", "camera_capture", "camera_preview",
        "camera_analyze", "camera_stream_start", "camera_stream_frame", "camera_stream_stop",
        "camera_set_zoom", "camera_set_torch", "camera_set_flash", "camera_set_focus",
        "camera_set_exposure", "camera_select_lens",
    ),
    "bench": ("camera_probe", "camera_burst", "camera_wait", "camera_zoom"),
    "views": ("camera_view_save", "camera_view_list", "camera_view_delete", "camera_view_apply"),
    "ai": ("camera_ml", "camera_cutout"),
    "target": ("camera_target_set", "camera_target_status", "camera_target_clear"),
    "clips": ("camera_clip", "camera_clip_frames"),
}
ALL_TOOLS: Tuple[str, ...] = tuple(t for tools in TOOLSETS.values() for t in tools)

# Named starting selections. Unlike toolsets they may overlap; as the first
# item of a spec a preset replaces the default starting set (core).
PRESETS: Dict[str, Tuple[str, ...]] = {
    # Everyday bench work with background removal and LED checks (~5.4k tokens).
    "base": (
        "camera_list", "camera_info", "camera_capture", "camera_preview", "camera_analyze",
        "camera_set_focus", "camera_set_exposure", "camera_probe", "camera_cutout",
    ),
}

# Where `android-camera-mcp mcp` looks for a tool selection when neither
# --toolsets nor ANDROID_CAMERA_MCP_TOOLSETS is given.
DEFAULT_TOOLS_CONF = "~/.android-camera-mcp/tools.conf"


def parse_toolsets(spec: Optional[str]) -> Set[str]:
    """'core,bench' -> {'core','bench'}; None / '' / 'all' -> every toolset.
    core is always included. Group names only; see select_tools."""
    if spec is None or not spec.strip() or spec.strip().lower() == "all":
        return set(TOOLSETS)
    wanted = {part.strip().lower() for part in spec.split(",") if part.strip()}
    unknown = wanted - set(TOOLSETS)
    if unknown:
        raise ValueError(f"unknown toolsets {sorted(unknown)}; choose from {sorted(TOOLSETS)} or 'all'")
    return wanted | {"core"}


def select_tools(spec: Optional[str]) -> Set[str]:
    """The tool names a --toolsets value selects.

    Comma-separated items: toolset names (core, bench, views, ai, target,
    clips, all), presets (base) and single tool names (camera_probe). A
    leading '-' drops a toolset or tool. Selection starts from core, or from
    the preset named first; drops apply after all additions. None or ''
    selects every tool. camera_list cannot be dropped.
    Example: "core,ai,camera_probe,-camera_stream_start" or "base,camera_wait".
    """
    if spec is None or not spec.strip():
        return set(ALL_TOOLS)
    items = [raw.strip().lower() for raw in spec.split(",") if raw.strip()]
    selected: Set[str] = set(TOOLSETS["core"])
    if items and items[0] in PRESETS:
        selected = set(PRESETS[items[0]])
        items = items[1:]
    dropped: Set[str] = set()
    for item in items:
        drop = item.startswith("-")
        name = item[1:].strip() if drop else item
        if name == "all":
            names = set(ALL_TOOLS)
        elif name in TOOLSETS:
            names = set(TOOLSETS[name])
        elif name in PRESETS and not drop:
            names = set(PRESETS[name])
        elif name in ALL_TOOLS:
            names = {name}
        else:
            raise ValueError(
                f"unknown toolset or tool {name!r}; toolsets: {', '.join(TOOLSETS)}, all; "
                f"presets: {', '.join(PRESETS)}; or a tool name such as camera_probe"
            )
        (dropped if drop else selected).update(names)
    if "camera_list" in dropped:
        raise ValueError("camera_list cannot be dropped: agents need it to find the device")
    return selected - dropped


def read_tools_conf(path: "os.PathLike[str] | str") -> Optional[str]:
    """The selection spec in a tools.conf file, or None when the file is
    missing or holds no selection. '#' starts a comment; lines are joined
    with commas, so one item per line works as well as one long line."""
    p = Path(path).expanduser()
    try:
        text = p.read_text(encoding="utf-8")
    except FileNotFoundError:
        return None
    items = []
    for line in text.splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            items.append(line.strip(","))
    spec = ",".join(i for i in items if i)
    return spec or None


def resolve_tool_selection(
    arg: Optional[str], env: Optional[str], conf_path: "os.PathLike[str] | str",
) -> Tuple[Set[str], str]:
    """Tools for `mcp`: --toolsets, else the environment variable, else
    tools.conf, else every tool. Returns (tools, where the choice came from).
    A bad spec raises ValueError naming its source."""
    if arg is not None:
        spec, source = arg, "--toolsets"
    elif env:
        spec, source = env, "ANDROID_CAMERA_MCP_TOOLSETS"
    else:
        spec = read_tools_conf(conf_path)
        source = str(Path(conf_path).expanduser())
        if spec is None:
            return set(ALL_TOOLS), "default (all tools)"
    try:
        return select_tools(spec), source
    except ValueError as exc:
        raise ValueError(f"{source}: {exc}") from None


def _expand(items: Iterable[str]) -> Set[str]:
    """Toolset names and/or tool names -> tool names. Toolset names imply core."""
    items = set(items)
    tools = {t for t in items if t in ALL_TOOLS}
    groups = items & set(TOOLSETS)
    for g in groups:
        tools.update(TOOLSETS[g])
    if groups:
        tools.update(TOOLSETS["core"])
    return tools


def compact_schema(schema: Any) -> Any:
    """A smaller JSON schema for the tool list, with the same meaning for agents.

    Pydantic writes every optional parameter as
    {"anyOf": [{"type": T}, {"type": "null"}], "default": null, "title": "..."}.
    Here that becomes {"type": T}: a parameter missing from "required" is
    already optional, and the title only repeats the name. This roughly
    halves the tokens of the larger tools. Arguments are still validated
    by the server's own model, which accepts null as before.
    """
    if isinstance(schema, list):
        return [compact_schema(v) for v in schema]
    if not isinstance(schema, dict):
        return schema
    out: Dict[str, Any] = {}
    for k, v in schema.items():
        if k == "title":
            continue
        if k in ("properties", "$defs", "definitions") and isinstance(v, dict):
            out[k] = {name: compact_schema(sub) for name, sub in v.items()}  # keys are names here
        else:
            out[k] = compact_schema(v)
    variants = out.get("anyOf")
    if isinstance(variants, list):
        rest = [v for v in variants if v != {"type": "null"}]
        if len(rest) == 1 and len(rest) < len(variants) and isinstance(rest[0], dict):
            del out["anyOf"]
            out = {**rest[0], **out}
    if "default" in out and out["default"] is None:
        del out["default"]
    return out


def build_instructions(toolsets: Optional[Iterable[str]] = None) -> str:
    """Server instructions mentioning only the loaded tools (toolset or tool names)."""
    tools = set(ALL_TOOLS) if toolsets is None else _expand(toolsets)
    def render(text: _StepText) -> str:
        if isinstance(text, str):
            return text
        return "".join(
            p if isinstance(p, str) else (p[1] if all(t in tools for t in p[0]) else "") for p in text
        )

    steps = [render(text) for needs, text in _STEPS if all(t in tools for t in needs)]
    lines = ["Control Android phones acting as remote cameras on the local network.", "", "Workflow:"]
    lines += [f"{i}. {step}" for i, step in enumerate(steps, start=1)]
    return "\n".join(lines) + "\n"


INSTRUCTIONS = build_instructions()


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
    mime = data.get("mime_type") if data.get("mime_type") in ("image/png", "image/jpeg") else "image/jpeg"
    contents: List[Any] = [
        TextContent(
            type="text",
            text=(
                f"{label} {data.get('width')}x{data.get('height')} {'PNG' if mime == 'image/png' else 'JPEG'}, "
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
                mimeType=mime,
            )
        )
    else:
        contents.append(TextContent(type="text", text="(No image payload received)"))
    note = _clarity_note(data.get("clarity"))
    if note:
        contents[0] = TextContent(type="text", text=contents[0].text + note)
    return contents


def _clarity_note(clarity: Any) -> str:
    """One line on what focus_on_crop / ensure_sharp / stack did on the phone."""
    if not isinstance(clarity, dict):
        return ""
    parts = []
    focus = clarity.get("focus_on_crop")
    if isinstance(focus, dict):
        if focus.get("skipped"):
            parts.append(f"focus_on_crop skipped ({focus['skipped']})")
        else:
            parts.append("focused on the crop" + ("" if focus.get("focused", True) else " (AF did not confirm focus)"))
    sharp = clarity.get("ensure_sharp")
    if isinstance(sharp, dict) and "attempts" in sharp:
        text = f"kept shot {sharp.get('kept')} of {sharp['attempts']} (sharpness {sharp.get('scores')})"
        if sharp.get("flat"):
            text += ", region has too little texture to judge focus"
        elif not sharp.get("steady", True):
            text += " — sharpness varied between shots (vibration or motion): steady the phone, or use stack"
        parts.append(text)
    stack = clarity.get("stack")
    if isinstance(stack, dict):
        frames = stack.get("frames") or []
        dropped = [f.get("why") for f in frames if isinstance(f, dict) and not f.get("used")]
        text = f"stacked {stack.get('used')}/{stack.get('requested')} stills"
        if dropped:
            text += f" (dropped: {', '.join(str(d) for d in dropped)})"
        if stack.get("reduced_for_memory"):
            text += ", resolution reduced to fit memory — crop tighter for full detail"
        parts.append(text)
    return ("; " + "; ".join(parts)) if parts else ""


def _grid_spec(grid: Optional[str]) -> Optional[str]:
    """Normalize a requested overlay grid and reject invalid dimensions."""
    if grid is None or grid is False:
        return None
    if grid is True:
        return "auto"
    if not isinstance(grid, str):
        raise ValueError("grid must be 'auto', 'true', 'false', or COLSxROWS")
    value = grid.strip().lower()
    if value in ("", "false"):
        return None
    if value == "true":
        value = "auto"
    parse_grid(value)
    return value


def _cell_crop(
    crop_cell: str,
    grid: Optional[str],
    crop_x: Optional[float], crop_y: Optional[float],
    crop_w: Optional[float], crop_h: Optional[float],
) -> tuple[tuple[float, float, float, float], str]:
    """Resolve a cell against a full frame or an explicit base crop."""
    base = (
        (crop_x, crop_y, crop_w, crop_h)
        if all(value is not None for value in (crop_x, crop_y, crop_w, crop_h))
        else None
    )
    crop = cell_to_crop(crop_cell, *parse_grid(grid or "8x6"), base=base)
    x, y, w, h = crop
    return crop, f"crop_cell {crop_cell} -> crop {x:.3f},{y:.3f} {w:.3f}x{h:.3f}"


def _resolve_crop(
    view: Optional[Dict[str, Any]], crop_cell: Optional[str], grid: Optional[str],
    crop_x: Optional[float], crop_y: Optional[float],
    crop_w: Optional[float], crop_h: Optional[float],
) -> tuple[tuple[Optional[float], Optional[float], Optional[float], Optional[float]], str, bool]:
    """Apply the view crop, then any caller crop or cell inside that base."""
    explicit = any(value is not None for value in (crop_x, crop_y, crop_w, crop_h))
    if view is not None and explicit and not all(
        value is not None for value in (crop_x, crop_y, crop_w, crop_h)
    ):
        raise ValueError("crop_x, crop_y, crop_w and crop_h must be set together with a view")
    if view is not None and not explicit and view.get("crop"):
        crop = view["crop"]
        crop_x, crop_y, crop_w, crop_h = (crop[key] for key in ("x", "y", "w", "h"))
    crop_note = ""
    if crop_cell is not None:
        (crop_x, crop_y, crop_w, crop_h), crop_note = _cell_crop(
            crop_cell, grid, crop_x, crop_y, crop_w, crop_h
        )
    return (crop_x, crop_y, crop_w, crop_h), crop_note, view is not None and not explicit and crop_cell is None


def _validated_crop(
    crop_x: Optional[float], crop_y: Optional[float],
    crop_w: Optional[float], crop_h: Optional[float],
) -> Optional[Dict[str, float]]:
    """Validate an optional normalized rectangle for a saved view."""
    values = (crop_x, crop_y, crop_w, crop_h)
    if all(value is None for value in values):
        return None
    if not all(isinstance(value, (int, float)) and math.isfinite(value) for value in values):
        raise ValueError("crop_x, crop_y, crop_w and crop_h must all be finite numbers")
    x, y, w, h = values
    if not (0 <= x < 1 and 0 <= y < 1 and 0 < w <= 1 and 0 < h <= 1 and x + w <= 1 and y + h <= 1):
        raise ValueError("crop must be a positive rectangle within normalized image coordinates (0..1)")
    return {"x": x, "y": y, "w": w, "h": h}


def _saved_settings(data: Dict[str, Any]) -> Dict[str, Any]:
    """Keep only status values that can be replayed on the phone."""
    settings = data.get("settings")
    if not isinstance(settings, dict):
        raise ValueError("phone status has no settings; update the phone app before saving views")
    camera_id = settings.get("camera_id", data.get("camera_id"))
    if camera_id is None:
        raise ValueError("phone status has no camera_id; cannot save a reproducible view")
    reported_focus = settings.get("focus") or {}
    focus = {"mode": reported_focus.get("mode")}
    if focus["mode"] == "manual" and "distance" in reported_focus:
        focus["distance"] = reported_focus["distance"]
    elif focus["mode"] == "auto" and "point" in reported_focus:
        focus["point"] = reported_focus["point"]
    reported_exposure = settings.get("exposure") or {}
    exposure = {"mode": reported_exposure.get("mode")}
    mode_keys = ("iso", "exposure_time_ns") if exposure["mode"] == "manual" else ("exposure_compensation",)
    for key in (*mode_keys, "ae_lock", "awb_lock", "antibanding"):
        if key in reported_exposure:
            exposure[key] = reported_exposure[key]
    return {
        "camera_id": camera_id,
        "zoom_ratio": settings.get("zoom_ratio"),
        "torch": settings.get("torch"),
        "focus": focus,
        "exposure": exposure,
    }


def _view_match_note(view: Dict[str, Any], jpeg: bytes) -> str:
    """Describe how closely a returned JPEG matches a view reference."""
    score = match_score(view["reference"], jpeg)
    name = view["name"]
    if score < 0.6:
        return (
            f"; WARNING view {name} match {score:.2f}: the scene differs from when the view was saved "
            "— the rig may have moved or the scene changed; re-aim and call "
            f"camera_view_save(name=\"{name}\", refresh=true) if the rig moved"
        )
    return f"; view {name} match {score:.2f}"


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


def create_mcp_server(
    backend: Any, archive: CaptureArchive | None = None, save_root: Path | None = None,
    views_dir: Path | None = None,
    toolsets: Optional[Iterable[str]] = None,
) -> FastMCP:
    # toolsets: toolset names and/or tool names (see select_tools); None = all.
    enabled = set(ALL_TOOLS) if toolsets is None else _expand(toolsets)
    mcp = FastMCP("android-camera", instructions=build_instructions(enabled))
    view_store = ViewStore(
        views_dir if views_dir is not None else Path(
            os.environ.get("ANDROID_CAMERA_MCP_VIEWS_DIR") or "~/.android-camera-mcp/views"
        )
    )

    def _persist_image(
        result: Dict[str, Any], tool: str, device_id: str, params: Dict[str, Any],
        returned_image: bool = True,
    ) -> str:
        image = result.get("image")
        note = ""
        save_to = params.get("save_to")
        if save_to is not None:
            if not image:
                reason = (
                    "no image (use include_image=true)"
                    if tool == "camera_analyze" and not params.get("include_image")
                    else "no image received"
                )
                note = f", save failed: {reason}"
            else:
                try:
                    root = (save_root if save_root is not None else Path.cwd()).expanduser().resolve()
                    mime = (result.get("data") or {}).get("mime_type") or "image/jpeg"
                    path = resolve_save_path(save_to, root, mime)
                    save_jpeg(image, path, overwrite=params.get("overwrite", False))
                    try:
                        shown = path.relative_to(root)
                    except ValueError:
                        shown = path
                    note = f", saved to {shown}"
                except Exception as exc:
                    note = f", save failed: {exc}"
        if archive is not None and returned_image and image:
            data = result.get("data") or {}
            archive.add(
                image, tool, device_id,
                {
                    "width": data.get("width"),
                    "height": data.get("height"),
                    "request_id": result.get("request_id"),
                    "params": params,
                },
                suffix=SUFFIXES.get(data.get("mime_type") or "image/jpeg", (".jpg",))[0],
            )
        return note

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

    def _lookup_view(device_id: str, name: str) -> tuple[Optional[Dict[str, Any]], Optional[str]]:
        """Find a view before any backend call, with a useful unknown-name error."""
        try:
            view = view_store.get(device_id, name)
        except ValueError as exc:
            return None, f"[INVALID_ARGUMENT] {exc}"
        if view is None:
            known = ", ".join(item["name"] for item in view_store.list(device_id)) or "none"
            return None, f"[INVALID_ARGUMENT] unknown view '{name}' (known: {known})"
        return view, None

    async def _apply_view(device_id: str, view: Dict[str, Any]) -> Optional[str]:
        """Replay only changed settings, stopping at the first failed command."""
        t0 = time.monotonic()
        try:
            result = await backend.status(device_id)
        except Exception as exc:
            _trace("camera_view_apply", device_id, t0, error=exc)
            return f"status failed: {_gateway_error(exc)}"
        _trace("camera_view_apply", device_id, t0, result)
        if not result.get("success"):
            return f"status failed: {_err_text(result)}"
        try:
            current = _saved_settings(result.get("data") or {})
        except ValueError as exc:
            return f"status failed: [INVALID_ARGUMENT] {exc}"

        camera_changed = current["camera_id"] != view["camera_id"]
        commands: list[tuple[str, str, Dict[str, Any], bool]] = [
            ("camera", "select_camera", {"camera_id": view["camera_id"]}, camera_changed),
            ("zoom", "set_zoom", {"zoom_ratio": view["zoom_ratio"]},
             view.get("zoom_ratio") is not None and (camera_changed or current["zoom_ratio"] != view["zoom_ratio"])),
        ]
        focus = view.get("focus") or {}
        focus_mode = focus.get("mode")
        focus_params: Dict[str, Any] = {"mode": focus_mode}
        if focus_mode == "manual" and "distance" in focus:
            focus_params["distance"] = focus["distance"]
        if focus_mode == "auto" and isinstance(focus.get("point"), dict):
            focus_params.update({key: focus["point"][key] for key in ("x", "y") if key in focus["point"]})
        focus_changed = bool(focus_mode) and (
            camera_changed or current["focus"] != focus or
            (focus_mode == "auto" and "point" in focus)
        )
        commands.append(("focus", "set_focus", focus_params, focus_changed))

        exposure = view.get("exposure") or {}
        exposure_mode = exposure.get("mode")
        if exposure_mode == "manual":
            keys = ("iso", "exposure_time_ns", "ae_lock", "awb_lock")
        else:
            keys = ("mode", "exposure_compensation", "ae_lock", "awb_lock")
        exposure_params = {key: exposure[key] for key in keys if key in exposure}
        compare_keys = ("mode",) + keys
        if exposure.get("antibanding") not in (None, "default"):
            exposure_params["antibanding"] = exposure["antibanding"]
            compare_keys += ("antibanding",)
        exposure_changed = bool(exposure_mode) and (
            camera_changed or any(current["exposure"].get(key) != exposure.get(key) for key in compare_keys)
        )
        commands.append(("exposure", "set_exposure", exposure_params, exposure_changed))
        commands.append((
            "torch", "set_torch", {"enabled": view.get("torch")},
            view.get("torch") is not None and (camera_changed or current["torch"] != view["torch"]),
        ))
        for setting, action, params, changed in commands:
            if not changed:
                continue
            reply = await _control("camera_view_apply", device_id, action, params, timeout=15.0 if action == "select_camera" else 10.0)
            if not reply.get("success"):
                return f"{setting} failed: {_err_text(reply)}"
        return None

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

    async def _missing_feature(device_id: str, feature: str) -> Optional[str]:
        """Error text when the phone app does not list ``feature`` in its
        capabilities (older app), else None. Unknown devices pass."""
        try:
            info = await backend.get_device(device_id)
        except Exception:
            return None
        if not info:
            return None
        features = (info.get("capabilities") or {}).get("features") or []
        if feature in features:
            return None
        return (
            f"[UNSUPPORTED_CONTROL] The phone app does not support '{feature}' "
            "(update the Android app to a version with bench / on-device AI features)."
        )

    async def _target_image_call(
        tool: str, device_id: str, label: str, action: str, phone_params: Dict[str, Any],
        params: Dict[str, Any], grid: Optional[str],
    ) -> list:
        """Run an image command on the tracked target (the phone crops to it)."""
        missing = await _missing_feature(device_id, "target")
        if missing:
            return [TextContent(type="text", text=f"{label} failed: {missing}")]
        try:
            grid_spec = _grid_spec(grid)
        except ValueError as e:
            return [TextContent(type="text", text=f"{label} failed: [INVALID_ARGUMENT] {e}")]
        coro = backend.send_command(device_id, action, params={"target": True, **phone_params}, timeout=60.0)
        return await _image_call(tool, device_id, label, coro, params, grid=grid_spec)

    async def _image_call(
        tool: str, device_id: str, label: str, coro: Any, params: Dict[str, Any],
        grid: Optional[str] = None, crop_note: str = "",
        view: Optional[Dict[str, Any]] = None, check_match: bool = False,
    ) -> list:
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
        note = _persist_image(result, tool, device_id, params)
        displayed = result
        grid_note = ""
        if grid is not None:
            data = result.get("data") or {}
            width, height = data.get("width"), data.get("height")
            aspect = width / height if isinstance(width, (int, float)) and isinstance(
                height, (int, float)
            ) and width > 0 and height > 0 else None
            cols, rows = parse_grid(grid, aspect)
            if result.get("image"):
                try:
                    displayed = {**result, "image": overlay_grid(result["image"], cols, rows)}
                except (OSError, ValueError) as e:
                    logger.warning("tool %s device=%s grid overlay failed: %s", tool, device_id, e)
                    return [TextContent(type="text", text=f"{label} failed: [IMAGE_ERROR] {e}")]
            dimensions = f"{cols}x{rows}"
            grid_note = (
                f"; {grid_caption(cols, rows)} — pass crop_cell=\"C4\" or \"C4:E6\" "
                f"with grid=\"{dimensions}\" to zoom in"
            )
        contents = _image_contents(displayed, label)
        if crop_note:
            contents[0] = TextContent(type="text", text=contents[0].text + f"; {crop_note}")
        if grid_note:
            contents[0] = TextContent(type="text", text=contents[0].text + grid_note)
        if note:
            contents[0] = TextContent(type="text", text=contents[0].text + note)
        if view is not None and check_match and result.get("image"):
            try:
                contents[0] = TextContent(
                    type="text", text=contents[0].text + _view_match_note(view, result["image"])
                )
            except (OSError, ValueError, KeyError) as exc:
                logger.warning("tool %s device=%s view match failed: %s", tool, device_id, exc)
        return contents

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

    # ---- Saved views ----

    @mcp.tool()
    async def camera_view_save(
        device_id: str, name: str, note: Optional[str] = None,
        crop_x: Optional[float] = None, crop_y: Optional[float] = None,
        crop_w: Optional[float] = None, crop_h: Optional[float] = None,
        crop_cell: Optional[str] = None, grid: Optional[str] = None,
        refresh: bool = False,
    ) -> str:
        """Save the live lens, zoom, focus, exposure, torch and crop as a view.

        The reference is a small grayscale preview of the saved crop. With
        refresh=true, keep the saved settings and crop and replace only its
        reference after deliberately moving and re-aiming the rig.
        """
        try:
            name = normalize_name(name)
            if refresh:
                saved, error = _lookup_view(device_id, name)
                if error:
                    return error
                apply_error = await _apply_view(device_id, saved)
                if apply_error:
                    return f"View refresh failed: {apply_error}"
                view = dict(saved)
                crop = view.get("crop")
            else:
                base = _validated_crop(crop_x, crop_y, crop_w, crop_h)
                if crop_cell is not None:
                    grid_spec = _grid_spec(grid)
                    base_coords = (
                        tuple(base[key] for key in ("x", "y", "w", "h"))
                        if base else (None, None, None, None)
                    )
                    coords, _ = _cell_crop(
                        crop_cell, grid_spec, *base_coords,
                    )
                    crop = _validated_crop(*coords)
                else:
                    crop = base
                t0 = time.monotonic()
                try:
                    status = await backend.status(device_id)
                except Exception as exc:
                    _trace("camera_view_save", device_id, t0, error=exc)
                    return f"View save failed: {_gateway_error(exc)}"
                _trace("camera_view_save", device_id, t0, status)
                if not status.get("success"):
                    return f"View save failed: {_err_text(status)}"
                settings = _saved_settings(status.get("data") or {})
                view = {
                    "name": name,
                    "note": note or "",
                    "saved_at": datetime.now(timezone.utc).isoformat(),
                    **settings,
                    "crop": crop,
                }
        except ValueError as exc:
            return f"View save failed: [INVALID_ARGUMENT] {exc}"

        crop_args = {f"crop_{key}": crop[key] if crop else None for key in ("x", "y", "w", "h")}
        t0 = time.monotonic()
        try:
            preview = await backend.preview(device_id, max_dimension=320, **crop_args)
        except Exception as exc:
            _trace("camera_view_save", device_id, t0, error=exc)
            return f"View save failed: {_gateway_error(exc)}"
        _trace("camera_view_save", device_id, t0, preview)
        if not preview.get("success"):
            return f"View save failed: reference preview: {_err_text(preview)}"
        jpeg = preview.get("image")
        if not jpeg:
            return "View save failed: reference preview returned no JPEG"
        try:
            view["reference"] = reference_thumb(jpeg)
            view_store.save(device_id, view)
        except (OSError, ValueError) as exc:
            return f"View save failed: [STORAGE_ERROR] {exc}"
        crop_text = "full frame" if crop is None else ",".join(f"{crop[key]:.3f}" for key in ("x", "y", "w", "h"))
        action = "Refreshed reference for" if refresh else "Saved"
        return (
            f"{action} view {name}: camera {view['camera_id']}, zoom {view['zoom_ratio']}, "
            f"focus {view['focus'].get('mode')}, exposure {view['exposure'].get('mode')}, "
            f"torch {view['torch']}, crop {crop_text}; reference {view['reference']['w']}x{view['reference']['h']}."
        )

    @mcp.tool()
    async def camera_view_list(device_id: str) -> str:
        """List saved views with their settings, crop, note and save time."""
        views = view_store.list(device_id)
        if not views:
            return f"No saved views for {device_id}."
        lines = []
        for view in views:
            focus = view.get("focus") or {}
            exposure = view.get("exposure") or {}
            focus_text = focus.get("mode", "unknown")
            if focus.get("point"):
                focus_text += f" at {focus['point']}"
            elif focus.get("distance") is not None:
                focus_text += f" distance {focus['distance']}"
            exposure_text = exposure.get("mode", "unknown")
            if exposure_text == "manual":
                exposure_text += f" ISO {exposure.get('iso')}, {exposure.get('exposure_time_ns')} ns"
            else:
                exposure_text += f" EV {exposure.get('exposure_compensation')}"
            lines.append(
                f"- {view['name']}: {view.get('note') or '(no note)'}; camera {view.get('camera_id')}; "
                f"zoom {view.get('zoom_ratio')}; focus {focus_text}; exposure {exposure_text}; "
                f"crop {view.get('crop') or 'full frame'}; saved_at {view.get('saved_at')}"
            )
        return "Saved views:\n" + "\n".join(lines)

    @mcp.tool()
    async def camera_view_delete(device_id: str, name: str) -> str:
        """Delete a saved view for one device."""
        try:
            deleted = view_store.delete(device_id, name)
            name = normalize_name(name)
        except ValueError as exc:
            return f"[INVALID_ARGUMENT] {exc}"
        return f"Deleted view {name}." if deleted else f"[INVALID_ARGUMENT] unknown view '{name}'"

    @mcp.tool()
    async def camera_view_apply(device_id: str, name: str) -> str:
        """Apply a saved view's camera settings without taking an image."""
        view, error = _lookup_view(device_id, name)
        if error:
            return error
        apply_error = await _apply_view(device_id, view)
        if apply_error:
            return f"View {view['name']} apply failed: {apply_error}"
        return f"View {view['name']} applied: camera, zoom, focus, exposure and torch ready."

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
        save_to: Optional[str] = None,
        overwrite: bool = False,
        grid: Optional[str] = None,
        crop_cell: Optional[str] = None,
        view: Optional[str] = None,
        privacy_blur: Optional[bool] = None,
        keep: bool = False,
        target: bool = False,
        isolate: bool = False,
        target_margin: Optional[float] = None,
        focus_on_crop: bool = False,
        ensure_sharp: bool = False,
        stack: int = 1,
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
        save_to: write the JPEG to a project path. overwrite=true replaces an
        existing file; otherwise saving reports a failure and returns the image.
        grid labels the returned image; crop_cell selects a labelled region
        for phone-side cropping (inside crop_* when all four are set).
        view: apply a saved setup and use its crop; crop_cell selects a cell
        inside that crop. A scene match score is reported for the full view.
        keep: cache the full-resolution JPEG at the gateway and return a small
        display copy with a capture_id. With save_to, save the full original.
        target=true: full-resolution still cropped to the tracked target
        (camera_target_set), plus target_margin (default 0.15 of its size);
        isolate=true also removes the background (transparent PNG cut-out).
        Clarity for small text and markings (phone app with "clarity"):
        focus_on_crop=true runs one AF+AE scan at the crop centre first (the
        previous focus mode returns afterwards); ensure_sharp=true also
        focuses on the crop (unless you set the focus), then shoots until two
        stills agree on sharpness (max 3) and keeps the sharpest;
        stack=2..8 averages that many stills (blurred or moved ones dropped,
        aligned): much less noise in poor light, static scene only, ~1 s per
        still; combine with focus_on_crop.
        """
        params = {key: value for key, value in locals().items() if value is not None}
        gate = await _missing_feature(device_id, "privacy_blur") if privacy_blur else None
        if gate:
            return [TextContent(type="text", text=f"Capture failed: {gate}")]
        clarity: Dict[str, Any] = {}
        if focus_on_crop:
            clarity["focus_on_crop"] = True
        if ensure_sharp:
            clarity["ensure_sharp"] = True
        if stack != 1:
            if not 2 <= int(stack) <= 8:
                return [TextContent(type="text", text="Capture failed: [INVALID_ARGUMENT] stack must be 1-8")]
            clarity["stack"] = int(stack)
        if clarity:
            gate = await _missing_feature(device_id, "clarity")
            if gate:
                return [TextContent(type="text", text=f"Capture failed: {gate}")]
        if target:
            return await _target_image_call(
                "camera_capture", device_id, "Capture (target)", "capture",
                {
                    "quality": max(1, min(100, int(jpeg_quality))),
                    **({"max_dimension": int(max_dimension)} if max_dimension and max_dimension > 0 else {}),
                    **({"isolate": True} if isolate else {}),
                    **({"target_margin": float(target_margin)} if target_margin is not None else {}),
                    **({"privacy_blur": True} if privacy_blur else {}),
                    **clarity,
                },
                params, grid,
            )
        view_data = None
        if view is not None:
            view_data, error = _lookup_view(device_id, view)
            if error:
                return [TextContent(type="text", text=f"Capture failed: {error}")]
        try:
            grid_spec = _grid_spec(grid)
            (crop_x, crop_y, crop_w, crop_h), crop_note, check_match = _resolve_crop(
                view_data, crop_cell, grid_spec, crop_x, crop_y, crop_w, crop_h
            )
            check_match = check_match and camera_id is None and zoom_ratio is None and preset is None
            if crop_cell is not None or view_data is not None:
                params.update(crop_x=crop_x, crop_y=crop_y, crop_w=crop_w, crop_h=crop_h)
        except ValueError as e:
            return [TextContent(type="text", text=f"Capture failed: [INVALID_ARGUMENT] {e}")]
        if focus_x is not None or focus_y is not None:
            if focus_x is None or focus_y is None:
                return [TextContent(type="text", text="Capture failed: [INVALID_ARGUMENT] focus_x and focus_y must be set together")]
            missing = await _missing_controls(device_id, ["focus_point"], camera_id=camera_id)
            if missing:
                return [TextContent(type="text", text=f"Capture failed: {missing}")]
        if view_data is not None:
            apply_error = await _apply_view(device_id, view_data)
            if apply_error:
                return [TextContent(type="text", text=f"Capture failed: view {view_data['name']} {apply_error}")]
        capture_request = backend.capture(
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
                privacy_blur=True if privacy_blur else None,
                **({"keep": True} if keep else {}),
                **clarity,
            )
        kept_result = None
        keep_save_note = ""

        async def _capture_and_save_original():
            nonlocal kept_result, keep_save_note
            kept_result = await capture_request
            if kept_result.get("success") and save_to is not None:
                capture_id = (kept_result.get("data") or {}).get("capture_id")
                if capture_id is None:
                    keep_save_note = ", save failed: no capture_id received"
                else:
                    try:
                        original = await backend.zoom(capture_id, original=True)
                    except Exception as exc:
                        keep_save_note = f", save failed: {_gateway_error(exc)}"
                    else:
                        keep_save_note = (
                            _persist_image(original, "camera_capture", device_id, params, returned_image=False)
                            if original.get("success") else f", save failed: {_err_text(original)}"
                        )
            return kept_result

        contents = await _image_call(
            "camera_capture",
            device_id,
            "Capture",
            _capture_and_save_original() if keep else capture_request,
            {**params, "save_to": None} if keep else params,
            grid=grid_spec,
            crop_note=crop_note,
            view=view_data,
            check_match=check_match,
        )
        if keep and kept_result and kept_result.get("success"):
            data = kept_result.get("data") or {}
            capture_id = data.get("capture_id")
            if capture_id:
                contents[0] = TextContent(
                    type="text",
                    text=contents[0].text + (
                        f", capture_id={capture_id} (full {data.get('full_width')}x{data.get('full_height')})"
                        f" — zoom with camera_zoom(capture_id=...){keep_save_note}"
                    ),
                )
        return contents

    @mcp.tool()
    async def camera_preview(
        device_id: str,
        max_dimension: int = PREVIEW_MAX_DIMENSION,
        jpeg_quality: int = 70,
        crop_x: Optional[float] = None,
        crop_y: Optional[float] = None,
        crop_w: Optional[float] = None,
        crop_h: Optional[float] = None,
        save_to: Optional[str] = None,
        overwrite: bool = False,
        grid: Optional[str] = None,
        crop_cell: Optional[str] = None,
        view: Optional[str] = None,
        privacy_blur: Optional[bool] = None,
        target: bool = False,
        target_margin: Optional[float] = None,
    ) -> list:
        """Fast low-resolution frame (default 640 px long edge) to check framing
        before a full capture. Taken from the live camera feed without the
        still-capture sequence, so it is much faster than camera_capture.
        max_dimension: 160-1280.
        crop_*: optional normalized ROI cropped on the phone (same coords as
        camera_capture) — useful to verify a region before a high-res crop.
        grid labels the returned image; crop_cell selects a phone-side crop.
        view applies a saved setup and crop; a full-view frame gets a match score.
        save_to: write the JPEG to a project path; overwrite=true replaces it."""
        params = {key: value for key, value in locals().items() if value is not None}
        gate = await _missing_feature(device_id, "privacy_blur") if privacy_blur else None
        if gate:
            return [TextContent(type="text", text=f"Preview failed: {gate}")]
        if target:
            return await _target_image_call(
                "camera_preview", device_id, "Preview (target)", "preview_frame",
                {
                    "max_dimension": max(160, min(1280, int(max_dimension))),
                    "quality": max(1, min(100, int(jpeg_quality))),
                    **({"target_margin": float(target_margin)} if target_margin is not None else {}),
                    **({"privacy_blur": True} if privacy_blur else {}),
                },
                params, grid,
            )
        view_data = None
        if view is not None:
            view_data, error = _lookup_view(device_id, view)
            if error:
                return [TextContent(type="text", text=f"Preview failed: {error}")]
        try:
            grid_spec = _grid_spec(grid)
            (crop_x, crop_y, crop_w, crop_h), crop_note, check_match = _resolve_crop(
                view_data, crop_cell, grid_spec, crop_x, crop_y, crop_w, crop_h
            )
            if crop_cell is not None or view_data is not None:
                params.update(crop_x=crop_x, crop_y=crop_y, crop_w=crop_w, crop_h=crop_h)
        except ValueError as e:
            return [TextContent(type="text", text=f"Preview failed: [INVALID_ARGUMENT] {e}")]
        if view_data is not None:
            apply_error = await _apply_view(device_id, view_data)
            if apply_error:
                return [TextContent(type="text", text=f"Preview failed: view {view_data['name']} {apply_error}")]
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
                privacy_blur=True if privacy_blur else None,
            ),
            params,
            grid=grid_spec,
            crop_note=crop_note,
            view=view_data,
            check_match=check_match,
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
        save_to: Optional[str] = None,
        overwrite: bool = False,
        crop_cell: Optional[str] = None,
        view: Optional[str] = None,
        detect: Optional[List[str]] = None,
        privacy_blur: Optional[bool] = None,
        target: bool = False,
    ) -> list:
        """On-device scene analysis: OCR, barcodes and exposure/focus hints.

        Runs entirely on the phone (ML Kit). By default returns structured text
        only — no JPEG — so it is cheap to call often.
        text_blocks / barcodes include normalized boxes (x,y,w,h in 0..1) you
        can pass to camera_capture as crop_* to fetch a high-res ROI.
        stats.exposure is dark|ok|bright; stats.focus is blurry|soft|sharp.
        still=true forces a full still instead of a live preview frame.
        include_image=true also returns the analyzed JPEG (larger payload).
        detect: optional on-device models — ["hands", "faces", "objects"]
        (enable them with camera_ml first); results use the same 0..1 boxes.
        privacy_blur=true pixelates faces in any returned image.
        crop_cell selects a labelled cell in an 8x6 grid, inside crop_* when set.
        view applies a saved setup and crop; matching requires an image result.
        save_to: save the analyzed JPEG when available; overwrite=true replaces it.
        """
        params = {key: value for key, value in locals().items() if value is not None}
        gate = await _missing_feature(device_id, "privacy_blur") if privacy_blur else None
        gate = gate or (await _missing_feature(device_id, "ml") if detect else None)
        if gate:
            return [TextContent(type="text", text=f"Analyze failed: {gate}")]
        view_data = None
        if view is not None:
            view_data, error = _lookup_view(device_id, view)
            if error:
                return [TextContent(type="text", text=f"Analyze failed: {error}")]
        try:
            (crop_x, crop_y, crop_w, crop_h), crop_note, check_match = _resolve_crop(
                view_data, crop_cell, None, crop_x, crop_y, crop_w, crop_h
            )
            if crop_cell is not None or view_data is not None:
                params.update(crop_x=crop_x, crop_y=crop_y, crop_w=crop_w, crop_h=crop_h)
        except ValueError as e:
            return [TextContent(type="text", text=f"Analyze failed: [INVALID_ARGUMENT] {e}")]
        if view_data is not None:
            apply_error = await _apply_view(device_id, view_data)
            if apply_error:
                return [TextContent(type="text", text=f"Analyze failed: view {view_data['name']} {apply_error}")]
        t0 = time.monotonic()
        try:
            if target:
                gate = await _missing_feature(device_id, "target")
                if gate:
                    return [TextContent(type="text", text=f"Analyze failed: {gate}")]
                result = await backend.send_command(
                    device_id, "analyze",
                    params={
                        "target": True, "max_dimension": max_dimension, "still": still,
                        "include_image": include_image, "ocr": ocr, "barcodes": barcodes, "stats": stats,
                        **({"detect": list(detect)} if detect else {}),
                        **({"privacy_blur": True} if privacy_blur else {}),
                    },
                    timeout=45.0,
                )
            else:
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
                    detect=list(detect) if detect else None,
                    privacy_blur=True if privacy_blur else None,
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
            f"analyze_ms={data.get('analyze_ms')}{_timing_text(result)}"
            f"{'; ' + crop_note if crop_note else ''}",
            summary,
        ]
        lines[0] += _persist_image(
            result, "camera_analyze", device_id, params, returned_image=include_image
        )
        if view_data is not None and check_match and result.get("image"):
            try:
                lines[0] += _view_match_note(view_data, result["image"])
            except (OSError, ValueError, KeyError) as exc:
                logger.warning("tool camera_analyze device=%s view match failed: %s", device_id, exc)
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
        for h in data.get("hands") or []:
            if isinstance(h, dict):
                tip = h.get("index_tip") or {}
                lines.append(
                    f"Hand {h.get('handedness')} gesture={h.get('gesture')} ({h.get('gesture_score')}) "
                    f"pointing={h.get('pointing')} index_tip={tip.get('x')},{tip.get('y')} box={h.get('box')}"
                )
        for f in data.get("faces") or []:
            if isinstance(f, dict):
                lines.append(f"Face score={f.get('score')} box={f.get('box')}")
        for o in data.get("objects") or []:
            if isinstance(o, dict):
                lines.append(f"Object {o.get('label')} score={o.get('score')} box={o.get('box')}")
        lines.append(
            "JSON: "
            + json.dumps(
                {
                    "text": data.get("text"),
                    "text_blocks": blocks,
                    "barcodes": codes,
                    "hands": data.get("hands"),
                    "faces": data.get("faces"),
                    "objects": data.get("objects"),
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
        device_id: str, after_sequence: Optional[int] = None, wait_s: float = 5.0,
        save_to: Optional[str] = None, overwrite: bool = False,
        grid: Optional[str] = None,
    ) -> list:
        """Newest frame of the active stream.

        after_sequence: pass the sequence of the last frame you saw to wait
        (up to wait_s, max 30) for a newer one. Omit it to get the latest
        frame immediately.
        grid labels the returned frame so a later capture can use crop_cell.
        save_to: write the JPEG to a project path; overwrite=true replaces it."""
        params = {key: value for key, value in locals().items() if value is not None}
        try:
            grid_spec = _grid_spec(grid)
        except ValueError as e:
            return [TextContent(type="text", text=f"Frame failed: [INVALID_ARGUMENT] {e}")]
        return await _image_call(
            "camera_stream_frame",
            device_id,
            "Frame",
            backend.stream_frame(device_id, after_sequence=after_sequence, wait_s=wait_s),
            params,
            grid=grid_spec,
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

    helpers = dict(
        image_contents=_image_contents,
        persist=_persist_image,
        err_text=_err_text,
        timing_text=_timing_text,
        gateway_error=_gateway_error,
        trace=_trace,
        missing_feature=_missing_feature,
    )
    register_bench_tools(mcp, backend, **helpers)
    register_ml_tools(mcp, backend, **helpers)
    register_zoom_tools(mcp, backend, **helpers)
    register_target_tools(mcp, backend, **helpers)
    register_clip_tools(mcp, backend, **helpers)
    register_prompts(mcp, enabled)
    # Drop tools that are not selected (smaller tool list = less context for
    # every agent session).
    for tool in ALL_TOOLS:
        if tool not in enabled:
            mcp.remove_tool(tool)
    for info in mcp._tool_manager.list_tools():
        info.parameters = compact_schema(info.parameters)
        # Python < 3.13 keeps the docstring indentation, which costs tokens.
        if info.description:
            info.description = inspect.cleandoc(info.description)
    return mcp
