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

## Toolsets

The stdio server exposes all 30 tools by default for compatibility. To expose fewer, the server takes the first of these that is set:

1. `android-camera-mcp mcp --toolsets base,camera_wait`
2. the environment variable `ANDROID_CAMERA_MCP_TOOLSETS`
3. the file `~/.android-camera-mcp/tools.conf` (another path: `ANDROID_CAMERA_MCP_TOOLS_CONF`)

The file lets every agent registered as plain `android-camera-mcp mcp` share one choice. Edit it with the checklist `android-camera-mcp tools`:
- arrows move, space ticks or unticks a tool, Enter saves;
- each tool shows two lines of description and its approximate token cost.

`android-camera-mcp tools --list` shows the current choice, and `android-camera-mcp tools --set base` writes one without the checklist. In the file, `#` starts a comment, and lines are joined with commas.

- Items are comma-separated and case-insensitive.
- An item is a toolset name, `all`, the preset `base`, or a single tool name such as `camera_cutout`.
- A leading `-` drops a toolset or tool, for example `-camera_stream_start` or `-clips`.
- Selection starts from `core`, or from the preset when a preset is the first item. Drops apply after all additions.
- An empty value selects every tool. `camera_list` cannot be dropped. An unknown name is an error.
- If the value begins with `-`, write it as `--toolsets=-clips`, or start with a positive item such as `core,-clips`. Otherwise it is read as a separate option.
- The selected tools also determine the MCP instructions (steps for tools that are not loaded are left out) and which bench prompts are offered.

| Toolset | Member tools |
|---------|--------------|
| `core` | `camera_list`, `camera_info`, `camera_status`, `camera_capture`, `camera_preview`, `camera_analyze`, `camera_stream_start`, `camera_stream_frame`, `camera_stream_stop`, `camera_set_zoom`, `camera_set_torch`, `camera_set_flash`, `camera_set_focus`, `camera_set_exposure`, `camera_select_lens` |
| `bench` | `camera_probe`, `camera_burst`, `camera_wait`, `camera_zoom` |
| `views` | `camera_view_save`, `camera_view_list`, `camera_view_delete`, `camera_view_apply` |
| `ai` | `camera_ml`, `camera_cutout` |
| `target` | `camera_target_set`, `camera_target_status`, `camera_target_clear` |
| `clips` | `camera_clip`, `camera_clip_frames` |

Measured with Claude Code's `/context`: all 30 tools cost about 11.7k context tokens, plus 1.6k for the instructions. `core` costs about 5.3k plus 1.0k. A toolset controls tool visibility, not what an installed phone app can do.

The preset `base` is a small everyday selection with background removal and LED checks (9 tools, about 5.4k plus 1.0k): `camera_list`, `camera_info`, `camera_capture`, `camera_preview`, `camera_analyze`, `camera_set_focus`, `camera_set_exposure`, `camera_probe`, `camera_cutout`. `base,camera_wait` adds one tool; `base,-camera_probe` removes one.

`camera_capture` still takes `zoom_ratio`, `torch` and `flash_mode` per shot. The segmenter model must already be enabled on the phone, because `camera_ml` is not loaded.

The published input schemas are compacted. Optional parameters are listed as their plain type, without `anyOf: [..., null]`, `default: null` or `title`, which cuts about a third of the tokens. The server still accepts `null` for them. Tool descriptions are published without docstring indentation, which Python versions before 3.13 would otherwise keep.

## Device tools

### `camera_list`
Connected agents, online/stale status, app version, state, active camera, camera ids with facing, controls of the active camera, active stream, battery and thermal status.

