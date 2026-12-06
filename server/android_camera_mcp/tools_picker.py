"""Choose which MCP tools the agents load: `android-camera-mcp tools`.

An interactive checklist (curses) writes the choice to tools.conf, which
`android-camera-mcp mcp` reads when it is started without --toolsets. All
agents registered as plain `android-camera-mcp mcp` then load the same set.

    android-camera-mcp tools              # checklist: space toggles, enter saves
    android-camera-mcp tools --list       # show the current selection
    android-camera-mcp tools --set base   # write a selection without the checklist
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import time
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

from .mcp_server.tools import (
    ALL_TOOLS,
    DEFAULT_TOOLS_CONF,
    PRESETS,
    TOOLSETS,
    build_instructions,
    create_mcp_server,
    read_tools_conf,
    select_tools,
)

REQUIRED = "camera_list"

GROUP_TITLES = {
    "core": "Core",
    "bench": "Bench (LEDs, motion, waiting, many zooms)",
    "views": "Saved views",
    "ai": "On-device AI",
    "target": "Follow one object",
    "clips": "Video clips",
}

# Two short lines per tool, in plain words. A tool missing here falls back to
# the first sentence of its MCP description.
DESCRIPTIONS: Dict[str, Tuple[str, str]] = {
    "camera_list": ("Find the connected phones and whether they are online.",
                    "Agents call this first, so it is always on."),
    "camera_info": ("What each camera can do: zoom range, manual focus and",
                    "exposure, flash, focus point; plus battery and heat."),
    "camera_status": ("Live phone state: idle / capturing / streaming, battery,",
                      "heat, and the ISO and shutter auto exposure chose."),
    "camera_capture": ("Full-quality photo. Crops on the phone, grid cells, zoom,",
                       "torch, focus point, sharpening (focus_on_crop, stack)."),
    "camera_preview": ("Quick low-resolution frame to check framing.",
                       "Cheaper than a full capture; supports grid and crop."),
    "camera_analyze": ("Reads text (OCR) and barcodes on the phone and returns",
                       "JSON instead of an image; also brightness/focus stats."),
    "camera_stream_start": ("Start a live low-res stream to watch a scene over time.",
                            "Use with camera_stream_frame and camera_stream_stop."),
    "camera_stream_frame": ("Get the newest frame of a running stream.",
                            "Only useful together with camera_stream_start."),
    "camera_stream_stop": ("Stop a running stream.",
                           "Streams also stop by themselves after a timeout."),
    "camera_set_zoom": ("Set the zoom of the active camera and keep it.",
                        "camera_capture can also zoom per shot (zoom_ratio)."),
    "camera_set_torch": ("Turn the phone's light on or off and keep it.",
                         "camera_capture can also switch it per shot (torch)."),
    "camera_set_flash": ("Set the flash mode (off / auto / on) for later photos.",
                         "Rarely needed; camera_capture takes flash_mode."),
    "camera_set_focus": ("Focus on a point (a chip, an LED) and hold it, or set",
                         "continuous or manual focus."),
    "camera_set_exposure": ("Manual ISO and shutter for LEDs and screens, AE/AWB",
                            "lock, and anti-flicker for 50/60 Hz lights."),
    "camera_select_lens": ("Switch between the phone's cameras (back, front, ...).",
                           "camera_capture can also pick one per shot (camera_id)."),
    "camera_probe": ("Measures LEDs: on/off, colour, blink rate and duty cycle",
                     "at ~30 fps on the phone. Numbers only, no photos."),
    "camera_burst": ("Several live frames in one timed contact sheet.",
                     "For motion: servos, motors, a changing display."),
    "camera_wait": ("Waits until a region changes, the scene is still, hands",
                    "are out of the way, or someone points (gestures model)."),
    "camera_zoom": ("Many close-ups of ONE full-res shot (capture keep=true),",
                    "cropped on the PC instantly; tiles to read a whole board."),
    "camera_view_save": ("Save the camera setup (lens, zoom, focus, exposure, crop)",
                         "under a name, for fixed spots on the bench."),
    "camera_view_list": ("List the saved views.",
                         "Only needed when you use saved views."),
    "camera_view_delete": ("Delete a saved view.",
                           "Only needed when you use saved views."),
    "camera_view_apply": ("Apply a saved view's settings without taking a photo.",
                          "camera_capture(view=...) applies it and shoots."),
    "camera_ml": ("Turn on-device AI models on or off (hands, faces, segmenter,",
                  "objects) and see their status. The app can do this too."),
    "camera_cutout": ("Background removal: cut ONE object out as a transparent",
                      "PNG at full resolution (point, box, cell, label, pointing)."),
    "camera_target_set": ("Pick one object (point, box, label, pointing) and keep",
                          "tracking it; then target=true on capture / burst / wait."),
    "camera_target_status": ("Where the tracked object is now and how it moves.",
                             "Needs camera_target_set."),
    "camera_target_clear": ("Stop tracking the selected object.",
                            "Needs camera_target_set."),
    "camera_clip": ("Record a short MP4 (up to 15 s) for you to watch; the",
                    "agent gets a keyframe sheet. save_to stores the video."),
    "camera_clip_frames": ("Exact frames of a recorded clip at the times you ask.",
                           "Needs camera_clip."),
}

# Calibrated against Claude Code's /context counts for these tools (within
# ~1% on the base package and on all tools): description and input-schema
# characters count differently; instructions ~ 0.34 * chars + 139.
_DESC_SLOPE, _SCHEMA_SLOPE, _TOOL_OFFSET = 0.4186, 0.3852, 37.9
_INSTR_SLOPE, _INSTR_OFFSET = 0.34, 139.0


def conf_path(explicit: Optional[str] = None) -> Path:
    return Path(explicit or os.environ.get("ANDROID_CAMERA_MCP_TOOLS_CONF") or DEFAULT_TOOLS_CONF).expanduser()


def group_of(tool: str) -> str:
    for group, tools in TOOLSETS.items():
        if tool in tools:
            return group
    return "core"


def tool_estimates() -> Tuple[Dict[str, int], Dict[str, str]]:
    """(approximate tokens per tool, first sentence of each MCP description)."""
    mcp = create_mcp_server(object())
    tokens: Dict[str, int] = {}
    firsts: Dict[str, str] = {}
    for t in asyncio.run(mcp.list_tools()):
        desc, schema = len(t.description or ""), len(json.dumps(t.inputSchema))
        tokens[t.name] = max(1, round(_DESC_SLOPE * desc + _SCHEMA_SLOPE * schema + _TOOL_OFFSET))
        firsts[t.name] = (t.description or "").strip().split("\n")[0].split(". ")[0].strip()
    return tokens, firsts


def instructions_estimate(selection: Iterable[str]) -> int:
    return round(_INSTR_SLOPE * len(build_instructions(set(selection))) + _INSTR_OFFSET)


def description(tool: str, firsts: Dict[str, str]) -> Tuple[str, str]:
    if tool in DESCRIPTIONS:
        return DESCRIPTIONS[tool]
    return (firsts.get(tool) or "(no description)")[:70], ""


def fmt_tokens(n: int, approx: str = "≈") -> str:
    return f"{approx}{n / 1000:.1f}k" if n >= 1000 else f"{approx}{n}"


def _compress(names: Set[str]) -> List[str]:
    """Tool names -> items, using a toolset name when all its tools are present."""
    left = set(names)
    items: List[str] = []
    for group, tools in TOOLSETS.items():
        if len(tools) > 1 and set(tools) <= left:
            items.append(group)
            left -= set(tools)
    items += [t for t in ALL_TOOLS if t in left]
    return items


def shortest_spec(selection: Iterable[str]) -> str:
    """The shortest --toolsets value that selects exactly these tools."""
    sel = set(selection) | {REQUIRED}
    unknown = sel - set(ALL_TOOLS)
    if unknown:
        raise ValueError(f"unknown tools {sorted(unknown)}")
    candidates = []
    for start, tools in (("base", PRESETS["base"]), ("core", TOOLSETS["core"]), ("all", ALL_TOOLS)):
        base = set(tools)
        items = [start] + _compress(sel - base) + ["-" + i for i in _compress(base - sel)]
        candidates.append(",".join(items))
    best = min(candidates, key=len)
    assert select_tools(best) == sel, (best, sorted(sel))
    return best


def load_selection(path: Path) -> Tuple[Set[str], str]:
    """(selection to start the checklist from, a note on where it came from)."""
    try:
        spec = read_tools_conf(path)
    except OSError as exc:
        return set(PRESETS["base"]), f"could not read {path} ({exc}); starting from the base package"
    if spec is None:
        return set(PRESETS["base"]), "no saved choice yet; the base package is ticked"
    try:
        return select_tools(spec), f"current choice from {path}"
    except ValueError as exc:
        return set(PRESETS["base"]), f"{path} is not valid ({exc}); starting from the base package"


def save_selection(path: Path, selection: Iterable[str], tokens: Dict[str, int]) -> str:
    sel = set(selection) | {REQUIRED}
    spec = shortest_spec(sel)
    total = sum(tokens.get(t, 0) for t in sel)
    names = [t for t in ALL_TOOLS if t in sel]
    lines = [
        "# Tools the android-camera MCP server loads when started without --toolsets.",
        "# Edit with: android-camera-mcp tools   (or bench-eyes tools)",
        f"# Saved {time.strftime('%Y-%m-%d %H:%M')}: {len(names)} tools, {fmt_tokens(total)} tokens.",
    ]
    for i in range(0, len(names), 4):
        lines.append("#   " + ", ".join(names[i:i + 4]))
    lines.append(spec)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_text("\n".join(lines) + "\n", encoding="utf-8")
    tmp.replace(path)
    return spec


def summary(selection: Iterable[str], tokens: Dict[str, int], approx: str = "≈", dot: str = "·") -> str:
    sel = set(selection)
    total = sum(tokens.get(t, 0) for t in sel)
    return (f"{len(sel)} tools {dot} {fmt_tokens(total, approx)} tokens of tool definitions "
            f"(+{fmt_tokens(instructions_estimate(sel), approx)} instructions)")


# ---- checklist -----------------------------------------------------------

class Checklist:
    """State of the checklist, separate from drawing so it can be tested."""

    def __init__(self, selection: Set[str]):
        self.tools: List[str] = list(ALL_TOOLS)
        self.selected: Set[str] = set(selection) | {REQUIRED}
        self.cursor = 0
        self.message = ""

    def toggle(self) -> None:
        tool = self.tools[self.cursor]
        if tool == REQUIRED:
            self.message = "camera_list is required: agents need it to find the phone."
        elif tool in self.selected:
            self.selected.discard(tool)
            self.message = ""
        else:
            self.selected.add(tool)
            self.message = ""

    def preset(self, which: str) -> None:
        if which == "base":
            self.selected = set(PRESETS["base"])
        elif which == "all":
            self.selected = set(ALL_TOOLS)
        else:
            self.selected = {REQUIRED}
        self.message = {"base": "Base package ticked.", "all": "All tools ticked.", "none": "Only camera_list left."}[which]

    def move(self, delta: int) -> None:
        self.cursor = max(0, min(len(self.tools) - 1, self.cursor + delta))


def _rows(tools: Sequence[str]) -> List[Tuple[str, str]]:
    rows: List[Tuple[str, str]] = []
    last = None
    for tool in tools:
        g = group_of(tool)
        if g != last:
            rows.append(("header", g))
            last = g
        rows.append(("tool", tool))
    return rows


def _run_curses(state: Checklist, tokens: Dict[str, int], firsts: Dict[str, str], note: str) -> bool:
    import curses
    import locale

    # ncurses measures non-ASCII text by the locale; without this, UTF-8
    # symbols are counted as several columns and the screen gets garbled.
    locale.setlocale(locale.LC_ALL, "")
    utf8 = (locale.getpreferredencoding(False) or "").lower().replace("-", "") == "utf8"
    sym = (
        {"keys": "↑/↓ move", "dot": "·", "rule": "─", "approx": "≈"} if utf8
        else {"keys": "Up/Down move", "dot": "|", "rule": "-", "approx": "~"}
    )
    saved = {"ok": False}

    def ui(scr) -> None:
        try:
            curses.curs_set(0)  # not every terminal can hide the cursor
        except curses.error:
            pass
        scr.keypad(True)
        green = curses.A_BOLD
        dim = curses.A_DIM
        if curses.has_colors():
            try:
                curses.start_color()
                curses.use_default_colors()
                curses.init_pair(1, curses.COLOR_GREEN, -1)
                green = curses.color_pair(1) | curses.A_BOLD
            except curses.error:
                pass
        rows = _rows(state.tools)
        tool_line: Dict[str, int] = {}
        top = 0
        state.message = note
        while True:
            h, w = scr.getmaxyx()
            scr.erase()
            body_top, body_bottom = 2, h - 3  # header 2 lines, footer 2 lines (+1 spare)
            # Lay out every row as lines: header 1 line, tool 3 lines.
            lines: List[Tuple[str, str, int]] = []  # (kind, value, part)
            for kind, value in rows:
                if kind == "header":
                    lines.append(("header", value, 0))
                else:
                    tool_line[value] = len(lines)
                    for part in range(3):
                        lines.append(("tool", value, part))
            current = state.tools[state.cursor]
            first = tool_line[current]
            height = max(1, body_bottom - body_top)
            if first < top:
                top = max(0, first - (1 if first and lines[first - 1][0] == "header" else 0))
            if first + 3 > top + height:
                top = first + 3 - height

            def put(y: int, x: int, text: str, attr: int = 0) -> None:
                if 0 <= y < h and x < w:
                    try:
                        scr.addnstr(y, x, text, max(0, w - x - 1), attr)
                    except curses.error:
                        pass

            put(0, 0, " Android camera tools ".ljust(w), curses.A_REVERSE | curses.A_BOLD)
            d = f" {sym['dot']} "
            put(1, 0, " " + d.join([sym["keys"], "space tick/untick", "b base", "a all", "n none",
                                    "enter save", "q quit"]), dim)
            for i in range(height):
                idx = top + i
                if idx >= len(lines):
                    break
                kind, value, part = lines[idx]
                y = body_top + i
                if kind == "header":
                    title = GROUP_TITLES.get(value, value)
                    put(y, 1, f"{sym['rule'] * 2} {title} " + sym["rule"] * max(0, w - 8 - len(title)), dim)
                    continue
                on = value in state.selected
                is_cur = value == current
                if part == 0:
                    box = "[*]" if value == REQUIRED else ("[x]" if on else "[ ]")
                    label = f" {box} {value}"
                    est = f"{fmt_tokens(tokens.get(value, 0), sym['approx'])} tokens "
                    attr = (curses.A_REVERSE if is_cur else 0) | (green if on else 0)
                    put(y, 0, label.ljust(max(len(label), w - len(est) - 1)) + est, attr)
                else:
                    text = description(value, firsts)[part - 1]
                    put(y, 7, text, dim if not on else 0)
            put(h - 2, 0, " Selected " + summary(state.selected, tokens, sym["approx"], sym["dot"]), curses.A_BOLD)
            put(h - 1, 0, " " + state.message, dim)
            scr.refresh()

            key = scr.getch()
            if key in (curses.KEY_UP, ord("k")):
                state.move(-1)
            elif key in (curses.KEY_DOWN, ord("j")):
                state.move(1)
            elif key == curses.KEY_PPAGE:
                state.move(-max(1, height // 3))
            elif key == curses.KEY_NPAGE:
                state.move(max(1, height // 3))
            elif key in (curses.KEY_HOME, ord("g")):
                state.cursor = 0
            elif key in (curses.KEY_END, ord("G")):
                state.cursor = len(state.tools) - 1
            elif key == ord(" "):
                state.toggle()
            elif key == ord("b"):
                state.preset("base")
            elif key == ord("a"):
                state.preset("all")
            elif key == ord("n"):
                state.preset("none")
            elif key in (10, 13, curses.KEY_ENTER):
                saved["ok"] = True
                return
            elif key in (ord("q"), 27):
                return
            elif key == curses.KEY_RESIZE:
                pass

    curses.wrapper(ui)
    return saved["ok"]


def _print_list(selection: Set[str], tokens: Dict[str, int], firsts: Dict[str, str], source: str) -> None:
    print(f"Tool selection: {source}")
    for group in TOOLSETS:
        print(f"\n  {GROUP_TITLES.get(group, group)}")
        for tool in TOOLSETS[group]:
            mark = "x" if tool in selection else " "
            print(f"   [{mark}] {tool:<24} {fmt_tokens(tokens.get(tool, 0)):>7} tokens   {description(tool, firsts)[0]}")
    print(f"\n  Selected {summary(selection, tokens)}")


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        prog="android-camera-mcp tools",
        description="Choose which camera tools the agents load (saved in tools.conf).",
    )
    parser.add_argument("--list", action="store_true", help="Show the current selection and exit")
    parser.add_argument("--set", metavar="SPEC", help="Save a selection without the checklist, e.g. 'base' or 'base,camera_wait'")
    parser.add_argument("--conf", metavar="PATH", help=f"Selection file (default {DEFAULT_TOOLS_CONF})")
    args = parser.parse_args(argv)
    path = conf_path(args.conf)
    tokens, firsts = tool_estimates()

    if os.environ.get("ANDROID_CAMERA_MCP_TOOLSETS"):
        print("Note: ANDROID_CAMERA_MCP_TOOLSETS is set in this shell; it overrides tools.conf for "
              "servers started from here.", file=sys.stderr)

    if args.set is not None:
        try:
            selection = select_tools(args.set)
        except ValueError as exc:
            print(f"--set: {exc}", file=sys.stderr)
            return 2
        spec = save_selection(path, selection, tokens)
        print(f"Saved to {path}: {spec}\n  {summary(selection | {REQUIRED}, tokens)}")
        print("New agent sessions load it. In a running Claude Code session: /mcp, then reconnect.")
        return 0

    selection, note = load_selection(path)
    if args.list:
        source = str(path) if read_tools_conf(path) else "no tools.conf (agents load every tool)"
        _print_list(selection if read_tools_conf(path) else set(ALL_TOOLS), tokens, firsts, source)
        return 0

    if not (sys.stdin.isatty() and sys.stdout.isatty()):
        print("The checklist needs an interactive terminal. Use --list, or --set SPEC "
              "(for example --set base,camera_wait).", file=sys.stderr)
        return 2
    state = Checklist(selection)
    try:
        ok = _run_curses(state, tokens, firsts, note)
    except Exception as exc:  # curses can fail on odd terminals
        print(f"Could not open the checklist ({exc}). Use --set SPEC instead.", file=sys.stderr)
        return 2
    if not ok:
        print("Not saved; nothing changed.")
        return 1
    spec = save_selection(path, state.selected, tokens)
    print(f"Saved to {path}: {spec}")
    print(f"  {summary(state.selected | {REQUIRED}, tokens)}")
    print("New agent sessions load it. In a running Claude Code session: /mcp, then reconnect.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
