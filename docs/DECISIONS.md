# Architecture Decision Records

## ADR-001: Android is the camera device

**Decision:** The camera hardware is an Android phone running a native app.

**Reason:** Reuse existing phone camera quality, zoom/lens options and camera controls rather than buying a specialized USB camera.

## ADR-002: Hybrid image acquisition

**Decision:** Use on-demand snapshots by default and optional temporary streaming.

**Reason:** Lower bandwidth, battery and thermal load while retaining the ability to observe motion or changing scenes when required.

## ADR-003: Android initiates TCP

**Decision:** Android runs as a TCP client and connects to a gateway listener.

**Reason:** Easier reconnection and avoids requiring inbound connectivity to the phone.

**Trade-off:** Gateway must be reachable on the LAN and the protocol needs robust framing/reconnect handling.

## ADR-004: MCP is server-side

**Decision:** Android implements only the device protocol. MCP is implemented by the gateway/server.

**Reason:** Keeps Android simpler and allows MCP SDK changes without changing the camera agent.

## ADR-005: GitHub Actions builds APK

**Decision:** APK build is a required CI deliverable.

**Reason:** Repeatable builds and downloadable APK artifacts without requiring a local Android development environment for every build.

## ADR-006: Gateway runs as a separate daemon

**Decision:** The gateway (phone connections) and the MCP stdio server run as separate processes, linked by a local API on 127.0.0.1.

**Reason:** MCP clients spawn and kill their stdio servers freely. When the gateway lived inside that process, every client restart dropped the phone, and a second client failed to bind the device port.

**Trade-off:** One more process to start (`python main.py gateway`).

## ADR-007: CameraX bound to a foreground service

**Decision:** `CameraAgentService` owns CameraX, the TCP client and the agent; CameraX is bound to the service lifecycle.

**Reason:** Binding to the Activity closed the camera when the screen turned off or the app went to the background, while the phone still looked online.

## ADR-008: No authentication

**Decision:** No pairing or token.

**Reason:** The system is used only on a trusted home LAN. Revisit before exposing the gateway port anywhere else.

## ADR-009: Optional, verified on-device models

**Decision:** Gesture, face, segmentation and object models are off by default and are not bundled. The phone downloads a model on demand from a version-pinned URL and accepts it only after its size and SHA-256 match the catalog. The `basic` / `standard` / `high` device tier recommends models; it does not forbid enabling one on a lower tier. The phone benchmarks GPU, NPU and CPU when enabling a model without a saved result.

**Reason:** Basic camera use, OCR and barcodes work without model downloads. A capability tier and measured speed help choose models that run well on each phone.

**Trade-off:** The MediaPipe native libraries for four ABIs still increase the APK from roughly 83 MB to 161 MB, even without model files. ABI splits or a lite flavor are possible maintainer options.

## ADR-010: Negotiate typed blob frames within protocol v1

**Decision:** Add frame kind `0x03` for typed binary payloads. The gateway advertises `blob` in the registration ack's `gateway_features`; the phone sends `0x03` only after seeing it. JPEG keeps kind `0x02`. Protocol version remains 1.

**Reason:** Transparent PNG cut-outs and MP4 clips need binary transfer. An older gateway closes the connection on an unknown kind, so capability negotiation preserves compatibility without a version bump.

**Trade-off:** Without `blob`, transparent cut-outs fall back to white JPEGs and the MP4 cannot be fetched.

## ADR-011: MP4 clips for people, keyframes for agents

**Decision:** The phone records a short H.264 MP4 with `MediaCodec`/`MediaMuxer` and returns a timed JPEG keyframe sheet. `camera_clip_frames` extracts chosen moments. The MCP server fetches the MP4 only for `save_to` and never places it in model context.

**Reason:** Agents inspect images; people can review the complete motion in a video file. The keyframe sheet gives the agent a compact view of motion and timing.

## ADR-012: One shutter, many zooms

**Decision:** With `camera_capture(keep=true)`, the gateway caches the phone's full-resolution upright JPEG in memory and returns a smaller display copy and `capture_id`. `camera_zoom` crops or tiles that cached still at source pixel density. The cache expires after five minutes and is limited to three captures per device and 80 MiB overall.

**Reason:** Several details from the same instant can be inspected without new shutters, focus changes or full-resolution uploads.

**Trade-off:** An expired or evicted `capture_id` must be captured again; gateway memory holds recent JPEGs until eviction.

## ADR-013: Bound MCP context with toolsets

**Decision:**
- `--toolsets` selects the groups `core`, `bench`, `views`, `ai`, `target` and `clips`, and single tools by name. A leading `-` drops a group or tool.
- Selection starts from `core`. `camera_list` cannot be dropped.
- The default is all 30 tools for compatibility. The environment variable `ANDROID_CAMERA_MCP_TOOLSETS` provides the same selection when the CLI option is absent.
- Instructions and prompts follow the selected tools.
- Published input schemas drop pydantic's `anyOf: [T, null]`, `default: null` and `title` noise.
- A `base` preset (9 everyday tools) and a shared `~/.android-camera-mcp/tools.conf`, edited with the `android-camera-mcp tools` checklist, let agents registered as plain `android-camera-mcp mcp` load one common selection. An explicit `--toolsets` or `ANDROID_CAMERA_MCP_TOOLSETS` still wins.

**Reason:** Tool definitions consume agent context even when unused. Measured with Claude Code's `/context`, the full list costs about 11.8k tokens after compaction, down from 17.1k before. `core` costs about 5.3k, down from 7.7k. Earlier figures (9.1k / 4.1k) were character-count estimates and too low. Single-tool selection lets a user fit a fixed budget, such as an everyday set of 9 tools at about 5.4k.

## ADR-014: Close the camera when idle

**Decision:**
- The phone closes the camera after a set time without a camera command: 1 minute by default; 30 s, 5 min or Never in Settings.
- The next command opens it again, puts back zoom, exposure compensation, torch and a held focus point (manual ISO, shutter and focus were already restored), and waits up to 1.5 s for auto exposure and focus to settle. `timing_ms.open` reports the extra time.
- A stream or tracked target keeps the camera open, but a stream or target with no command for 10 minutes is stopped.
- `get_status` reports `camera_open` and `camera_idle_close_s`.

**Reason:** The camera was bound from Connect to Disconnect, running the sensor, image processor and 3A at about 30 fps with every frame thrown away. A POCO F1 sitting idle and connected, on battery, measured 39 °C. Agents call the camera in bursts with long pauses in between, so a short idle timeout keeps a session responsive and costs nothing between sessions.

**Trade-off:** The first command after a pause takes longer, about 1 s. The foreground service must be allowed to open the camera again from the background. If a phone refuses, the error says so and names the Never setting.