### `camera_info`
Input: `device_id`
Full capabilities: per-camera zoom range, exposure range, flash, autofocus,
manual focus, focal lengths, max JPEG size, `features`, `ml` tier/ready models,
and live-frame availability; plus stream, queue, health, clock offset, pending
command count and last_seen.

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
- `grid` (`"auto"`, `"true"`, or `"COLSxROWS"`): label the returned image; `"false"` or `""` turns it off
- `crop_cell` (for example `"C4"` or `"C4:E6"`): phone-side crop using the named grid cells
- `focus_x`, `focus_y` (0..1, upright, same coords as `crop_*`): focus and meter on this point before the shot, then hold it (needs `focus_point` on the camera used: the `camera_id` camera when given, else the active one)
- `save_to` (optional `.jpg`/`.jpeg` path, or `.png` for a transparent targeted isolate), `overwrite` (default false)
- `view` (optional saved view name): apply its camera settings and crop before capture
- `keep` (default false): cache the full-resolution phone JPEG and return a smaller display copy plus `capture_id`; `save_to` writes the unresized JPEG (after any requested face blur) when `keep=true`
- `privacy_blur` (optional, default off): pixelate detected faces before the image leaves the phone; enable the `faces` model first, or set always-on blur with `camera_ml`
- `target` (default false): crop to the selected tracked target; `target_margin` adds a margin of its size (default 0.15, phone clamps to 0–2)
- `isolate` (default false): with `target=true`, cut the target out using the `segmenter` model; the default transparent result is PNG when the gateway supports blobs
- `focus_on_crop` (default false): run one AF + AE scan at the crop centre (frame centre without a crop) before the shot, then put the previous focus mode back; skipped when `focus_x/y` is given or the camera cannot focus at a point
- `ensure_sharp` (default false): focus on the crop first (unless you set the focus with `focus_x/y`, a held focus point or manual focus), then shoot until two stills agree on the focus measure (at most 3) and keep the sharpest. Disagreeing shots mean vibration or motion, and the result says so. Stills are compared only with stills: a live video frame is much noisier in dim light, and noise reads as detail
- `stack` (1–8, default 1): take that many stills, drop blurred ones, align the rest to the sharpest (translation only), drop frames where the scene moved, and average them. Noise falls by about the square root of the frame count; useful for small print and markings in poor light; combine with `focus_on_crop`. Static scene on a rig or stand only; about 0.5–1 s per still; stacking works at the output size and at most 6 megapixels (crop tighter for full detail). No generative upscaling.

The three clarity options need a phone app that reports the `clarity` feature; otherwise the call returns `UNSUPPORTED_CONTROL`. The result text summarises what the phone did (focus, sharpness scores, frames used and dropped).

Recommended framing workflow: `camera_preview` → pick ROI → `camera_capture(crop_*=..., max_dimension=1600)` (optionally with `zoom_ratio`).

Returns a text line with size, camera id and timing, plus the image.

### One shutter, many zooms

Use `camera_capture(device_id="phone-1", keep=true, grid="8x6")` once. The phone sends one full-resolution upright JPEG to the gateway; the MCP result shows a display copy (1600 px long edge by default) and reports a `capture_id` and full image dimensions. Then call `camera_zoom(capture_id="cap-…", crop_cell="C4", grid="8x6")` for a close-up. Repeat with other cells or normalized crop coordinates to inspect the same instant without another shutter, focus or exposure change. Use `tiles="2x2"` to read a whole board as separately sized A1, B1, A2 and B2 images.

Kept JPEGs live in gateway memory for up to five minutes. The cache holds at most three captures per device and 80 MiB overall, evicting least recently used captures when full. An evicted or expired ID returns `INVALID_ARGUMENT`. Keep the initial capture uncropped if later zooms need access to the whole frame; any `crop_*` or `crop_cell` on `camera_capture` is still applied on the phone before caching.

`keep=true` uses the regular still-capture path. With `target=true`, the tool sends a target-specific phone command; its `keep`, `camera_id`, `width`, `height`, `zoom_ratio`, `focus_*`, `view`, `crop_*`, `crop_cell` and `preset` inputs are not applied. Select a target first with `camera_target_set` and omit those inputs on a target capture.

### `camera_zoom`

Inputs: `capture_id` (required), optional `crop_x`, `crop_y`, `crop_w`, `crop_h` (all four together, normalized to the cached upright JPEG), `crop_cell` with `grid` (default `8x6`; a cell is selected inside an explicit crop), `tiles` (`COLSxROWS`, up to `4x4`), `max_dimension` (default 1600, per returned image or tile), `jpeg_quality` (1–100, default 90), `save_to`, `overwrite` (default false), and `save_original` (default false).

