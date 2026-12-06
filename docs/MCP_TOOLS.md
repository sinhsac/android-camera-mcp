# MCP Tool Contract

The MCP server is the AI-facing interface. Tools below match the implemented Python MCP server.

## How calls are paced (important for agents)

- **One at a time per phone**: the gateway queues calls for a device and runs them in arrival order. A control followed by a capture, or two parallel calls, both complete; neither fails because of the other.
- **Capture cooldown waits instead of failing**: a capture within ~1.5 s of the previous one (or ~1 s after a failed command) waits for the remainder.
- **Flood protection**: more than 4 waiting calls, or a wait longer than the call's timeout, returns `RATE_LIMITED`. Wait for earlier results; do not retry in a loop.
- **Deadlines everywhere**: each command carries a deadline the phone enforces; a stuck camera is reopened after 20 s. The AI always gets an answer.
- **Offline / timeout**: `DEVICE_OFFLINE` or `REQUEST_TIMEOUT` means the phone is unreachable or busy; wait and call `camera_list` again.
- **Gateway down**: `GATEWAY_UNAVAILABLE` means the gateway daemon (`android-camera-mcp gateway` / `python main.py gateway`) is not running.
- **Timing line**: image and control results end with `(total … ms, queued … ms, phone … ms, transfer … ms)`.

The server's MCP `instructions` tell the agent to call one tool at a time and look at each image before deciding the next action.

## Device tools

### `camera_list`
Connected agents, online/stale status, app version, state, active camera, camera ids with facing, controls of the active camera, active stream, battery and thermal status.

### `camera_info`
Input: `device_id`
Full capabilities: per-camera zoom range, exposure range, flash, autofocus,
manual focus, focal lengths, max JPEG size, `features`; plus stream, queue,
health, pending command count and last_seen.

### `camera_status`
Input: `device_id`
Asks the phone directly: state (idle / capturing / streaming), active camera, uptime, commands handled, live-frame support, battery, charging, temperature, thermal status, stream info and (app 0.6.0+) `settings`: zoom, torch, focus mode/point, exposure mode/ISO/shutter/locks/anti-banding, plus `measured` ISO, shutter and AF/AE state from the latest frame.

## Capture tools

### `camera_capture`
Inputs:
- `device_id` (required)
- `camera_id`: switch to this camera first
- `max_dimension` (default 1600, long edge; `0` = full sensor size)
- `width`, `height`: extra upper bounds; aspect ratio is kept, never upscaled
- `jpeg_quality` (1–100)
- `zoom_ratio`, `torch`, `flash_mode` (`off|auto|on`)
- `focus_mode` (`auto|continuous`), `exposure_compensation`
- `preset` (`general|document|macro|low_light`): phone-side profile; explicit args win
- `crop_x`, `crop_y`, `crop_w`, `crop_h` (0..1, upright): ROI cropped **on the phone** before upload; `max_dimension` then applies to that ROI
- `focus_x`, `focus_y` (0..1, upright, same coords as `crop_*`): focus and meter on this point before the shot, then hold it (needs `focus_point` on the camera used: the `camera_id` camera when given, else the active one)

Recommended framing workflow: `camera_preview` → pick ROI → `camera_capture(crop_*=..., max_dimension=1600)` (optionally with `zoom_ratio`).

Returns a text line with size, camera id and timing, plus the image.

### `camera_preview`
Inputs: `device_id`, `max_dimension` (160–1280, default 640), `jpeg_quality` (default 70), optional `crop_x`, `crop_y`, `crop_w`, `crop_h` (0..1, upright ROI cropped on the phone).

Fast low-resolution frame. Sources, in order:
1. the newest frame of an active stream if it is under 2 s old (no phone round trip),
2. a frame from the phone's live analysis stream (no shutter sequence, typically 100–300 ms on the phone),
3. a small still capture, for older app versions or cameras without live frames.

The text line reports `source=stream|preview_frame|capture`.

## Analysis tools

### `camera_analyze`
On-device OCR + barcodes + exposure/focus stats (ML Kit, offline).

Inputs: `device_id`, `max_dimension` (default 1280), `still` (default false =
live frame), `include_image` (default false), `ocr` / `barcodes` / `stats`
(default true), optional `crop_*`.

