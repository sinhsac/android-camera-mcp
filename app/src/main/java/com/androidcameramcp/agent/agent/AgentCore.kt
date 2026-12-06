package com.androidcameramcp.agent.agent

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.graphics.BitmapFactory
import com.androidcameramcp.agent.AgentPrefs
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.ExposureRequest
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.SceneAnalyzer
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.history.ActionHistory
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.transport.TcpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** What the agent reports to the service / UI. */
sealed interface AgentEvent {
    data class Connection(val state: TcpClient.State, val detail: String?) : AgentEvent
    data class CommandStarted(val action: String, val requestId: String) : AgentEvent
    data class CommandFinished(
        val action: String,
        val requestId: String,
        val ok: Boolean,
        val code: String?,
        val totalMs: Long,
    ) : AgentEvent
    data class Image(val source: String, val result: CameraController.CaptureResult) : AgentEvent
    data class Stream(val summary: String?) : AgentEvent
    data object HeartbeatAck : AgentEvent
}

/**
 * High-level agent: registration, heartbeat, command dispatch.
 *
 * - Camera operations are serialized via [cameraMutex].
 * - Every command runs under the deadline the gateway sends (timeout_ms), so
 *   a stuck camera call is abandoned instead of blocking later commands.
 * - Replies carry timing_ms (queue / capture / encode / total) for tracing.
 * - All work runs in an own supervisor scope with an exception handler: an
 *   unexpected error is logged, it does not crash the app.
 */