The gateway crops at source pixel density, then downsizes only if the crop exceeds `max_dimension`. A quarter-width, quarter-height crop of a 4000 px JPEG is 1000 px wide. The result includes the zoom dimensions, source dimensions, crop box, and timing. `tiles` returns one image per tile, each preceded by its label and normalized box. With `save_to`, the selected zoomed region is saved; when `tiles` is set, the selected whole region is saved. `save_original=true` instead saves the untouched cached JPEG. Saving uses the same path and overwrite rules as other image tools.

### `camera_preview`
Inputs: `device_id`, `max_dimension` (160–1280, default 640), `jpeg_quality` (default 70), optional `crop_x`, `crop_y`, `crop_w`, `crop_h` (0..1, upright ROI cropped on the phone), `grid`, `crop_cell`, `view` (saved setup and crop), `privacy_blur` (default off), `target` (default false), `target_margin` (default 0.15 when targeted; phone clamps to 0–2), `save_to`, `overwrite` (default false).

Fast low-resolution frame. Sources, in order:
1. the newest frame of an active stream if it is under 2 s old (no phone round trip),
2. a frame from the phone's live analysis stream (no shutter sequence, typically 100–300 ms on the phone),
3. a small still capture, for older app versions or cameras without live frames.

The text line reports `source=stream|preview_frame|capture`.
An explicit `privacy_blur=true` skips the gateway's stream cache and asks the phone for a blurred frame.
With `target=true`, the tool requests a fresh `preview_frame` cropped to the tracked target; it does not use the stream cache, saved view or explicit crop.

### Grid and `crop_cell`

Call `camera_preview(grid="auto")` or `camera_capture(grid="auto")`, read the labels on the returned image, then use the exact `grid=COLSxROWS` value in its first text line, for example `camera_capture(crop_cell="C4", grid="8x6", max_dimension=1600)`. The grid is drawn only on the returned image; `save_to` and the archive keep the original JPEG.

Columns run `A` through at most `Z` from left to right; rows start at `1` at the top. A cell such as `C4` selects one rectangle; `C4:E6` includes both corners and every cell between them. Corner order and letter case do not matter. Explicit grids allow 2–26 columns and 2–40 rows. `"auto"` uses 8 columns and picks rows from the returned image's aspect ratio; pass the reported dimensions for later `crop_cell` calls. Without `grid`, `crop_cell` uses `8x6`. When all four `crop_x/y/w/h` values are supplied, the selected cell is inside that base crop. The resulting ROI is cropped on the phone before upload.

## Bench tools

These tools sample the phone's live analysis feed. They need the corresponding feature in `camera_info` and a camera that can deliver live frames.

### `camera_probe`

Measure 1–8 small LED or indicator regions without transferring images. Inputs: `device_id`, required `regions` (each `{ "id": "led", "x": 0.1, "y": 0.2, "w": 0.05, "h": 0.05 }` in upright 0–1 coordinates, or `{ "id": "led", "cell": "C4" }`), optional `grid` (default `8x6` for cells), `duration_s` (default 5, clamped to 0.5–30), `min_contrast` (phone default 20, clamped to 2–200), `series` (default false). Missing `id` becomes `roi1`, `roi2`, etc. Each cell may also specify its own `grid`.

Returns frames, elapsed time, measured sampling rate and each region's state (`blinking`, `steady`, `turned_on`, `turned_off`, `changing`, or `no_data`), colour, brightness, frequency, duty, edge timing and warnings. `series=true` adds a downsampled time/brightness series per region. The feed is typically around 30 fps; blink rates up to about 12 Hz can be measured, while fast PWM may appear steady. A short manual exposure helps retain LED colour.

### `camera_burst`

