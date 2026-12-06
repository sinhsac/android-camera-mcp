# Architecture

## Components

### 1. Android Camera Agent

A Kotlin Android app. The app owns the physical camera session and maintains an outbound TCP connection to the gateway.

Suggested internal layers:

- `ui`: connection settings, device status, camera permission and manual test capture.
- `camera`: camera enumeration, capability model, capture session and controls.
- `transport`: TCP connection, framing, JSON codec, reconnect policy.
- `agent`: command dispatcher and registration/heartbeat.
- `service`: foreground service for sustained operation when needed.

Keep camera API calls on a controlled executor/thread. Do not let socket callbacks directly mutate camera state.

For Bench Eyes, `CameraController` multiplexes each live analysis frame to a pending one-shot grab, the stream sink and registered frame listeners. A failing listener does not stop the others. `BenchOps` uses listeners for LED probes, timed bursts and change/stability waits. `MlOps` connects protocol actions to `MlEngine` (MediaPipe inference and backend benchmark) and `ModelStore` (on-demand model download, SHA-256 verification and enabled state). `TargetSession` selects one object and follows it with `TemplateTracker`, with optional resegmentation and focus updates. `ClipRecorder` samples live frames into an H.264 MP4 with `MediaCodec`/`MediaMuxer` and keeps three recent clips for later frame extraction.

### 2. Camera Gateway

A server process that accepts agent connections and presents a stable device abstraction.

Suggested modules:

- `transport`: TCP listener and frame decoder.
- `registry`: connected devices, capabilities, last-seen and status.
- `session`: request correlation, timeout and cancellation.
- `media`: JPEG frame storage/forwarding and optional stream queue.
- `api`: internal interface consumed by MCP tools.

The implemented gateway also has a bounded in-memory capture cache for full-resolution JPEGs. `camera_capture(keep=true)` stores one still and returns a display copy; `camera_zoom` reads that same instant locally. The frame receiver correlates JSON replies with JPEG or typed blob frames, checks PNG/MP4 magic bytes and discards late payloads. The registry keeps recent heartbeat clock samples, and the gateway adds estimated host capture/start times to phone replies when an offset is available.

### 3. MCP Server

Expose a narrow, predictable set of tools. The MCP server calls the gateway API; it should not know the details of TCP framing.

## Hybrid acquisition lifecycle

```text
IDLE
  │ AI requests snapshot
  ▼
CAPTURE_REQUESTED -> CAPTURING -> IMAGE_RETURNED -> IDLE

IDLE
  │ AI requests preview
  ▼
STREAM_STARTING -> STREAMING -> STREAM_STOPPING -> IDLE
```

The gateway should reject or queue conflicting operations according to a documented per-device policy.

## Snapshot path

1. MCP client calls `camera_capture(device_id, options)`.
2. MCP server validates the device and arguments.
3. Gateway creates a unique request ID and sends a capture command.
4. Android checks camera availability and applies supported options.
5. Android captures JPEG.
6. Android sends a JSON response followed by a binary JPEG frame (`0x02`). Transparent cut-outs and fetched clips use a typed blob frame (`0x03`) after `blob` negotiation in the registration ack.
7. Gateway validates frame length and payload magic against the declared image/video type.
8. MCP server returns the image as MCP image content.

## Preview and streaming path

CameraX binds two use cases: `ImageCapture` for stills and `ImageAnalysis`
(~1280x960 YUV, keep-only-latest) for live frames. A camera that cannot run
both falls back to stills only and stops advertising `preview_frame`/`stream`.

- `camera_preview` takes one analysis frame (no shutter sequence), or the
  newest stream frame when a stream is running.
- `camera_stream_start` sets fps, size, quality and duration limits.
- Android emits frames only while the stream is active, at most one per
  `1/fps`, and drops frames while the previous one is still being sent.
- The gateway keeps only the newest frame per device; `camera_stream_frame`
  waits for a newer sequence if asked.
- The stream stops on duration, idle timeout (no frame requested), thermal
  limit or disconnect. `camera_stream_stop` is idempotent.

## Command pacing

- Gateway: per-device FIFO queue (max 4 waiting). Captures wait for the
  capture interval instead of being rejected.
- Phone: `cameraMutex` serializes camera access; every command runs under
  the gateway's `timeout_ms`; a still that does not arrive within 20 s
  drops the camera binding so the next command reopens it.

## Tracing

- Phone: `TraceLog` writes logcat (tag prefix `CamAgent.`), the in-app
  Activity log and the SQLite log database `databases/logs.db` (all levels,
  7 days / 100k rows, `synced` column for a later upload; see
  [ANDROID_APP.md](ANDROID_APP.md#logs)). Uncaught exceptions go to
  `files/logs/crash.txt`, are imported into the database and shown on the
  next launch.
  Each command logs `-> action [request_id]` and
  `<- action [request_id] OK 975ms (wait, camera, encode)`.
- Gateway: one line per command with request_id, queue, phone and transfer
  times; `--log-file` keeps a rotated copy. `-v` adds per-frame debug lines.
- MCP server: one line per tool call; `--log-file` is useful because MCP
  clients often hide the server's stderr.

## Reliability

- Heartbeat/ping interval and timeout should be configurable.
- Reconnect with exponential backoff and jitter.
- On reconnect, re-register capabilities and current status.
- Use a per-device command queue and command timeout.
- Treat late responses as stale and discard safely.
- Limit maximum payload size before allocating buffers.
- Close camera and socket resources deterministically.

## Deployment

Two processes on the same LAN machine (distributed on PyPI as `android-camera-mcp`, or runnable from a source checkout via `python main.py`):

- `android-camera-mcp gateway`: long-running daemon. Listens for the phone on
  `0.0.0.0:8765`, advertises `_android-camera-mcp._tcp` via mDNS when `zeroconf`
  is installed, and serves a local control API on `127.0.0.1:8766`.
- `android-camera-mcp mcp` (or `uvx android-camera-mcp`): MCP stdio server
  started by each MCP client. It holds no device state and forwards tool calls
  to the gateway API.

Restarting an MCP client therefore does not drop the phone, and several MCP
clients can share one phone. The Android app discovers the gateway via mDNS
(**Discover** button) or connects to a manually configured host/port.

On Android, `CameraAgentService` (a `LifecycleService` running in the
foreground with type `camera`) owns CameraX, the TCP client and the agent.
CameraX is bound to the service lifecycle, so captures keep working with the
screen off. The Activity only starts/stops the service and displays its status.