Returns text with:
- concatenated OCR text and per-block boxes (`x,y,w,h` for `camera_capture` crop)
- barcodes with format and boxes
- `stats.exposure` (`dark|ok|bright`) and `stats.focus` (`blurry|soft|sharp`) plus hints
- a compact JSON blob for programmatic use

Prefer this over `camera_capture` when you need a meter reading, label, or QR
code — it avoids transferring a large image.

## Streaming tools

Streaming is temporary and opt-in.

### `camera_stream_start`
Inputs: `device_id`, `fps` (0.2–5, default 1), `max_dimension` (160–1280, default 640), `jpeg_quality` (default 70), `duration_s` (5–300, default 60), `idle_timeout_s` (5–120, default 30).

The stream stops by itself after `duration_s`, when no `camera_stream_frame` call arrived for `idle_timeout_s`, when the phone gets too hot (`THERMAL_LIMIT`), or when the phone disconnects.

### `camera_stream_frame`
Inputs: `device_id`, `after_sequence` (optional), `wait_s` (default 5, max 30).

Returns the newest frame. With `after_sequence`, waits for a frame newer than that sequence (pass the `sequence` of the last frame you saw). Returns `REQUEST_TIMEOUT` if no newer frame arrived in `wait_s`, `STREAM_NOT_ACTIVE` (with the stop reason) if the stream ended.

### `camera_stream_stop`
Input: `device_id`. Idempotent.

## Camera controls

All controls apply to the active camera. Unsupported ones return `UNSUPPORTED_CONTROL`.

| Tool | Purpose |
|------|---------|
| `camera_set_zoom` | Zoom ratio, clamped to `zoom_range` (may be < 1.0 on ultra-wide capable cameras) |
| `camera_set_torch` | Continuous torch on/off |
| `camera_set_flash` | Flash mode for later captures |
| `camera_set_focus` | `continuous`, `auto` (one scan), or `manual` with `distance` 0.0 (infinity) – 1.0 (closest); `x`, `y` (0..1) focus and meter on a point and hold it (needs `focus_point`) |
| `camera_set_exposure` | EV compensation steps (omit everything to reset to 0); manual `iso` / `exposure_time_ms` (needs `manual_exposure`), `mode="auto"` to go back; `ae_lock`, `awb_lock`; `antibanding` off / 50hz / 60hz / auto |
| `camera_select_lens` | Switch active camera by id from `camera_info` |

### Reading LEDs, screens and instruments

Auto exposure is tuned for scenes, not light sources: a lit LED blows out to
white and its colour is lost, and LCD/OLED screens or LED lighting can band.
When the active camera lists `manual_exposure`:

1. `camera_status` → `settings.measured` shows what auto exposure picked.
2. `camera_set_exposure(iso=100, exposure_time_ms=2)` (try 1–10 ms) keeps LEDs
   coloured and readable; screens usually need 5–20 ms.
3. `camera_set_exposure(antibanding="50hz")` (or `60hz`) to match the mains
   frequency if the image shows bands.
4. `camera_set_focus(x=…, y=…)` to focus on the board or display instead of
   whatever is in the centre.
5. `camera_set_exposure(mode="auto")` and `camera_set_focus("continuous")` to
   go back.

The MCP server refuses these parameters with `UNSUPPORTED_CONTROL` when the
active camera does not list the control, because older app versions would
otherwise ignore them silently.

## Error codes agents should handle

- `RATE_LIMITED` – too many calls queued; wait for earlier results
- `CAMERA_BUSY` – a local test capture is running on the phone
- `DEVICE_OFFLINE` / `DEVICE_DISCONNECTED` – phone unreachable
- `REQUEST_TIMEOUT` – slow network, stuck camera, or no new stream frame
- `GATEWAY_UNAVAILABLE` – gateway daemon not running
- `STREAM_NOT_ACTIVE` – no stream; call `camera_stream_start`
- `THERMAL_LIMIT` – phone too hot to stream
- `UNSUPPORTED_CONTROL` / `INVALID_ARGUMENT`
- `CAPTURE_FAILED` / `CAMERA_UNAVAILABLE` / `CAMERA_PERMISSION_DENIED`