class AgentCore(
    private val context: Context,
    parentScope: CoroutineScope,
    private val camera: CameraController,
    private val onEvent: (AgentEvent) -> Unit,
) {
    private val tag = "Agent"
    private val scope = CoroutineScope(
        SupervisorJob(parentScope.coroutineContext[Job]) +
            Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, t -> TraceLog.e(tag, "Unexpected error in agent task", t) }
    )
    private val cameraMutex = Mutex()
    private val captureBusy = AtomicBoolean(false)
    private val handled = AtomicInteger(0)
    private val startedAt = SystemClock.elapsedRealtime()

    val deviceId: String by lazy {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        ) ?: UUID.randomUUID().toString()
        "android-$androidId"
    }

    private val appVersion: String by lazy {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    private var tcp: TcpClient? = null
    private var heartbeatJob: Job? = null

    /** Closes the camera after [AgentPrefs.getCameraIdleCloseSec] without a camera command. */
    private var idleJob: Job? = null
    @Volatile private var lastCameraUseAt = SystemClock.elapsedRealtime()
    // Kept in a field: SharedPreferences holds change listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AgentPrefs.KEY_CAMERA_IDLE_CLOSE_S) scope.launch { scheduleIdleClose() }
    }
    private var logUploadJob: Job? = null
    private val sceneAnalyzer = SceneAnalyzer()

    private val streamer = FrameStreamer(
        scope = scope,
        camera = camera,
        sendFrame = { meta, jpeg -> tcp?.sendJsonThenJpeg(meta, jpeg) ?: throw IllegalStateException("not connected") },
        sendJson = { msg -> tcp?.sendJson(msg) },
        thermalStatus = { DeviceHealth.thermalStatus(context) },
        onChange = { summary -> onEvent(AgentEvent.Stream(summary)) },
    )

    /** Time per stage of one command, sent back as timing_ms. */
    private class Timing {
        val receivedAt = SystemClock.elapsedRealtime()
        var queueMs = 0L
        /** Time to open the camera when it was closed to save power. */
        var openMs = 0L
        var captureMs = 0L
        var encodeMs = 0L
        fun elapsed() = SystemClock.elapsedRealtime() - receivedAt
        fun toJson(): JSONObject = JSONObject()
            .put("queue", queueMs)
            .put("capture", captureMs)
            .put("encode", encodeMs)
            .put("total", elapsed())
            .apply { if (openMs > 0) put("open", openMs) }
    }

    /** Result of a command: JSON data, plus an image when payload_follows. */
    private class Reply(
        val data: JSONObject,
        val image: CameraController.CaptureResult? = null,
        val source: String = "",
        val historyImage: CameraController.CaptureResult? = image,
    )

    fun start(host: String, port: Int) {
        TraceLog.i(tag, "Starting agent $deviceId -> $host:$port")
        val client = TcpClient(
            scope = scope,
            onControlMessage = { msg -> scope.launch { handleControl(msg) } },
            onConnectionState = { state, detail ->
                scope.launch { onConnectionState(state, detail) }
            },
        )
        tcp = client
        client.connect(host, port)
        // The service opened the camera on Connect; close it if no command comes.
        AgentPrefs.prefs(context).registerOnSharedPreferenceChangeListener(prefsListener)
        scheduleIdleClose()
    }

    fun stop() {
        TraceLog.i(tag, "Stopping agent")
        AgentPrefs.prefs(context).unregisterOnSharedPreferenceChangeListener(prefsListener)
        idleJob?.cancel()
        idleJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        streamer.stop("agent stopped", notify = false)
        tcp?.disconnect()
        tcp = null
        scope.cancel()
    }

    /** The phone has a usable default network again. */
    fun onNetworkAvailable() {
        tcp?.kickReconnect()
    }

    /** The default network changed; the old socket is likely dead. */
    fun onNetworkChanged() {
        tcp?.let {
            it.dropConnection("default network changed")
            it.kickReconnect()
        }
    }

    fun onNetworkLost() {
        tcp?.dropConnection("network lost")
    }

    val lastRxAt: Long get() = tcp?.lastRxAt ?: 0L

    private fun onConnectionState(state: TcpClient.State, detail: String?) {
        onEvent(AgentEvent.Connection(state, detail))
        when (state) {
            TcpClient.State.CONNECTED -> scope.launch { register() }
            TcpClient.State.DISCONNECTED -> {
                heartbeatJob?.cancel()
                heartbeatJob = null
                logUploadJob?.cancel()
                logUploadJob = null
                streamer.stop("connection lost", notify = false)
            }
            else -> Unit
        }
    }

    private fun capabilitiesJson(): JSONObject = camera.capabilities().apply {
        put(
            "features",
            JSONArray(
                buildList {
                    add("timeout_ms")
                    add("health")
                    add("timing")
                    add("capture_presets")
                    add("log_upload")
                    add("crop")
                    add("analyze")
                    add("ocr")
                    add("barcode")
                    add("settings")
                    if (camera.previewFramesAvailable) {
                        add("preview_frame")
                        add("stream")
                    }
                }
            ),
        )
        put(
            "capture_presets",
            JSONArray(listOf("general", "document", "macro", "low_light")),
        )
    }

    private suspend fun register() {
        val msg = JSONObject().apply {
            put("type", "register")
            put("protocol_version", 1)
            put("device_id", deviceId)
            put("device_name", android.os.Build.MODEL ?: "Android Camera")
            put("app_version", appVersion)
            put("platform", "android")
            put("capabilities", capabilitiesJson())
        }
        try {
            tcp?.sendJson(msg)
            TraceLog.i(tag, "Register sent (camera ${camera.activeCameraId}, live frames ${camera.previewFramesAvailable})")
            startHeartbeat()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.e(tag, "Register failed", e)
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                try {
                    tcp?.sendJson(
                        JSONObject().apply {
                            put("type", "heartbeat")
                            put("device_id", deviceId)
                            put("timestamp_ms", System.currentTimeMillis())
                            put("state", currentState())
                            put("health", DeviceHealth.snapshot(context))
                        }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TraceLog.w(tag, "Heartbeat failed: ${e.message}")
                }
            }
        }
    }

    private suspend fun sendCapabilities() {
        try {
            tcp?.sendJson(
                JSONObject().apply {
                    put("type", "capabilities")
                    put("device_id", deviceId)
                    put("camera_id", camera.activeCameraId ?: JSONObject.NULL)
                    put("capabilities", capabilitiesJson())
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Capabilities update failed: ${e.message}")
        }
    }

    private suspend fun handleControl(msg: JSONObject) {
        when (msg.optString("type")) {
            "command" -> handleCommand(msg)
            "response" -> {
                if (msg.optString("request_id") == "register" && msg.optBoolean("success")) {
                    tcp?.markRegistered()
                    TraceLog.i(tag, "Registered as $deviceId")
                    startLogUploader()
                }
            }
            "heartbeat_ack" -> onEvent(AgentEvent.HeartbeatAck)
            "logs_ack" -> {
                val ids = msg.optJSONArray("ids")
                if (ids != null) {
                    val list = ArrayList<Long>(ids.length())
                    for (i in 0 until ids.length()) {
                        if (!ids.isNull(i)) list.add(ids.getLong(i))
                    }
                    if (list.isNotEmpty()) {
                        try {
                            TraceLog.database()?.markSynced(list)
                            TraceLog.d(tag, "Marked ${list.size} log rows synced")
                        } catch (e: Exception) {
                            TraceLog.w(tag, "markSynced failed: ${e.message}")
                        }
                    }
                }
            }
            else -> TraceLog.d(tag, "Unhandled message: $msg")
        }
    }

    private fun currentState(): String = when {
        captureBusy.get() -> "capturing"
        streamer.activeId != null -> "streaming"
        else -> "idle"
    }

    private suspend fun handleCommand(msg: JSONObject) {
        val requestId = msg.optString("request_id")
        val action = msg.optString("action")
        val params = msg.optJSONObject("params") ?: JSONObject()
        val budgetMs = msg.optLong("timeout_ms", DEFAULT_COMMAND_TIMEOUT_MS)
            .let { if (it <= 0) DEFAULT_COMMAND_TIMEOUT_MS else it }
            .coerceIn(MIN_COMMAND_TIMEOUT_MS, MAX_COMMAND_TIMEOUT_MS)
        val timing = Timing()
        handled.incrementAndGet()
        TraceLog.i(tag, "-> $action [$requestId] ${compact(params)} budget ${budgetMs}ms")
        onEvent(AgentEvent.CommandStarted(action, requestId))

        var errorCode: String? = null
        var errorMessage: String? = null
        var completedReply: Reply? = null
        try {
            val reply = withTimeout(budgetMs) { execute(action, params, timing) }
            completedReply = reply
            reply.data.put("timing_ms", timing.toJson())
            if (!sendReply(requestId, reply)) {
                errorCode = "SEND_FAILED"
                errorMessage = "Could not send response over TCP"
            }
            reply.image?.let { onEvent(AgentEvent.Image(reply.source, it)) }
        } catch (e: TimeoutCancellationException) {
            errorCode = "REQUEST_TIMEOUT"
            errorMessage = "Phone gave up on $action after $budgetMs ms"
            replyError(requestId, errorCode, errorMessage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CameraOpException) {
            errorCode = e.code
            errorMessage = e.message ?: e.code
            replyError(requestId, e.code, errorMessage)
        } catch (e: JSONException) {
            errorCode = "INVALID_ARGUMENT"
            errorMessage = e.message ?: "bad params"
            replyError(requestId, errorCode, errorMessage)
        } catch (e: OutOfMemoryError) {
            errorCode = "INTERNAL_ERROR"
            errorMessage = "Phone ran out of memory; use a smaller image size"
            TraceLog.e(tag, "Out of memory in $action", e)
            replyError(requestId, errorCode, errorMessage)
        } catch (e: Exception) {
            errorCode = "INTERNAL_ERROR"
            errorMessage = e.message ?: e.javaClass.simpleName
            TraceLog.e(tag, "Command $action failed", e)
            replyError(requestId, errorCode, errorMessage)
        } finally {
            val ms = timing.elapsed()
            if (errorCode == null) {
                TraceLog.i(
                    tag,
                    "<- $action [$requestId] OK ${ms}ms (wait ${timing.queueMs}, camera ${timing.captureMs}, encode ${timing.encodeMs})",
                )
            } else {
                TraceLog.w(tag, "<- $action [$requestId] $errorCode ${ms}ms")
            }
            val reply = completedReply
            val histImg = reply?.historyImage
            val sourceLabel = reply?.source?.takeIf { it.isNotEmpty() } ?: defaultSourceLabel(action)
            val detail = buildHistoryDetail(action, reply?.data, errorCode, errorMessage)
            ActionHistory.record(
                action = action,
                source = sourceLabel,
                requestId = requestId.ifEmpty { null },
                ok = errorCode == null,
                errorCode = errorCode,
                durationMs = ms,
                cameraId = histImg?.cameraId ?: camera.activeCameraId,
                image = histImg,
                paramsSummary = if (params.length() > 0) compact(params) else null,
                detail = detail,
            )
            onEvent(AgentEvent.CommandFinished(action, requestId, errorCode == null, errorCode, ms))
        }
    }

    private suspend fun execute(action: String, params: JSONObject, timing: Timing): Reply = when (action) {
        "get_status" -> Reply(statusJson())
        "capture" -> doCapture(params, timing)
        "preview_frame" -> {
            val maxDim = params.optInt("max_dimension", 640).coerceIn(160, 1280)
            val quality = params.optInt("quality", 70).coerceIn(1, 100)
            val crop = parseCrop(params)
            val r = withCamera(timing) { camera.grabFrame(quality, maxDim, crop = crop) }
            timing.captureMs = r.captureMs
            timing.encodeMs = r.encodeMs
            Reply(imageMeta(r), r, "AI preview")
        }
        "set_zoom" -> {
            if (!params.has("zoom_ratio")) throw invalid("zoom_ratio is required")
            val ratio = params.getDouble("zoom_ratio").toFloat()
            val applied = withCamera(timing) { camera.setZoom(ratio) }
            Reply(JSONObject().put("zoom_ratio", applied.toDouble()))
        }
        "set_torch" -> {
            val enabled = params.optBoolean("enabled", false)
            withCamera(timing) { camera.setTorch(enabled) }
            Reply(JSONObject().put("enabled", enabled))
        }
        "set_flash" -> {
            val mode = params.optString("mode", "off")
            withCamera(timing) { camera.setFlashMode(mode) }
            Reply(JSONObject().put("mode", mode))
        }
        "set_focus" -> {
            val mode = params.optString("mode", "continuous")
            val distance = if (params.has("distance")) params.getDouble("distance").toFloat() else null
            val point = parsePoint(params, "x", "y")
            Reply(withCamera(timing) { camera.setFocus(mode, distance, point) })
        }
        "set_exposure" -> {
            val request = parseExposureRequest(params)
            if (request == null) {
                // EV only; an omitted value resets to 0 (plain auto exposure).
                val steps = params.optInt("exposure_compensation", 0)
                val applied = withCamera(timing) { camera.setExposure(steps) }
                Reply(JSONObject().put("exposure_compensation", applied))
            } else {
                Reply(
                    withCamera(timing) {
                        if (params.has("exposure_compensation")) {
                            camera.setExposure(params.getInt("exposure_compensation"))
                        }
                        camera.configureExposure(request)
                    }
                )
            }
        }
        "select_camera" -> {
            val camId = params.optString("camera_id", "")
            if (camId.isEmpty()) throw invalid("camera_id is required")
            withCamera(timing) { camera.selectCamera(camId) }
            sendCapabilities()
            Reply(
                JSONObject().apply {
                    put("camera_id", camera.activeCameraId)
                    put("capabilities", capabilitiesJson())
                }
            )
        }
        "stream_start" -> {
            val cfg = FrameStreamer.Config(
                fps = params.optDouble("fps", 1.0).let { if (it.isNaN()) 1.0 else it }.coerceIn(0.2, 5.0),
                maxDimension = params.optInt("max_dimension", 640).coerceIn(160, 1280),
                quality = params.optInt("quality", 70).coerceIn(1, 100),
                durationS = params.optDouble("duration_s", 60.0).let { if (it.isNaN()) 60.0 else it }.coerceIn(5.0, 300.0),
            )
            Reply(withCamera(timing) { streamer.start(cfg) })
        }
        "stream_stop" -> {
            val was = streamer.stop("stopped by gateway", notify = false)
            Reply(JSONObject().put("stopped", was))
        }
        "analyze" -> doAnalyze(params, timing)
        else -> throw CameraOpException("UNKNOWN_ACTION", "Unknown action: $action")
    }

    private suspend fun <T> withCamera(timing: Timing?, block: suspend () -> T): T {
        val waitStart = SystemClock.elapsedRealtime()
        return cameraMutex.withLock {
            timing?.queueMs = SystemClock.elapsedRealtime() - waitStart
            idleJob?.cancel()
            try {
                val openStart = SystemClock.elapsedRealtime()
                val wasOpen = camera.isOpen
                camera.ensureStarted()
                if (!wasOpen) timing?.openMs = SystemClock.elapsedRealtime() - openStart
                block()
            } finally {
                lastCameraUseAt = SystemClock.elapsedRealtime()
                scheduleIdleClose()
            }
        }
    }

    /**
     * (Re)start the idle check. It runs on the main thread like all camera
     * calls and takes [cameraMutex], so it never closes the camera while a
     * command uses it.
     */
    private fun scheduleIdleClose() {
        idleJob?.cancel()
        idleJob = null
        if (AgentPrefs.getCameraIdleCloseSec(context) <= 0) return
        idleJob = scope.launch {
            var wait = 0L
            while (isActive) {
                if (wait > 0) delay(wait)
                wait = cameraMutex.withLock { idleCheck() } ?: break
            }
        }
    }

    /** One idle check, under [cameraMutex]. @return ms until the next check, or null to stop checking. */
    private fun idleCheck(): Long? {
        if (!camera.isOpen) return null
        val timeoutMs = AgentPrefs.getCameraIdleCloseSec(context) * 1000L
        val idleMs = SystemClock.elapsedRealtime() - lastCameraUseAt
        return when (
            val d = CameraIdlePolicy.decide(
                SystemClock.elapsedRealtime(), lastCameraUseAt, timeoutMs, camera.hasFrameUsers,
            )
        ) {
            CameraIdlePolicy.Decision.Never -> null
            is CameraIdlePolicy.Decision.CheckAgainIn -> d.ms
            CameraIdlePolicy.Decision.Close -> {
                camera.closeIdle("no camera command for ${idleMs / 1000} s")
                null
            }
            CameraIdlePolicy.Decision.StopFrameUsersAndClose -> {
                streamer.stop("no command for ${idleMs / 60_000} min")
                camera.closeIdle("stream unused for ${idleMs / 60_000} min")
                null
            }
        }
    }

    private suspend fun doCapture(params: JSONObject, timing: Timing): Reply {
        if (!captureBusy.compareAndSet(false, true)) {
            throw CameraOpException("CAMERA_BUSY", "Camera is currently processing another capture")
        }
        try {
            // Apply named preset defaults first; explicit params still win.
            val effective = applyCapturePreset(params)
            val quality = effective.optInt("quality", 90).coerceIn(1, 100)
            val maxDim = optPositiveInt(effective, "max_dimension")
            val maxW = listOfNotNull(optPositiveInt(effective, "width"), maxDim).minOrNull()
            val maxH = listOfNotNull(optPositiveInt(effective, "height"), maxDim).minOrNull()
            val wantedCamera = effective.optString("camera_id", "")
            val presetName = effective.optString("preset", "")
            val focusPoint = parsePoint(effective, "focus_x", "focus_y")

            var cameraChanged = false
            val result = withCamera(timing) {
                if (wantedCamera.isNotEmpty() && wantedCamera != camera.activeCameraId) {
                    camera.selectCamera(wantedCamera)
                    cameraChanged = true
                }
                if (effective.has("zoom_ratio")) camera.setZoom(effective.getDouble("zoom_ratio").toFloat())
                if (effective.has("torch")) camera.setTorch(effective.getBoolean("torch"))
                if (effective.has("flash_mode")) camera.setFlashMode(effective.getString("flash_mode"))
                if (effective.has("focus_mode")) camera.setFocus(effective.getString("focus_mode"), null)
                if (focusPoint != null) camera.setFocus("auto", null, focusPoint)
                if (effective.has("exposure_compensation")) {
                    camera.setExposure(effective.getInt("exposure_compensation"))
                }
                camera.capture(quality, maxW, maxH, crop = parseCrop(effective))
            }
            timing.captureMs = result.captureMs
            timing.encodeMs = result.encodeMs
            if (cameraChanged) sendCapabilities()
            val meta = imageMeta(result)
            if (presetName.isNotEmpty()) meta.put("preset", presetName)
            return Reply(meta, result, "AI capture")
        } finally {
            captureBusy.set(false)
        }
    }


    /**
     * On-device OCR / barcode / image-stats analysis.
     * Uses a live preview frame by default (fast); set still=true for a full
     * still capture before analysis. Optional crop_* limits the region first.
     * Returns structured JSON only (no image) unless include_image=true.
     */
    private suspend fun doAnalyze(params: JSONObject, timing: Timing): Reply {
        val maxDim = params.optInt("max_dimension", 1280).let {
            if (it <= 0) 1280 else it.coerceIn(320, 2560)
        }
        val quality = params.optInt("quality", 85).coerceIn(1, 100)
        val still = params.optBoolean("still", false)
        val includeImage = params.optBoolean("include_image", false)
        val ocr = params.optBoolean("ocr", true)
        val barcodes = params.optBoolean("barcodes", true)
        val stats = params.optBoolean("stats", true)
        val crop = parseCrop(params)

        val captured = withCamera(timing) {
            if (still) {
                camera.capture(quality, maxDim, maxDim, crop = crop)
            } else {
                try {
                    camera.grabFrame(quality, maxDim, crop = crop)
                } catch (e: CameraOpException) {
                    // Fallback when live frames unavailable
                    camera.capture(quality, maxDim, maxDim, crop = crop)
                }
            }
        }
        timing.captureMs = captured.captureMs

        val t1 = SystemClock.elapsedRealtime()
        val bitmap = BitmapFactory.decodeByteArray(captured.jpeg, 0, captured.jpeg.size)
            ?: throw CameraOpException("CAPTURE_FAILED", "Could not decode frame for analysis")
        val analysis = try {
            sceneAnalyzer.analyze(
                bitmap,
                SceneAnalyzer.Options(ocr = ocr, barcodes = barcodes, stats = stats),
            )
        } finally {
            bitmap.recycle()
        }
        timing.encodeMs = SystemClock.elapsedRealtime() - t1

        analysis.put("camera_id", captured.cameraId ?: JSONObject.NULL)
        analysis.put("source", if (still) "still" else "preview_frame")
        captured.crop?.let { c ->
            analysis.put(
                "crop",
                JSONObject()
                    .put("x", c.x.toDouble())
                    .put("y", c.y.toDouble())
                    .put("w", c.w.toDouble())
                    .put("h", c.h.toDouble()),
            )
        }
        // Bounding boxes are relative to the analyzed image (already cropped).
        // Tell the AI how to map back if it wants a full-frame crop next.
        analysis.put(
            "box_space",
            if (captured.crop != null) "within_crop" else "full_frame",
        )

        return if (includeImage) {
            analysis.put("mime_type", "image/jpeg")
            analysis.put("width", captured.width)
            analysis.put("height", captured.height)
            analysis.put("bytes", captured.jpeg.size)
            analysis.put("payload_follows", true)
            Reply(analysis, captured, "AI analyze", historyImage = captured)
        } else {
            Reply(analysis, image = null, source = "AI analyze", historyImage = captured)
        }
    }

    /**
     * Named capture presets. Explicit request params override preset defaults.
     * Unknown preset names are ignored (treated as no preset).
     *
     * - general: balanced still (default quality / size)
     * - document: high quality, no flash, continuous AF, mild +EV for paper
     * - macro: continuous AF, slight zoom if available, torch off by default
     * - low_light: higher quality, torch preferred, +EV
     */
    private fun applyCapturePreset(params: JSONObject): JSONObject {
        val name = params.optString("preset", "").trim().lowercase()
        if (name.isEmpty()) return params
        val defaults = when (name) {
            "general", "default", "scene" -> JSONObject().apply {
                put("quality", 90)
                put("max_dimension", 1600)
                put("focus_mode", "continuous")
                put("flash_mode", "off")
            }
            "document", "whiteboard", "text" -> JSONObject().apply {
                put("quality", 95)
                put("max_dimension", 2048)
                put("focus_mode", "continuous")
                put("flash_mode", "off")
                put("torch", false)
                put("exposure_compensation", 2)
            }
            "macro", "closeup" -> JSONObject().apply {
                put("quality", 92)
                put("max_dimension", 1600)
                put("focus_mode", "continuous")
                put("flash_mode", "off")
                put("torch", false)
            }
            "low_light", "night" -> JSONObject().apply {
                put("quality", 92)
                put("max_dimension", 1280)
                put("focus_mode", "continuous")
                put("torch", true)
                put("flash_mode", "off")
                put("exposure_compensation", 3)
            }
            else -> {
                TraceLog.w(tag, "Unknown capture preset '$name', ignoring")
                return params
            }
        }
        // Explicit params win over preset defaults.
        val out = JSONObject()
        for (key in defaults.keys()) out.put(key, defaults.get(key))
        for (key in params.keys()) {
            if (key == "preset") continue
            out.put(key, params.get(key))
        }
        out.put("preset", name)
        return out
    }

    private fun imageMeta(r: CameraController.CaptureResult) = JSONObject().apply {
        put("mime_type", "image/jpeg")
        put("width", r.width)
        put("height", r.height)
        put("camera_id", r.cameraId ?: JSONObject.NULL)
        put("bytes", r.jpeg.size)
        put("payload_follows", true)
        r.crop?.let { c ->
            put(
                "crop",
                JSONObject()
                    .put("x", c.x.toDouble())
                    .put("y", c.y.toDouble())
                    .put("w", c.w.toDouble())
                    .put("h", c.h.toDouble()),
            )
        }
    }

    /**
     * Parse optional on-device crop. Accepts either nested object
     * `crop: {x,y,w,h}` or flat `crop_x/crop_y/crop_w/crop_h`.
     * Values are normalized 0..1 in upright image coordinates (same as the
     * preview the AI already saw). Applied on the phone before JPEG encode.
     */
    private fun parseCrop(params: JSONObject): CameraController.CropRect? {
        val nested = params.optJSONObject("crop")
        val x: Double
        val y: Double
        val w: Double
        val h: Double
        if (nested != null) {
            if (!nested.has("x") || !nested.has("y") || !nested.has("w") || !nested.has("h")) {
                throw invalid("crop requires x, y, w, h (normalized 0..1)")
            }
            x = nested.getDouble("x")
            y = nested.getDouble("y")
            w = nested.getDouble("w")
            h = nested.getDouble("h")
        } else if (params.has("crop_x") || params.has("crop_y") || params.has("crop_w") || params.has("crop_h")) {
            x = params.optDouble("crop_x", 0.0)
            y = params.optDouble("crop_y", 0.0)
            w = params.optDouble("crop_w", 1.0)
            h = params.optDouble("crop_h", 1.0)
        } else {
            return null
        }
        if (w <= 0 || h <= 0) throw invalid("crop w/h must be positive")
        if (x < 0 || y < 0 || x >= 1 || y >= 1) throw invalid("crop x/y must be in [0,1)")
        if (w > 1 || h > 1) throw invalid("crop w/h must be <= 1")
        return CameraController.CropRect(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat())
    }

    private fun statusJson() = JSONObject().apply {
        put("state", currentState())
        put("device_id", deviceId)
        put("camera_id", camera.activeCameraId ?: JSONObject.NULL)
        put("app_version", appVersion)
        put("uptime_s", (SystemClock.elapsedRealtime() - startedAt) / 1000)
        put("commands_handled", handled.get())
        put("preview_frames", camera.previewFramesAvailable)
        put("camera_open", camera.isOpen)
        put("camera_idle_close_s", AgentPrefs.getCameraIdleCloseSec(context))
        put("health", DeviceHealth.snapshot(context))
        put("stream", streamer.info() ?: JSONObject.NULL)
        put("settings", camera.settingsJson())
    }

    /**
     * Optional normalized point (upright 0..1) from two keys. Both or neither
     * must be set.
     */
    private fun parsePoint(params: JSONObject, xKey: String, yKey: String): NormPoint? {
        val hasX = params.has(xKey) && !params.isNull(xKey)
        val hasY = params.has(yKey) && !params.isNull(yKey)
        if (!hasX && !hasY) return null
        if (hasX != hasY) throw invalid("$xKey and $yKey must be set together")
        val x = params.getDouble(xKey)
        val y = params.getDouble(yKey)
        if (x.isNaN() || y.isNaN() || x !in 0.0..1.0 || y !in 0.0..1.0) {
            throw invalid("$xKey / $yKey must be in [0,1]")
        }
        return NormPoint(x.toFloat(), y.toFloat())
    }

    /** Manual exposure / lock / anti-banding fields of set_exposure, or null if none is present. */
    private fun parseExposureRequest(params: JSONObject): ExposureRequest? {
        val keys = listOf("mode", "iso", "exposure_time_ns", "ae_lock", "awb_lock", "antibanding")
        if (keys.none { params.has(it) && !params.isNull(it) }) return null
        fun has(key: String) = params.has(key) && !params.isNull(key)
        val iso = if (has("iso")) params.getInt("iso") else null
        if (iso != null && iso <= 0) throw invalid("iso must be positive")
        val timeNs = if (has("exposure_time_ns")) params.getLong("exposure_time_ns") else null
        if (timeNs != null && timeNs <= 0) throw invalid("exposure_time_ns must be positive")
        return ExposureRequest(
            mode = if (has("mode")) params.getString("mode") else null,
            iso = iso,
            exposureTimeNs = timeNs,
            aeLock = if (has("ae_lock")) params.getBoolean("ae_lock") else null,
            awbLock = if (has("awb_lock")) params.getBoolean("awb_lock") else null,
            antibanding = if (has("antibanding")) params.getString("antibanding") else null,
        )
    }

    private fun optPositiveInt(params: JSONObject, key: String): Int? {
        if (!params.has(key) || params.isNull(key)) return null
        val v = params.getInt(key)
        if (v <= 0) throw invalid("$key must be positive")
        return v
    }

    private fun invalid(message: String) = CameraOpException("INVALID_ARGUMENT", message)

    private fun responseJson(requestId: String, data: JSONObject) = JSONObject().apply {
        put("type", "response")
        put("request_id", requestId)
        put("success", true)
        put("data", data)
    }

    /** @return false if the reply could not be written (not connected / socket error). */
    private suspend fun sendReply(requestId: String, reply: Reply): Boolean {
        val client = tcp
        if (client == null) {
            TraceLog.w(tag, "Reply [$requestId] dropped: not connected")
            return false
        }
        return try {
            val image = reply.image
            if (image != null) {
                val t0 = SystemClock.elapsedRealtime()
                client.sendJsonThenJpeg(responseJson(requestId, reply.data), image.jpeg)
                TraceLog.d(tag, "Sent ${image.jpeg.size} bytes for [$requestId] in ${SystemClock.elapsedRealtime() - t0} ms")
            } else {
                client.sendJson(responseJson(requestId, reply.data))
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Reply [$requestId] not sent: ${e.message}")
            false
        }
    }

    private suspend fun replyError(requestId: String, code: String, message: String) {
        val resp = JSONObject().apply {
            put("type", "response")
            put("request_id", requestId)
            put("success", false)
            put("error", JSONObject().apply {
                put("code", code)
                put("message", message)
            })
        }
        try {
            tcp?.sendJson(resp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Error reply [$requestId] not sent: ${e.message}")
        }
    }

    private fun compact(params: JSONObject): String {
        val s = params.toString()
        return if (s.length > 160) s.take(157) + "..." else s
    }

    private fun defaultSourceLabel(action: String): String = when (action) {
        "capture" -> "AI capture"
        "preview_frame" -> "AI preview"
        "analyze" -> "AI analyze"
        "set_zoom" -> "Set zoom"
        "set_torch" -> "Set torch"
        "set_flash" -> "Set flash"
        "set_focus" -> "Set focus"
        "set_exposure" -> "Set exposure"
        "select_camera" -> "Switch lens"
        "stream_start" -> "Stream start"
        "stream_stop" -> "Stream stop"
        "get_status" -> "Status check"
        else -> action
    }

    private fun buildHistoryDetail(
        action: String,
        data: JSONObject?,
        errorCode: String?,
        errorMessage: String?,
    ): String? {
        if (errorCode != null) {
            return if (!errorMessage.isNullOrBlank() && errorMessage != errorCode) {
                "$errorCode: $errorMessage"
            } else {
                errorCode
            }
        }
        if (data == null) return null
        return when (action) {
            "analyze" -> {
                val summary = data.optString("summary", "")
                val text = data.optString("text", "").replace('\n', ' ').trim()
                buildString {
                    if (summary.isNotEmpty()) append(summary)
                    if (text.isNotEmpty()) {
                        if (isNotEmpty()) append(" · ")
                        append('"').append(text.take(120)).append('"')
                    }
                }.ifEmpty { null }
            }
            "capture" -> {
                val parts = mutableListOf<String>()
                data.optString("preset", "").takeIf { it.isNotEmpty() }?.let { parts += "preset=$it" }
                if (data.has("crop")) parts += "ROI crop"
                parts.joinToString(" · ").ifEmpty { null }
            }
            "preview_frame" -> if (data.has("crop")) "ROI crop" else null
            "set_zoom" -> "zoom ${"%.2f".format(data.optDouble("zoom_ratio", 1.0))}x"
            "set_torch" -> if (data.optBoolean("enabled", false)) "torch ON" else "torch OFF"
            "set_flash" -> "flash ${data.optString("mode", "off")}"
            "set_focus" -> data.optString("mode", "").takeIf { it.isNotEmpty() }?.let {
                if (data.has("point")) "focus $it at point" else "focus $it"
            }
            "set_exposure" -> buildList {
                if (data.optString("mode") == "manual") {
                    add("ISO ${data.optInt("iso")} · ${data.optString("shutter")}")
                } else {
                    add("EV ${data.optInt("exposure_compensation", 0)}")
                }
                if (data.optBoolean("ae_lock", false)) add("AE lock")
                if (data.optBoolean("awb_lock", false)) add("AWB lock")
                data.optString("antibanding", "").takeIf { it.isNotEmpty() && it != "default" }?.let {
                    add("antibanding $it")
                }
            }.joinToString(" · ")
            "select_camera" -> "camera ${data.optString("camera_id", "?")}"
            else -> null
        }
    }

    /** Capture for the on-phone "Test capture" button. */
    suspend fun localCapture(): CameraController.CaptureResult {
        if (!captureBusy.compareAndSet(false, true)) {
            throw CameraOpException("CAMERA_BUSY", "A capture is already running")
        }
        try {
            val t0 = SystemClock.elapsedRealtime()
            val r = withCamera(null) { camera.capture(95, LOCAL_PREVIEW_MAX, LOCAL_PREVIEW_MAX) }
            val elapsed = SystemClock.elapsedRealtime() - t0
            TraceLog.i(tag, "Local test capture ${r.width}x${r.height} in $elapsed ms")
            ActionHistory.record(
                action = "test_capture",
                source = "Test capture",
                requestId = null,
                ok = true,
                errorCode = null,
                durationMs = elapsed,
                cameraId = r.cameraId,
                image = r,
                paramsSummary = null,
                detail = "Manual on-phone capture",
            )
            onEvent(AgentEvent.Image("Test capture", r))
            return r
        } finally {
            captureBusy.set(false)
        }
    }


    /** Periodically push unsynced SQLite log rows to the gateway. */
    private fun startLogUploader() {
        logUploadJob?.cancel()
        logUploadJob = scope.launch(Dispatchers.IO) {
            // First upload shortly after register, then every 60 s.
            delay(5_000)
            while (isActive) {
                try {
                    uploadLogsOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TraceLog.w(tag, "Log upload failed: ${e.message}")
                }
                delay(LOG_UPLOAD_INTERVAL_MS)
            }
        }
    }

    private suspend fun uploadLogsOnce() {
        val store = TraceLog.database() ?: return
        val rows = store.unsynced(LOG_UPLOAD_BATCH)
        if (rows.isEmpty()) return
        val entries = JSONArray()
        for (r in rows) {
            entries.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("ts", r.ts)
                    put("level", r.level)
                    put("tag", r.tag)
                    put("message", r.message)
                    if (r.stack != null) put("stack", r.stack) else put("stack", JSONObject.NULL)
                    if (r.requestId != null) put("request_id", r.requestId) else put("request_id", JSONObject.NULL)
                    put("session", r.session)
                    if (r.thread != null) put("thread", r.thread) else put("thread", JSONObject.NULL)
                }
            )
        }
        val msg = JSONObject().apply {
            put("type", "logs")
            put("device_id", deviceId)
            put("entries", entries)
        }
        tcp?.sendJson(msg)
        TraceLog.d(tag, "Uploaded ${rows.size} log rows to gateway")
    }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 10_000L
        private const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L
        private const val MIN_COMMAND_TIMEOUT_MS = 1_000L
        private const val MAX_COMMAND_TIMEOUT_MS = 120_000L
        private const val LOG_UPLOAD_INTERVAL_MS = 60_000L
        private const val LOG_UPLOAD_BATCH = 200
        const val LOCAL_PREVIEW_MAX = 1600
    }
}
// placeholder - will use edit instead