Return one JPEG contact sheet of live frames, numbered and timed. Inputs: `device_id`; `frames` (default 8, clamped to 2–24), `fps` (default 5, clamped to 0.5–15), `max_dimension` (whole sheet long edge, default 1600, clamped to 320–2048), `jpeg_quality` (default 80, clamped to 1–100), optional `crop_x/y/w/h` (all four), `crop_cell` with `grid` (default `8x6`), `privacy_blur` (default off), `target` (default false), `save_to` and `overwrite` (default false). With `target=true`, the frame crop follows the tracked target while the burst runs. The result includes actual frame times, rate and sheet layout.

### `camera_wait`

Watch a region until a condition is met, then return measurements and usually a before/after JPEG sheet. Inputs: `device_id`; `mode` (default `change`), optional `x/y/w/h` (all four, upright 0–1) or `crop_cell` with `grid` (default `8x6`), `threshold`, `stable_s` (default 1, clamped to 0.2–30), `timeout_s` (default 20, clamped to 1–60), `include_image` (default true), `max_dimension` (default 1280, clamped to 320–2048), `gesture` (default `Thumb_Up`), `privacy_blur` (default off), `target` (default false), `save_to` and `overwrite` (default false). `threshold` is clamped to 0.001–1; the phone defaults to 0.02 for `change` and 0.01 for `stable`.

| Mode | Condition and result |
|------|----------------------|
| `change` | Region differs from its first frame; global brightness drift is ignored. Returns `reason` (`changed`, `timeout`, or `camera_moving`), `changed_fraction` and a full-frame `changed_box` when available. |
| `stable` | Motion stays below the threshold for `stable_s`. Returns `reason` (`stable`, `timeout`, or `camera_moving`). |
| `hands_clear` | No hand visible for `stable_s`; requires the enabled `gestures` model. |
| `gesture` | A hand shows `gesture` (`Thumb_Up`, `Open_Palm`, `Pointing_Up`, `Victory`, `Closed_Fist`, `Thumb_Down`, or `ILoveYou`); requires `gestures`. |
| `pointing` | A pointing index finger holds still; returns normalized fingertip `point`; requires `gestures`. |

The hand modes return `reason`, `elapsed_ms`, `checks` and `hands`, plus `point` for pointing. Their image is the last frame, not a before/after sheet, and the phone caps its long edge at 1600. The MCP default `stable_s=1` is sent even in hand modes. For pixel modes, `target=true` watches the target's current region. Hand modes ignore `x/y/w/h`, `crop_cell` and the target region; they watch the whole frame. `include_image=false` returns text only. Other queued camera calls wait until this call ends, so start the outside action that should cause a change just before or alongside the wait.

## Saved views

Set the lens, zoom, focus point or distance, exposure and torch for a spot on your bench. Then call `camera_view_save(device_id="phone-1", name="mcu_pins", note="MCU header", crop_cell="C4")` to store those settings, a crop and a small grayscale reference image. Names are case-insensitive, start with a letter or digit, and use up to 40 characters from `a-z`, `0-9`, `_` and `-`. Saving requires a phone app that reports `settings` in `camera_status`.

Later, call `camera_capture(device_id="phone-1", view="mcu_pins")`, `camera_preview(..., view="mcu_pins")`, or `camera_analyze(..., view="mcu_pins")`. The server applies changed settings, reapplying the saved setup after a camera switch, then uses the view's crop. A call's explicit `crop_*` replaces the view crop; `crop_cell` selects a cell inside the view crop (or inside an explicit crop). Use `camera_view_apply` to set up the camera without taking an image. Use `camera_view_list` to inspect saved settings and `camera_view_delete` to remove a view.

When an image covers the full view crop, the first text line reports `view mcu_pins match 0.93`. A score below 0.6 adds a `WARNING`: the rig may have moved or the scene may have changed. Check the framing. If the rig was deliberately moved and re-aimed, call `camera_view_save(device_id="phone-1", name="mcu_pins", refresh=true)` to replace only its reference. `camera_analyze` can report a match only when the backend returns a JPEG.

Views live in `~/.android-camera-mcp/views`, one JSON file per device. Set `ANDROID_CAMERA_MCP_VIEWS_DIR` to use another directory.

