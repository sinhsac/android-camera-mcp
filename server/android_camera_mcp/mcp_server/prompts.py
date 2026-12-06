"""MCP prompts: ready-made bench workflows for agents using the phone as eyes.

MCP clients show these as slash-commands or prompt templates. Each one
spells out the order of tool calls that gives reliable answers on an
electronics / robotics bench.
"""

from __future__ import annotations

from typing import Callable, Iterable, Optional

from mcp.server.fastmcp import FastMCP


def register_prompts(mcp: FastMCP, tools: Optional[Iterable[str]] = None) -> None:
    """Register the workflows whose tools are loaded (tools=None: all of them)."""
    loaded = None if tools is None else set(tools)

    def prompt(*needs: str) -> Callable:
        if loaded is None or all(n in loaded for n in needs):
            return mcp.prompt()
        return lambda fn: fn

    @prompt("camera_view_save", "camera_view_list")
    def bench_setup(device_id: str = "") -> str:
        """Set up the phone as a bench camera: views for the places you will look at."""
        dev = device_id or "<device_id from camera_list>"
        return f"""You are using an Android phone mounted over an electronics bench as your camera ({dev}).
Set it up once so later checks are one call each:
1. camera_list, then camera_info: note the cameras, zoom range and whether manual_exposure / focus_point are listed.
2. camera_capture(grid="auto", max_dimension=1600): look at the whole bench and name the areas you will need
   (e.g. the MCU board, the LEDs, the OLED, the multimeter).
3. For each area: camera_set_zoom if useful, camera_set_focus(x=..., y=...) on it, and for LEDs/screens a short
   manual exposure (camera_set_exposure(iso=100, exposure_time_ms=2..10)); check with
   camera_capture(crop_cell="..", grid="..") and then camera_view_save(name="mcu_pins", crop_cell=.., grid=.., note=..).
4. camera_view_list to confirm. Later use camera_capture(view="mcu_pins"); a low view match means the rig moved.
5. Put the settings back: camera_set_exposure(mode="auto"), camera_set_focus("continuous")."""

    @prompt("camera_probe")
    def bench_verify_led(device_id: str = "", led: str = "the status LED", expected: str = "blinks at 1 Hz") -> str:
        """Verify an LED's behaviour (blink rate, colour, on/off) after flashing firmware."""
        dev = device_id or "<device_id>"
        return f"""Verify that {led} {expected}, using the phone camera {dev}. Do not judge blinking from single photos.
1. Locate the LED: camera_capture(grid="auto") (or a saved view); note its grid cell or box. Zoom in with
   crop_cell to make the region tight around the LED.
2. If manual_exposure is listed: camera_set_exposure(iso=100, exposure_time_ms=2) so the LED does not
   saturate to white (keeps colour and on/off contrast). antibanding="50hz"/"60hz" if room lighting flickers.
3. camera_probe(regions=[{{"id": "led", "cell": "<cell>"}}], grid="<grid>", duration_s=5) — for a slow pattern
   use a duration that covers at least 3 cycles. Add a second region on an always-off spot as a reference.
4. Read state, frequency_hz, duty, color and pattern_ms. Pass/fail against "{expected}"; quote the numbers.
   frequency is reliable up to ~12 Hz; PWM-dimmed LEDs read as steady.
5. If the LED reacts to flashing or a command, catch it with camera_wait(mode="change", <LED box>) started
   together with the action (a background `sleep 2 && <flash command>`).
6. Restore: camera_set_exposure(mode="auto")."""

    @prompt("camera_wait")
    def bench_verify_wiring(device_id: str = "", connections: str = "GPIO4 -> LED anode via 220R") -> str:
        """Check physical wiring against an expected connection list."""
        dev = device_id or "<device_id>"
        return f"""Check the wiring on the bench against this list, using the phone camera {dev}:
{connections}
1. Overview: camera_capture(grid="auto", max_dimension=1600). Identify the boards, the breadboard and wire colours.
2. For every connection, zoom into both ends: camera_capture(crop_cell="<cells>", grid="<grid>",
   max_dimension=1600). Use camera_set_focus(x=.., y=..) on small parts; read pin labels, resistor bands and
   breadboard row/column numbers from the close-ups, not from the overview.
3. If the person's hands are in the way, camera_wait(mode="hands_clear") (needs the 'gestures' model).
4. If something is ambiguous, ask the person to point at it and use camera_wait(mode="pointing").
5. Report each connection as OK / WRONG / CANNOT SEE with the cell you looked at. Never guess a pin you could
   not read; ask for a closer shot or better light instead (torch, or diffuse light against glare).
6. Save evidence when useful: camera_capture(..., save_to="docs/wiring/<name>.jpg")."""

    @prompt("camera_burst", "camera_wait")
    def bench_read_instrument(device_id: str = "", instrument: str = "the multimeter") -> str:
        """Read a display: multimeter, OLED/LCD, 7-segment, power supply."""
        dev = device_id or "<device_id>"
        return f"""Read {instrument} with the phone camera {dev}.
1. Find it: camera_capture(grid="auto") or a saved view; crop to the display with crop_cell.
2. Screens and LCDs: camera_set_exposure(iso=100, exposure_time_ms=8..20) and antibanding matching the mains
   frequency to avoid banding; focus on it with camera_set_focus(x=.., y=..).
3. Try camera_analyze(crop_cell=.., grid=..) first (OCR, no big image). If OCR misses segments (7-segment
   digits often fail), read the high-resolution crop yourself: camera_capture(crop_cell=.., max_dimension=1600).
4. Report value, unit and range/mode switches; if the reading changes, use camera_burst(frames=6, fps=2) or
   camera_wait(mode="stable") before reading.
5. Restore auto exposure afterwards."""

    @prompt("camera_burst", "camera_wait")
    def bench_watch_motion(device_id: str = "", what: str = "the servo") -> str:
        """Observe a moving mechanism (servo, motor, robot) and describe what happened."""
        dev = device_id or "<device_id>"
        return f"""Observe {what} with the phone camera {dev}.
1. Frame it: camera_capture(grid="auto"); choose a region that contains the whole motion.
2. Start the motion and capture it: camera_burst(frames=8-12, fps=5-10, crop_cell=..) right after starting it
   (or start the action in the background with a short delay, then call camera_burst).
3. Read the contact sheet in order (#1..#N, +ms) and describe the motion: direction, range, end position, timing.
4. To know when it has stopped: camera_wait(mode="stable", stable_s=1). camera_moving=true means the phone itself
   moved (e.g. it is mounted on the robot) and pixel-based waits are not meaningful."""
