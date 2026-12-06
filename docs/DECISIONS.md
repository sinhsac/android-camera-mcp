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

## ADR-009: Close the camera when idle

**Decision:**
- The phone closes the camera after a set time without a camera command: 1 minute by default; 30 s, 5 min or Never in Settings.
- The next command opens it again, puts back zoom, exposure compensation, torch and a held focus point (manual ISO, shutter and focus were already restored), and waits up to 1.5 s for auto exposure and focus to settle. `timing_ms.open` reports the extra time.
- A running stream keeps the camera open; a stream with no command for 10 minutes is stopped (a safety net for later long-running frame users).
- `get_status` reports `camera_open` and `camera_idle_close_s`.

**Reason:** The camera was bound from Connect to Disconnect, running the sensor, image processor and 3A at about 30 fps with every frame thrown away. A POCO F1 sitting idle and connected, on battery, measured 39 °C. Agents call the camera in bursts with long pauses in between, so a short idle timeout keeps a session responsive and costs nothing between sessions.

**Trade-off:** The first command after a pause takes longer, about 1 s. The foreground service must be allowed to open the camera again from the background. If a phone refuses, the error says so and names the Never setting.