| Tool | Inputs | Result |
|------|--------|--------|
| `camera_view_save` | `device_id`, `name`, optional `note`, `crop_x/y/w/h`, `crop_cell`, `grid`, `refresh` | Saves settings, crop and reference; `refresh=true` replaces only the reference |
| `camera_view_list` | `device_id` | Names, notes, camera, zoom, focus, exposure, crop and save time |
| `camera_view_apply` | `device_id`, `name` | Applies saved camera settings without an image |
| `camera_view_delete` | `device_id`, `name` | Removes one saved view |

## Analysis tools

### `camera_analyze`
On-device OCR + barcodes + exposure/focus stats (ML Kit, offline).

Inputs: `device_id`, `max_dimension` (default 1280), `still` (default false =
live frame), `include_image` (default false), `ocr` / `barcodes` / `stats`
(default true), optional `crop_*`, `crop_cell` (uses `8x6`), `view` (saved setup and crop), `save_to` (optional JPEG path),
`overwrite` (default false), `detect` (optional list: `hands`, `faces`, `objects`), `privacy_blur` (default off), `target` (default false).

Returns text with:
- concatenated OCR text and per-block boxes (`x,y,w,h` for `camera_capture` crop)
- barcodes with format and boxes
- `stats.exposure` (`dark|ok|bright`) and `stats.focus` (`blurry|soft|sharp`) plus hints
- a compact JSON blob for programmatic use

The optional detectors use enabled models from `camera_ml`: `hands` uses `gestures`, `faces` uses `faces`, and `objects` uses `objects`. Detection boxes are relative to the analyzed image; `box_space` is `full_frame` or `within_crop`. `privacy_blur=true` pixelates faces in an included JPEG and requires the `faces` model. With `target=true`, the phone analyzes a crop around the tracked target. The target path uses a fresh phone command and does not apply `view` or explicit `crop_*`/`crop_cell`.

Prefer this over `camera_capture` when you need a meter reading, label, or QR
code — it avoids transferring a large image.

## On-device AI

Models are optional, off by default and downloaded to the phone on demand. `camera_info` reports a compact `ml` capability summary; `camera_ml(action="status")` reports the device tier, model states and measured backend speeds. The tier recommends models; it does not prevent a user from enabling a model on a lower-tier phone. OCR and barcodes in `camera_analyze` do not need these downloadable models.

### `camera_ml`

Inputs: `device_id`, `action` (default `status`), `model` (required except for `status` and `blur_faces`), `enabled` (for `blur_faces`, default true). Model ids are `gestures`, `faces`, `segmenter`, `objects`.

| Action | Effect |
|--------|--------|
| `status` | Return tier (`basic`, `standard`, `high`), device data, `always_blur_faces`, and each model's `enabled`, `state`, `recommended` and saved benchmark. |
| `enable` | Download a missing model after URL/size/SHA-256 verification, enable it, and try a GPU/NPU/CPU benchmark if none was saved. The first call may take 10–60 s. |
| `disable` | Turn a model off and unload models. |
| `download` | Download and verify a model without enabling it. |
| `benchmark` | Measure supported GPU/NPU/CPU backends for an already downloaded model and save the fastest result. |
| `delete` | Remove the local model and its enabled/benchmark state. |
| `blur_faces` | Set `always_blur_faces` with `enabled=true` or `false`; enabling requires the `faces` model. |

When `always_blur_faces` is enabled, the phone blurs command image replies before sending them; a requested blur that cannot run fails rather than sending an unblurred reply. Stream frames and MP4 clips cannot be face-blurred: the phone rejects *new* streams or clips with `PRIVACY_BLUR` while always-on blur is active. Enabling always-on blur stops a running stream (the reply says so). For previews, pass `privacy_blur=true` to bypass the gateway's cached stream frame. Use `camera_burst` for blurred motion frames.

### `camera_cutout`

Select exactly one object with `x`+`y` (upright 0–1 point), `cell` (its center), `box` (`{x,y,w,h}`), `box_cell`, `label` (detected COCO class), `from_pointing=true`, or `target=true` (the tracked object). `cell` and `box_cell` use `grid` (default `8x6`). A point or box needs the enabled `segmenter` model; `label` also needs `objects`; `from_pointing` also needs `gestures` and waits for the hand to leave. `target=true` needs an active target.

