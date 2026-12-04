# Device Protocol (v1)

## Transport

- TCP, initiated by Android.
- Persistent connection.
- All messages use explicit framing.
- Control messages are UTF-8 JSON.
- Image data is binary JPEG.
- TCP reads may split or combine frames; decoders buffer until a complete frame is available.

## Frame envelope

```text
+----------------------+-----------------------------+
| 4-byte unsigned len  | len bytes payload            |
| network byte order   |                              |
+----------------------+-----------------------------+
```

The payload begins with a 1-byte message kind:

- `0x01`: UTF-8 JSON control message.
- `0x02`: binary JPEG payload.

Maximum frame size is 20 MiB. A length of 0, a length above the maximum, or an
unknown kind byte means the stream is out of sync. The receiver closes the
connection; Android then reconnects with a clean stream.

## Registration

```json
{
  "type": "register",
  "protocol_version": 1,
  "device_id": "android-<ANDROID_ID>",
  "device_name": "Pixel 8",
  "app_version": "0.2.0",
  "platform": "android",
  "capabilities": {
    "camera_ids": ["0", "1"],
    "active_camera_id": "0",
    "image_formats": ["jpeg"],
    "controls": ["zoom", "torch", "flash", "autofocus", "manual_focus", "exposure"],
    "zoom_range": {"min": 0.6, "max": 10.0},
    "exposure_compensation_range": {"min": -12, "max": 12, "step_ev": 0.1667},
    "max_jpeg_width": 4080,
    "max_jpeg_height": 3072,
    "cameras": [
      {
        "id": "0",
        "facing": "back",
        "controls": ["zoom", "torch", "flash", "autofocus", "manual_focus", "exposure"],
        "flash": true,
        "zoom_range": {"min": 0.6, "max": 10.0},
        "exposure_compensation_range": {"min": -12, "max": 12, "step_ev": 0.1667},
        "autofocus": true,
        "manual_focus": true,
        "focal_lengths_mm": [6.9],
        "max_jpeg_width": 4080,
        "max_jpeg_height": 3072
      }
    ]
  }
}
```

- `cameras` lists every camera CameraX can open; each id can be passed to `select_camera`.
- The top-level `controls`, `zoom_range`, `exposure_compensation_range` and
  `max_jpeg_*` describe the **active** camera only.
- Re-registering on the same connection updates the entry. Registering the same
  `device_id` on a new connection replaces and closes the old connection.

The gateway acknowledges with:

```json
{"type": "response", "request_id": "register", "success": true, "data": {"message": "registered"}}
```

## Capabilities update

Sent by Android after the active camera changes (`select_camera`, or `capture` with a different `camera_id`):

```json
{"type": "capabilities", "device_id": "android-…", "camera_id": "1", "capabilities": { … same shape as in register … }}
```

## Heartbeat

Android sends every 10 s:

```json
{
  "type": "heartbeat",
  "device_id": "android-…",
  "timestamp_ms": 1764460800000,
  "state": "idle",
  "health": {"battery_pct": 87, "charging": true, "battery_temp_c": 31.5,
             "thermal": "none", "thermal_level": 0, "power_save": false}
}
```

`state` (idle / capturing / streaming) and `health` are optional (app 0.3.0+).
The gateway stores them and shows them in `camera_list` / `camera_info`.

The gateway answers each one:

```json
{"type": "heartbeat_ack", "timestamp_ms": 1764460800000}
```

- Android closes and reconnects if it receives nothing for 35 s (except while it
  is still uploading a large frame, up to 120 s).
- The gateway closes a connection that sends nothing for 45 s.

## Command

```json
{
  "type": "command",
  "request_id": "req-3f2a9c1b7d4e",
  "action": "capture",
  "params": {
    "camera_id": "0",
    "quality": 90,
    "max_dimension": 1600
  },
  "timeout_ms": 45000
}
```

`timeout_ms` is how long the gateway waits for the reply. The phone runs the
command under that deadline (clamped to 1–120 s, default 30 s) and answers
`REQUEST_TIMEOUT` if it is exceeded, so a stuck camera call never blocks the
commands behind it.

### Gateway queue

