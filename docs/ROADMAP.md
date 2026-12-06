# Roadmap

## Phase 0 — Decisions and skeleton

- [x] Choose gateway/MCP language and official MCP SDK (Python, MCP SDK 1.x `FastMCP`).
- [x] Choose Android minimum SDK after checking target phone (API 29, Android 10).
- [x] Confirm protocol framing and maximum payload size (4-byte length + kind byte, 20 MiB).
- [x] Create repository skeleton and Gradle Android project.
- [x] Add GitHub Actions APK build.

Exit: CI produces a valid APK artifact.

## Phase 1 — First vertical slice

- [x] Android permission and connection UI.
- [x] TCP client and framed JSON messages.
- [x] Device registration and heartbeat.
- [x] Gateway TCP listener and device registry.
- [x] One-shot JPEG capture command.
- [x] Binary JPEG response and request correlation.
- [x] MCP `camera_list`, `camera_info`, `camera_capture`.

Exit: an MCP client can request a photo from the Android phone over LAN.

## Phase 2 — Camera control

- [x] Enumerate camera IDs and characteristics.
- [x] Report supported capabilities.
- [x] Set zoom ratio where supported.
- [x] Autofocus and manual focus where supported.
- [x] Exposure compensation where supported.
- [x] Manual ISO / shutter, AE / AWB lock, anti-banding and focus-at-a-point where the camera supports them.
- [x] Torch control.
- [x] Camera selection and lens mapping UI.

Exit: AI can adjust supported camera controls before capture.

## Phase 3 — Hybrid preview

- [x] `camera_preview` one-shot low-resolution frame (from the live analysis stream, no shutter).
- [x] Start/stop streaming commands (`camera_stream_start` / `camera_stream_frame` / `camera_stream_stop`).
- [x] Stream ID and sequence numbers.
- [x] Bounded frame queue and frame dropping (gateway keeps the newest frame; phone drops frames while a send is running).
- [x] FPS, resolution and duration limits, plus idle auto-stop.
- [x] Thermal and battery status reporting (heartbeat + `camera_status`; streaming refused/stopped at SEVERE thermal).

Exit: AI can temporarily inspect a live scene without continuous streaming by default.

## Phase 4 — Reliability and security

- [x] Pairing token / device approval. Deferred: ADR-008 (trusted home LAN, no auth).
- [x] Command allowlist and parameter validation.
- [x] Reconnect and stale-session cleanup (also immediate reconnect on network change).
- [x] Payload limits and timeouts (per-command `timeout_ms` honoured by the phone, capture watchdog).
- [x] Per-device FIFO command queue instead of rejecting back-to-back calls.
- [x] Trace logging: phone SQLite log database + log screen, gateway/MCP `--log-file`, per-command timing.
- [x] Upload phone logs to the server (`logs` / `logs_ack` protocol; stored under `~/.android-camera-mcp/device-logs/`).
- [x] LAN threat model and firewall guidance (README "LAN security", docs/INSTALL.md).
- [x] Automated protocol tests (server, real TCP sockets).
- [x] Android instrumentation tests (framing round-trip skeleton under `androidTest`).

Exit: stable operation during normal Wi-Fi interruptions and safe rejection of unknown devices.

## Phase 5 — Quality and extensibility

- [x] mDNS/NSD discovery (`_android-camera-mcp._tcp`; optional `zeroconf` on the server, Discover button on the phone).
- [x] Multiple Android devices (registry supports several; documented in INSTALL.md).
- [x] Capture presets (`general`, `document`, `macro`, `low_light` via `preset` on `camera_capture`).
- [x] Phone-side ROI crop (`crop_x/y/w/h` on `camera_capture`, `camera_preview`, `camera_analyze`).
- [x] Offline on-device ML Kit analysis (`camera_analyze`: OCR, QR/barcodes, exposure/focus stats).
- [x] PyPI package (`android-camera-mcp` / `uvx android-camera-mcp`) and Official MCP Registry (`io.github.sinhsac/android-camera-mcp`) with automated OIDC publishing (`publish-mcp.yml`).
- [x] Short MP4 clips for motion review, with keyframe sheets and frame extraction for agents.
- [x] Signed release APK pipeline — debug APK via CI; release signing documented as follow-up (personal LAN use is debug-signed).
- [x] Install/update documentation (`docs/INSTALL.md`).

## Phase 6 — Bench Eyes

- [x] Probe up to eight LED/indicator regions for state, colour, blink rate, duty and timing without uploading frames.
- [x] Capture timed burst contact sheets and wait for scene change or stability on the phone.
- [x] Cache a full-resolution still in the gateway and inspect many native-pixel crops with `camera_zoom`.
- [x] Save and reapply named bench views with scene-match warnings.
- [x] Offer downloadable on-device gesture, face, segmentation and object models, off by default, with device-tier recommendations and benchmarks.
- [x] Wait for hands to clear, a gesture, or pointing; blur faces before sending requested images.
- [x] Cut out one selected object; track one target through captures, bursts, waits and clips.
- [x] Record short H.264 MP4 clips for people and return timed keyframe sheets and selected frames for agents.
- [x] Add typed blob frames behind `gateway_features`, host-clock timestamps and toolsets to bound MCP context.
- [x] Phone-side clarity options on `camera_capture`: `focus_on_crop`, `ensure_sharp` and multi-frame `stack`.

Next: a pre-roll clip ring buffer, high-speed capture, tap-to-select on the phone, talking back to the human, and measuring/comparing parts or changes across images.

## Post-MVP ideas

- Production signing keys in CI secrets and Play Store pipeline.
- Log viewer on the gateway (HTTP or MCP tool).
- Capture presets tuned per device from capability feedback.

## MVP priority

Do not begin with streaming, multi-device orchestration, cloud access or elaborate camera controls. Prove the full path first:

Android -> TCP -> Gateway -> MCP tool -> AI receives image.