Other inputs: `background` (`transparent`, `white`, `black`, `blur`, `dim`; default transparent with blob-capable gateway, otherwise white), `tight` (default true, crop around the object with a small margin), optional `crop_x/y/w/h` (all four, capture only this ROI), `max_dimension` (default 2048; `0` means native resolution, positive values clamped to 320–8192), `feather_px` (default 1, clamped to 0–20), `refine` (default true), `still` (default true; false uses a live frame), `privacy_blur` (default off), `save_to`, `overwrite` (default false).

The phone segments a smaller copy and renders the selected region from the full-resolution still when `still=true`. Output is capped at 8 million pixels. Transparent output is PNG and needs `.png` for `save_to`; all other backgrounds produce JPEG and need `.jpg` or `.jpeg`. An older gateway substitutes a white JPEG for transparent output and reports a note. The result reports `object_box` (and `object_box_frame` when cropped), `area_fraction`, source size, selection and processing times. Thin wires and transparent objects may segment poorly; use a box or a plain crop when needed.

## Tracking one target

### `camera_target_set`

Select one object and follow it in the live feed. Inputs: `device_id`; exactly one of `box` (`{x,y,w,h}`), `box_cell`, `x`+`y`, `cell`, `label`, or `from_pointing=true`; optional `grid` (default `8x6`), `follow_focus` (default true), `resegment` (default true), `include_image` (default true). Coordinates are upright 0–1. A box works without a downloadable model. Point/cell needs `segmenter`; label needs `objects`; pointing needs `gestures` and `segmenter`. `resegment` refreshes the outline only when `segmenter` is enabled. The response includes a JPEG with the selected box when `include_image=true`.

### `camera_target_status`

`camera_target_status(device_id, include_image=false)` reports `active`, `state` (`ok`, `weak`, `lost`, or `none`), score, normalized box/center, velocity in frame widths/heights per second, tracking rate, recent trajectory and focus/resegmentation settings. `include_image=true` adds an outlined JPEG. A lost target is searched for again; select it again if needed.

### `camera_target_clear`

`camera_target_clear(device_id)` stops tracking and returns `Target cleared.`