The gateway sends at most one command per device at a time, in arrival order.
`get_status` and `stream_stop` skip the queue. A capture that arrives within
the capture interval (default 1.5 s) of the previous one, or within 1 s of a
failed command, waits for the remainder instead of failing. More than 4
waiting commands, or a wait longer than the command's timeout, returns
`RATE_LIMITED`.

### Actions

| Action | Params | Response data |
|---|---|---|
| `get_status` | – | `state`, `device_id`, `camera_id`, `app_version`, `uptime_s`, `commands_handled`, `preview_frames`, `health`, `stream`, `settings` (see below) |
| `capture` | `quality` 1–100, `max_dimension`, `width`, `height`, `camera_id`, `zoom_ratio`, `torch`, `flash_mode`, `focus_mode`, `exposure_compensation`, `focus_x` + `focus_y` (0..1 upright point to focus and meter on first; needs `focus_point`) (all optional) | `mime_type`, `width`, `height`, `camera_id`, `bytes`, `payload_follows: true` |
| `preview_frame` | `max_dimension` 160–1280 (default 640), `quality` (default 70) | same as `capture`; frame comes from the live analysis stream (no shutter sequence) |
| `stream_start` | `fps` 0.2–5, `max_dimension` 160–1280, `quality`, `duration_s` 5–300 | `stream_id`, `fps`, `max_dimension`, `duration_s` |
| `stream_stop` | `stream_id` (optional) | `stopped` (false if nothing was streaming) |
| `set_zoom` | `zoom_ratio` (required) | `zoom_ratio` applied after clamping |
| `set_torch` | `enabled` | `enabled` |
| `set_flash` | `mode`: off / auto / on | `mode` |
| `set_focus` | `mode`: continuous / auto / manual, `distance` 0.0 (infinity) – 1.0 (closest) for manual, `x` + `y` (0..1 upright point, auto only; needs `focus_point`) | `mode`, plus `focused` (auto), `point` + `held: true` (auto at a point) or `distance`, `diopters` (manual) |
| `set_exposure` | `exposure_compensation` (EV steps, 0 = neutral). Optional: `mode` auto / manual, `iso`, `exposure_time_ns` (manual; needs `manual_exposure`), `ae_lock`, `awb_lock` (bool), `antibanding` off / 50hz / 60hz / auto | EV only: `exposure_compensation` applied after clamping. With any optional field: `mode`, `exposure_compensation`, `iso`, `exposure_time_ns`, `shutter` (manual), `ae_lock`, `awb_lock`, `antibanding` |
| `select_camera` | `camera_id` (required) | `camera_id`, `capabilities` |

Capture sizing: `max_dimension`, `width` and `height` are upper bounds. The
image keeps its aspect ratio and is never upscaled. Pixels are rotated upright
on the phone, so the JPEG does not rely on an EXIF orientation tag. `quality`
applies when the image is re-encoded (resized or rotated); an untouched sensor
JPEG is sent as-is.

A control the active camera does not support returns `UNSUPPORTED_CONTROL`.

### Exposure and focus point (app 0.6.0+)

- Controls `manual_exposure`, `ae_lock`, `awb_lock`, `antibanding` and
  `focus_point` appear in a camera's `controls` only when its Camera2
  characteristics support them. Per camera, `iso_range` and
  `exposure_time_range_ns` (manual exposure), `antibanding_modes`, `ae_lock`,
  `awb_lock` and `focus_point` are reported too.
- `set_exposure` with `iso` and/or `exposure_time_ns` switches to manual
  exposure; a value that is not given keeps the current manual value or the
  last value auto exposure used. Values are clamped to the reported ranges.
  `mode: "auto"` returns to auto exposure. Fields that are not sent keep
  their current value. A `set_exposure` with only `exposure_compensation` (or
  nothing) behaves as before.
- `set_focus` / `capture` with a point run one AF + AE scan at that point and
  hold it (no auto-cancel) until the next `set_focus`.
- Manual focus, manual exposure, locks and anti-banding are applied together,
  so changing one keeps the others. They reset when another camera is
  selected and are restored when the same camera is reopened after an error.
- Older apps ignore these fields, so the MCP server only sends them when the
  active camera lists the matching control.

`get_status.settings`:

```json
{
  "camera_id": "0", "zoom_ratio": 1.0, "torch": false, "flash_mode": "off",
  "focus": {"mode": "auto", "point": {"x": 0.4, "y": 0.6}},
  "exposure": {"mode": "manual", "exposure_compensation": 0, "iso": 100,
               "exposure_time_ns": 2000000, "shutter": "1/500 s",
               "ae_lock": false, "awb_lock": true, "antibanding": "50hz"},
  "measured": {"iso": 100, "exposure_time_ns": 2000000, "shutter": "1/500 s",
               "focus_diopters": 7.9, "ae_state": "inactive", "af_state": "focused_locked"}
}
```

`measured` is what the sensor reported for the latest frame, so in auto mode it
shows the ISO and shutter time auto exposure picked.
`preview_frame` and `stream_start` return `UNSUPPORTED_CONTROL` when the
active camera cannot run stills and live frames together; the gateway then
falls back to a small `capture` for previews.

Every successful response from app 0.3.0+ carries `timing_ms`:

```json
"timing_ms": {"queue": 0, "capture": 820, "encode": 140, "total": 975}
```

`queue` is the wait for the phone's camera lock, `capture` the camera time,
`encode` resize/rotate/JPEG time, `total` from command receipt to reply. The
gateway adds its own `queue_ms`, `transfer_ms` and `total_ms`, logs one line
per command and passes the numbers to the MCP tool result.

### Feature flags

`capabilities.features` (app 0.3.0+) lists optional protocol features:
`timeout_ms`, `health`, `timing`, and `preview_frame` + `stream` when the
active camera delivers live frames. The gateway only sends `preview_frame`
to devices that advertise it.

## Response

```json
{
  "type": "response",
  "request_id": "req-3f2a9c1b7d4e",
  "success": true,
  "data": {
    "mime_type": "image/jpeg",
    "width": 1600,
    "height": 1200,
    "camera_id": "0",
    "payload_follows": true
  }
}
```

When `payload_follows` is true, the **next frame on the same connection** is
the JPEG. Android writes both frames under one lock, so no other frame can sit
between them. The gateway completes the request only when the JPEG has arrived;
a JPEG that arrives after its request timed out is discarded and never attached
to a later request.

## Error response

```json
{
  "type": "response",
  "request_id": "req-3f2a9c1b7d4e",
  "success": false,
  "error": {"code": "CAMERA_BUSY", "message": "Camera is currently processing another request"}
}
```

Error codes:
- `CAMERA_PERMISSION_DENIED`
- `CAMERA_UNAVAILABLE`
- `CAMERA_BUSY`
- `UNSUPPORTED_CONTROL`
- `INVALID_ARGUMENT`
- `CAPTURE_FAILED`
- `UNKNOWN_ACTION`
- `INTERNAL_ERROR`
- `REQUEST_TIMEOUT` (phone gave up under `timeout_ms`)
- `THERMAL_LIMIT` (streaming refused: phone too hot)

Gateway-side codes returned to MCP: `REQUEST_TIMEOUT`, `RATE_LIMITED`,
`DEVICE_OFFLINE`, `DEVICE_DISCONNECTED`, `STREAM_NOT_ACTIVE`.

## Streaming

After a successful `stream_start`, the phone pushes frames on its own:

```json
{"type": "stream_frame", "stream_id": "st-1a2b3c4d", "sequence": 12,
 "timestamp_ms": 1764460800000, "width": 640, "height": 480, "camera_id": "0",
 "encode_ms": 18, "dropped": 3, "payload_follows": true}
```

followed by the JPEG frame, written under the same lock as command replies.

- The phone encodes at most one frame per `1/fps` and drops frames while the
  previous one is still being written (`dropped` counts them).
- The gateway keeps only the newest frame per device; slow consumers never
  grow memory.
- The phone stops after `duration_s`, at thermal status SEVERE or above, or
  when the connection drops, and then sends:

```json
{"type": "stream_stopped", "stream_id": "st-1a2b3c4d", "reason": "duration_elapsed", "frames_sent": 60}
```

- The gateway also stops the stream (sends `stream_stop`) when no client asked
  for a frame for `idle_timeout_s` (default 30 s), or 5 s after `duration_s`.

## Protocol requirements