After selection, `target=true` works on `camera_capture`, `camera_preview`, `camera_analyze`, `camera_burst`, `camera_wait`, `camera_cutout`, and `camera_clip`. Capture, preview and analyze crop to the current target. Burst and clip follow it while recording and override an explicit crop. Pixel-based wait uses its region. `camera_capture(target=true, isolate=true)` runs the cut-out path and needs `segmenter`. `target_margin` is exposed by capture and preview (default 0.15 times the target's width/height; phone clamps to 0–2). Calls return `TARGET_NONE` before a target is selected and `TARGET_LOST` when it cannot be located.

## Streaming tools

Streaming is temporary and opt-in.

### `camera_stream_start`
Inputs: `device_id`, `fps` (0.2–5, default 1), `max_dimension` (160–1280, default 640), `jpeg_quality` (default 70), `duration_s` (5–300, default 60), `idle_timeout_s` (5–120, default 30).

The stream stops by itself after `duration_s`, when no `camera_stream_frame` call arrived for `idle_timeout_s`, when the phone gets too hot (`THERMAL_LIMIT`), or when the phone disconnects.

### `camera_stream_frame`
Inputs: `device_id`, `after_sequence` (optional), `wait_s` (default 5, max 30), `grid`, `save_to` (optional JPEG path), `overwrite` (default false).

Returns the newest frame. With `after_sequence`, waits for a frame newer than that sequence (pass the `sequence` of the last frame you saw). Returns `REQUEST_TIMEOUT` if no newer frame arrived in `wait_s`, `STREAM_NOT_ACTIVE` (with the stop reason) if the stream ended.

### `camera_stream_stop`
Input: `device_id`. Idempotent.

## Short clips

### `camera_clip`

Record an H.264 MP4 on the phone and return a JPEG keyframe sheet plus `clip_id`. Inputs: `device_id`; `seconds` (default 3, clamped to 0.5–15), `fps` (default 30, clamped to 5–30), `max_dimension` (video long edge, default 1280, clamped to 320–1920), `keyframes` (default 8, clamped to 2–16), optional `crop_x/y/w/h` (all four), `crop_cell` with `grid` (default `8x6`), `target` (default false), `save_to`, `overwrite` (default false). The sheet labels each keyframe with its time in milliseconds. The reply reports actual frame count, duration, fps, video dimensions, byte count and keyframe times.

`save_to="clips/servo.mp4"` fetches the MP4 with `clip_get` and saves it for a human; the MP4 never enters model context. Without `save_to`, only the keyframe JPEG is fetched. The phone keeps its last three clips. A clip over 19 MiB cannot be fetched with `clip_get`; record a shorter or smaller clip. An older gateway can return the keyframe sheet but cannot transfer the MP4. Always-on face blur blocks clips with `PRIVACY_BLUR`.

### `camera_clip_frames`

Inputs: `device_id`, `clip_id`, required `at_ms` (1–16 times in milliseconds from clip start; negative values become 0), `max_dimension` (default 960, clamped to 160–1920 per extracted frame). Returns one JPEG frame or a labelled JPEG sheet for several times; a multi-frame sheet uses at least 1280 for its long-edge limit. An unknown or expired `clip_id` returns `INVALID_ARGUMENT`.

## Saving images and clips

Set `save_to="docs/wiring/step3.jpg"` on an image tool that accepts it to keep its returned
image, or `save_to="clips/servo.mp4"` on `camera_clip` to keep the video. The
MCP server writes relative paths under its working directory (usually the
agent's project), creates parent directories, and reports the saved path in the
first text line. JPEG requires `.jpg` or `.jpeg`, transparent cut-out PNG
requires `.png`, and video requires `.mp4`. Paths escaping the
working directory are rejected unless they are inside a directory listed in
`ANDROID_CAMERA_MCP_SAVE_DIRS` (separate multiple directories with your OS path
separator). Existing files are preserved unless `overwrite=true`. A save error
is reported in the text result; any image in the tool result is still returned. For
`camera_analyze`, use `include_image=true` if the backend does not provide an
image with its text result.

For an automatic local archive, start the stdio server with `mcp --archive`
(default `~/.android-camera-mcp/captures`) or `mcp --archive DIR`. You can also
set `ANDROID_CAMERA_MCP_ARCHIVE=1` or `true` for the default directory, or set
it to a directory path. A CLI value takes precedence. The archive records
images from capture, preview, analyze (when included), stream frame, zoom,
burst, wait and cut-out calls. It also records a fetched MP4 when `camera_clip`
uses `save_to`. Clip keyframe sheets and target selection/status images are not
archived. Each date directory has an `index.jsonl` with one record per payload.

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

### Old phone apps

The MCP server reads `capabilities.features` before using `probe`, `burst`, `wait_change`, `ml`, `cutout`, `target_set/status/clear` and `clip`. It also checks `target=true` and `privacy_blur` on capture, preview and analyze, and `clarity` before `focus_on_crop`, `ensure_sharp` or `stack`. When a required feature is absent, these calls return `UNSUPPORTED_CONTROL` with an update hint instead of sending a request an old app might ignore. Check `camera_info` after updating the phone app. An offline device still reports its normal connectivity error.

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
- `ML_NOT_ENABLED` – enable the needed `gestures`, `faces`, `segmenter`, or `objects` model with `camera_ml`
- `ML_FAILED` – model inference, loading, or segmentation failed; try another selection or inspect `camera_ml(action="status")`
- `TARGET_NONE` / `TARGET_LOST` – select a target, or check/reselect one that tracking lost
- `PRIVACY_BLUR` – stream or clip cannot meet the always-on face-blur setting
- `IMAGE_ERROR` – server-side grid overlay could not decode the image
- `GATEWAY_ERROR` – local gateway call failed; inspect the daemon logs