- Every command has a unique request ID; every response echoes it.
- Responses and JPEG payloads are only accepted from the connection the command was sent on.
- Validate action names and parameter ranges on Android and gateway.
- Do not trust device-supplied dimensions or payload lengths without validation.
- No authentication: run only on a trusted LAN.


## Log upload

While registered, the phone periodically uploads unsynced SQLite log rows:

```json
{
  "type": "logs",
  "device_id": "android-…",
  "entries": [
    {
      "id": 1234,
      "ts": 1764460800000,
      "level": 4,
      "tag": "Agent",
      "message": "Registered as android-…",
      "stack": null,
      "request_id": null,
      "session": "a1b2c3d4",
      "thread": "main"
    }
  ]
}
```

The gateway appends accepted rows to
`~/.android-camera-mcp/device-logs/<device_id>/logs.jsonl` and replies:

```json
{"type": "logs_ack", "ids": [1234, 1235]}
```

The phone then marks those ids as `synced = 1`. Batches are limited (~200
rows). Upload is best-effort and never blocks camera commands.

## Capture presets

`capture` accepts an optional `preset` string. The phone applies preset
defaults first; any explicit param in the same command overrides them.

| Preset | Effect (defaults) |
|--------|-------------------|
| `general` | quality 90, max_dimension 1600, continuous AF, flash off |
| `document` | quality 95, max_dimension 2048, continuous AF, flash/torch off, mild +EV |
| `macro` | quality 92, continuous AF, torch off |
| `low_light` | quality 92, max_dimension 1280, torch on, +EV |

Unknown presets are ignored. The response `data` may include the applied
`preset` name. Capabilities advertise `features: ["capture_presets", …]` and
`capture_presets: ["general","document","macro","low_light"]`.


## On-device crop (ROI)

`capture` and `preview_frame` accept an optional normalized crop in **upright**
image coordinates (the same orientation the AI sees in the returned JPEG):

```json
{
  "action": "capture",
  "params": {
    "quality": 90,
    "max_dimension": 1600,
    "zoom_ratio": 2.0,
    "crop_x": 0.25,
    "crop_y": 0.25,
    "crop_w": 0.5,
    "crop_h": 0.5
  }
}
```

- Values are fractions of the full upright frame (0..1).
- Crop is applied **on the phone** after capture/rotate and **before** JPEG
  encode and transfer, so only the region crosses the network.
- When crop is set, `max_dimension` applies to the **cropped** region (not the
  full sensor), which lets the AI pull detail from a ROI without a multi‑MB
  full-frame download.
- `zoom_ratio` (optical/digital) changes the FOV first; crop further selects
  within that FOV.
- Response `data.crop` echoes the applied rectangle when present.
- Capabilities advertise `features: ["crop", ...]`.


## On-device analyze

Action `analyze` runs OCR, barcode scanning and simple image stats on the phone
(ML Kit, offline). Default response is JSON only — no JPEG payload.

```json
{
  "action": "analyze",
  "params": {
    "max_dimension": 1280,
    "still": false,
    "include_image": false,
    "ocr": true,
    "barcodes": true,
    "stats": true,
    "crop_x": 0.0, "crop_y": 0.0, "crop_w": 1.0, "crop_h": 1.0
  }
}
```

Response `data` (typical):

```json
{
  "width": 1280, "height": 960, "analyze_ms": 180,
  "source": "preview_frame",
  "box_space": "full_frame",
  "text": "3.300 V\nCH1",
  "text_blocks": [
    {"text": "3.300 V", "x": 0.12, "y": 0.40, "w": 0.30, "h": 0.10, "area": 0.03}
  ],
  "barcodes": [
    {"text": "https://example.com", "format": "qr", "x": 0.6, "y": 0.6, "w": 0.25, "h": 0.25}
  ],
  "stats": {
    "brightness": 0.42, "contrast": 0.18, "sharpness": 24.5,
    "exposure": "ok", "focus": "sharp",
    "hints": []
  },
  "summary": "text(2): 3.300 V | CH1 · stats: exposure=ok focus=sharp …"
}
```

Boxes are normalized upright coordinates (same as `crop_*`). When
`include_image=true`, a JPEG payload follows the response like capture.
Capabilities advertise `features: ["analyze","ocr","barcode",…]`.
