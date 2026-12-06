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
import com.androidcameramcp.agent.vision.NormRect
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
    private val bench = BenchOps(camera)
    private val clarity = ClarityOps(camera)

    /** Extensions the gateway announced in its register ack (e.g. "blob" frames). */
    @Volatile private var gatewayFeatures: Set<String> = emptySet()
    private val gatewayBlob: Boolean get() = "blob" in gatewayFeatures
    /** Optional on-device models; created on first use. */
    private val ml by lazy { MlOps(context, camera) }
    /** One tracked target ("keep seeing this object"). */
    private val target by lazy { TargetSession(camera, { ml }, scope) }
    private val clips by lazy { ClipRecorder(camera, context.cacheDir) }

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
        try {
            target.stop()
        } catch (_: Exception) {
        }
        scope.cancel()
        try {
            ml.close()
        } catch (_: Exception) {
        }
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
        try {
            put("ml", ml.capabilitiesJson())
        } catch (t: Throwable) {
            TraceLog.w(tag, "ML capability probe failed", t)
        }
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
                    add("ml")
                    add("cutout")
                    add("privacy_blur")
                    add("clarity")
                    if (camera.previewFramesAvailable) {
                        add("preview_frame")
                        add("stream")
                        add("probe")
                        add("burst")
                        add("wait_change")
                        add("wait_hands")
                        add("target")
                        add("clip")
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
                    gatewayFeatures = msg.optJSONObject("data")?.optJSONArray("gateway_features")
                        ?.let { arr -> (0 until arr.length()).map { arr.optString(it) }.toSet() }
                        .orEmpty()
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
            val reply = withTimeout(budgetMs) { maybeBlurFaces(params, execute(action, params, timing)) }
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

    private suspend fun execute(action: String, params: JSONObject, timing: Timing): Reply {
        if (params.optBoolean("target", false) && action in TARGET_ACTIONS) {
            val (a, p) = applyTarget(action, params)
            return dispatch(a, p, timing)
        }
        return dispatch(action, params, timing)
    }

    /**
     * Rewrite a command so it works on the tracked target: crop to it
     * (capture / preview / analyze / burst, following it during a burst),
     * wait on its region, cut it out (capture isolate=true or cutout).
     */
    private fun applyTarget(action: String, params: JSONObject): Pair<String, JSONObject> {
        if (!target.active) throw CameraOpException("TARGET_NONE", "No target selected; call target_set first")
        val margin = optDouble(params, "target_margin", 0.15).toFloat().coerceIn(0f, 2f)
        val crop = target.cropFor(margin)
            ?: throw CameraOpException("TARGET_LOST", "The target is lost (occluded or moved fast); check target_status or select it again")
        val box = target.cropFor(0f)!!
        val p = JSONObject(params.toString())
        listOf("crop", "crop_x", "crop_y", "crop_w", "crop_h", "target").forEach { p.remove(it) }
        fun putCrop(r: NormRect) {
            p.put("crop_x", r.x.toDouble()).put("crop_y", r.y.toDouble()).put("crop_w", r.w.toDouble()).put("crop_h", r.h.toDouble())
        }
        fun boxJson(r: NormRect) =
            JSONObject().put("x", r.x.toDouble()).put("y", r.y.toDouble()).put("w", r.w.toDouble()).put("h", r.h.toDouble())
        return when {
            (action == "capture" && params.optBoolean("isolate", false)) || action == "cutout" -> {
                p.put("box", boxJson(box))
                listOf("x", "y", "label", "from_pointing").forEach { p.remove(it) }
                putCrop(target.cropFor(maxOf(margin, 0.3f))!!)
                "cutout" to p
            }
            action == "wait_change" -> {
                p.put("x", crop.x.toDouble()).put("y", crop.y.toDouble()).put("w", crop.w.toDouble()).put("h", crop.h.toDouble())
                action to p
            }
            action == "burst" || action == "clip" -> {
                putCrop(crop)
                p.put("target_follow", true)
                action to p
            }
            else -> {
                putCrop(crop)
                action to p
            }
        }
    }

    private suspend fun dispatch(action: String, params: JSONObject, timing: Timing): Reply = when (action) {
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
            if (ml.wantsBlur(JSONObject())) {
                // Stream frames are encoded on the camera thread and are not blurred.
                throw CameraOpException(
                    "PRIVACY_BLUR",
                    "Streaming is off while 'always blur faces' is on (stream frames are not blurred). " +
                        "Use camera_preview / camera_burst, or turn the setting off.",
                )
            }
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
        "probe" -> doProbe(params, timing)
        "burst" -> doBurst(params, timing)
        "wait_change" -> doWaitChange(params, timing)
        "ml" -> Reply(ml.manage(params), source = "AI models").also {
            // Stream frames are not blurred: turning always-on blur on ends a running stream.
            if (ml.wantsBlur(JSONObject()) && streamer.stop("always-on face blur enabled")) {
                it.data.put("stream_stopped", true)
            }
            sendCapabilities()
        }
        "clip" -> doClip(params, timing)
        "clip_get" -> doClipGet(params)
        "clip_frames" -> doClipFrames(params, timing)
        "target_set" -> doTargetSet(params, timing)
        "target_status" -> doTargetStatus(params, timing)
        "target_clear" -> {
            target.stop()
            Reply(JSONObject().put("cleared", true), source = "AI target")
        }
        "cutout" -> doCutout(params, timing)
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
                TraceLog.i(tag, "Stream/target unused for ${idleMs / 60_000} min; stopping it")
                streamer.stop("no command for ${idleMs / 60_000} min")
                target.stop()
                camera.closeIdle("stream/target unused for ${idleMs / 60_000} min")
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
            val stackParam = effective.optInt("stack", 1)
            if (stackParam !in 1..ClarityOps.MAX_STACK) throw invalid("stack must be 1-${ClarityOps.MAX_STACK}")
            val clarityOpts = ClarityOps.Options(
                focusOnCrop = effective.optBoolean("focus_on_crop", false),
                ensureSharp = effective.optBoolean("ensure_sharp", false),
                stack = stackParam,
            )
            var clarityInfo: JSONObject? = null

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
                if (clarityOpts.active) {
                    val (r, info) = clarity.capture(quality, maxW, maxH, parseCrop(effective), clarityOpts, focusPoint != null)
                    clarityInfo = info
                    r
                } else {
                    camera.capture(quality, maxW, maxH, crop = parseCrop(effective))
                }
            }
            timing.captureMs = result.captureMs
            timing.encodeMs = result.encodeMs
            if (cameraChanged) sendCapabilities()
            val meta = imageMeta(result)
            if (presetName.isNotEmpty()) meta.put("preset", presetName)
            clarityInfo?.let { meta.put("clarity", it) }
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
        val detect = params.optJSONArray("detect")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }.orEmpty()
        val bitmap = BitmapFactory.decodeByteArray(captured.jpeg, 0, captured.jpeg.size)
            ?: throw CameraOpException("CAPTURE_FAILED", "Could not decode frame for analysis")
        val analysis = try {
            sceneAnalyzer.analyze(
                bitmap,
                SceneAnalyzer.Options(ocr = ocr, barcodes = barcodes, stats = stats),
            ).also { a ->
                if (detect.isNotEmpty()) {
                    val found = ml.detect(bitmap, detect)
                    for (key in found.keys()) a.put(key, found.get(key))
                }
            }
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

    /** Brightness / colour / blink rate of up to 8 regions over a few seconds. */
    private suspend fun doProbe(params: JSONObject, timing: Timing): Reply {
        val arr = params.optJSONArray("rois") ?: throw invalid("rois is required: [{id, x, y, w, h}, ...]")
        if (arr.length() !in 1..BenchOps.MAX_ROIS) throw invalid("rois must have 1..${BenchOps.MAX_ROIS} entries")
        val rois = (0 until arr.length()).map { i ->
            val o = arr.optJSONObject(i) ?: throw invalid("rois[$i] must be an object")
            BenchOps.ProbeRoi(o.optString("id", "roi${i + 1}").ifBlank { "roi${i + 1}" }, parseRect(o, "rois[$i]"))
        }
        val durationMs = (optDouble(params, "duration_s", 5.0).coerceIn(0.5, 30.0) * 1000).toLong()
        val minContrast = optDouble(params, "min_contrast", com.androidcameramcp.agent.vision.SignalAnalyzer.DEFAULT_MIN_CONTRAST)
            .coerceIn(2.0, 200.0)
        val series = params.optBoolean("series", false)
        val t0 = SystemClock.elapsedRealtime()
        val data = withCamera(timing) { bench.probe(rois, durationMs, minContrast, series) }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        return Reply(data, source = "AI probe")
    }

    /** Several live frames tiled into one contact-sheet JPEG. */
    private suspend fun doBurst(params: JSONObject, timing: Timing): Reply {
        val frames = params.optInt("frames", 8).coerceIn(2, 24)
        val fps = optDouble(params, "fps", 5.0).coerceIn(0.5, 15.0)
        val maxDim = params.optInt("max_dimension", 1600).coerceIn(320, 2048)
        val quality = params.optInt("quality", 80).coerceIn(1, 100)
        val crop = parseCrop(params)
        val t0 = SystemClock.elapsedRealtime()
        val follow: (() -> CameraController.CropRect?)? = if (params.optBoolean("target_follow", false) && crop != null) {
            val size = NormRect(crop.x, crop.y, crop.w, crop.h)
            ({ target.centeredCrop(size)?.let { CameraController.CropRect(it.x, it.y, it.w, it.h) } })
        } else {
            null
        }
        val (meta, image) = withCamera(timing) { bench.burst(frames, fps, maxDim, quality, crop, follow) }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        val data = imageMeta(image)
        for (key in meta.keys()) data.put(key, meta.get(key))
        return Reply(data, image, "AI burst")
    }

    /** Wait until a region changes (mode=change) or stays still (mode=stable). */
    private suspend fun doWaitChange(params: JSONObject, timing: Timing): Reply {
        val mode = params.optString("mode", "change").lowercase()
        if (mode in HAND_WAIT_MODES) return doWaitHands(mode, params, timing)
        if (mode != "change" && mode != "stable") {
            throw invalid("mode must be change | stable | hands_clear | gesture | pointing")
        }
        val stable = mode == "stable"
        val roi = if (params.has("x") || params.has("y") || params.has("w") || params.has("h")) {
            parseRect(params, "region")
        } else {
            com.androidcameramcp.agent.vision.NormRect.FULL
        }
        val threshold = optDouble(params, "threshold", if (stable) 0.01 else 0.02).coerceIn(0.001, 1.0)
        val stableMs = (optDouble(params, "stable_s", 1.0).coerceIn(0.2, 30.0) * 1000).toLong()
        val timeoutMs = (optDouble(params, "timeout_s", 20.0).coerceIn(1.0, 60.0) * 1000).toLong()
        val includeImage = params.optBoolean("include_image", true)
        val maxDim = params.optInt("max_dimension", 1280).coerceIn(320, 2048)
        val quality = params.optInt("quality", 80).coerceIn(1, 100)
        val t0 = SystemClock.elapsedRealtime()
        val (meta, image) = withCamera(timing) {
            bench.waitChange(stable, roi, threshold, stableMs, timeoutMs, includeImage, maxDim, quality)
        }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        if (image == null) return Reply(meta, source = "AI wait")
        val data = imageMeta(image)
        for (key in meta.keys()) data.put(key, meta.get(key))
        return Reply(data, image, "AI wait")
    }

    /** Wait on hands with the gesture model: hands_clear | gesture | pointing. */
    private suspend fun doWaitHands(mode: String, params: JSONObject, timing: Timing): Reply {
        val gesture = params.optString("gesture", "Thumb_Up")
        val stableMs = (optDouble(params, "stable_s", if (mode == "pointing") 0.6 else 0.5).coerceIn(0.0, 30.0) * 1000).toLong()
        val timeoutMs = (optDouble(params, "timeout_s", 20.0).coerceIn(1.0, 60.0) * 1000).toLong()
        val includeImage = params.optBoolean("include_image", true)
        val maxDim = params.optInt("max_dimension", 960).coerceIn(320, 1600)
        val quality = params.optInt("quality", 80).coerceIn(1, 100)
        val t0 = SystemClock.elapsedRealtime()
        val (meta, image) = withCamera(timing) {
            ml.waitHands(mode, gesture, stableMs, timeoutMs, includeImage, maxDim, quality)
        }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        if (image == null) return Reply(meta, source = "AI wait")
        val data = imageMeta(image)
        for (key in meta.keys()) data.put(key, meta.get(key))
        return Reply(data, image, "AI wait")
    }

    /** Isolate the object at a point (segmentation model) and replace its background. */
    /** Record a short MP4 clip; reply with a keyframe sheet (the MP4 comes from clip_get). */
    private suspend fun doClip(params: JSONObject, timing: Timing): Reply {
        if (ml.wantsBlur(params)) {
            throw CameraOpException("PRIVACY_BLUR", "Clips are not face-blurred; turn 'always blur faces' off or use camera_burst")
        }
        val seconds = optDouble(params, "seconds", 3.0).coerceIn(0.5, 15.0)
        val fps = params.optInt("fps", 30).coerceIn(5, 30)
        val maxDim = params.optInt("max_dimension", 1280).coerceIn(320, 1920)
        val keyCount = params.optInt("keyframes", 8).coerceIn(2, 16)
        val quality = params.optInt("quality", 80).coerceIn(1, 100)
        val fixed = parseCrop(params)
        val provider: () -> CameraController.CropRect? =
            if (params.optBoolean("target_follow", false) && fixed != null) {
                val size = NormRect(fixed.x, fixed.y, fixed.w, fixed.h)
                ({ target.centeredCrop(size)?.let { CameraController.CropRect(it.x, it.y, it.w, it.h) } ?: fixed })
            } else {
                ({ fixed })
            }
        val t0 = SystemClock.elapsedRealtime()
        val clip = withCamera(timing) { clips.record(seconds, fps, maxDim, keyCount, 640, provider) }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        val sheet = try {
            bench.composeSheet(
                clip.keyframes.map { it.second },
                clip.keyframes.mapIndexed { i, (ms, _) -> "#${i + 1}  +$ms ms" },
                params.optInt("sheet_max_dimension", 1600).coerceIn(480, 2048),
                quality,
            )
        } finally {
            clip.keyframes.forEach { it.second.recycle() }
        }
        val data = imageMeta(sheet)
        data.put("clip_id", clip.id)
        data.put("frames", clip.frames)
        data.put("duration_ms", clip.durationMs)
        data.put("fps", if (clip.durationMs > 0) Math.round((clip.frames - 1) * 10000.0 / clip.durationMs) / 10.0 else 0.0)
        data.put("video_width", clip.width)
        data.put("video_height", clip.height)
        data.put("video_bytes", clip.file.length())
        data.put("keyframe_times_ms", JSONArray(clip.keyframes.map { it.first }))
        data.put("started_at_ms", clip.startedAtMs)
        data.put("mp4_available", gatewayBlob)
        return Reply(data, sheet, "AI clip")
    }

    /** The MP4 of a recorded clip as a blob frame (needs a gateway that announced "blob"). */
    private fun doClipGet(params: JSONObject): Reply {
        if (!gatewayBlob) throw CameraOpException("UNSUPPORTED_CONTROL", "This gateway cannot receive video payloads (no 'blob' support); update the gateway")
        val id = params.optString("clip_id", "")
        val f = clips.file(id) ?: throw invalid("Unknown or expired clip_id '$id'")
        if (f.length() > 19L * 1024 * 1024) throw invalid("Clip is ${f.length() / 1_000_000} MB; record a shorter or smaller clip")
        val bytes = f.readBytes()
        val r = CameraController.CaptureResult(bytes, 0, 0, camera.activeCameraId, mimeType = "video/mp4")
        val data = JSONObject()
            .put("clip_id", id)
            .put("mime_type", "video/mp4")
            .put("payload_type", "video/mp4")
            .put("bytes", bytes.size)
            .put("payload_follows", true)
        // Not kept in the history (it would be stored as an image).
        return Reply(data, r, "AI clip", historyImage = null)
    }

    /** Exact frames of a recorded clip (one image, or a labelled sheet for several). */
    private suspend fun doClipFrames(params: JSONObject, timing: Timing): Reply {
        val id = params.optString("clip_id", "")
        val arr = params.optJSONArray("at_ms") ?: throw invalid("at_ms is required: [ms, ...]")
        if (arr.length() !in 1..16) throw invalid("at_ms must have 1..16 entries")
        val times = (0 until arr.length()).map { arr.getLong(it).coerceAtLeast(0) }
        val maxDim = params.optInt("max_dimension", 960).coerceIn(160, 1920)
        val quality = params.optInt("quality", 85).coerceIn(1, 100)
        val t0 = SystemClock.elapsedRealtime()
        val frames = clips.frames(id, times, maxDim)
        timing.captureMs = SystemClock.elapsedRealtime() - t0
        val image = try {
            if (frames.size == 1) {
                val b = frames[0].second
                val baos = java.io.ByteArrayOutputStream()
                b.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, baos)
                CameraController.CaptureResult(baos.toByteArray(), b.width, b.height, camera.activeCameraId)
            } else {
                bench.composeSheet(frames.map { it.second }, frames.map { "+${it.first} ms" }, maxOf(maxDim, 1280), quality)
            }
        } finally {
            frames.forEach { it.second.recycle() }
        }
        val data = imageMeta(image)
        data.put("clip_id", id)
        data.put("at_ms", JSONArray(times))
        return Reply(data, image, "AI clip frames")
    }

    private suspend fun doTargetSet(params: JSONObject, timing: Timing): Reply {
        val pick: TargetSession.Pick = when {
            params.optBoolean("from_pointing", false) -> TargetSession.Pick.Pointing
            params.optJSONObject("box") != null -> TargetSession.Pick.Box(parseRect(params.getJSONObject("box"), "box"))
            params.optString("label", "").isNotBlank() -> TargetSession.Pick.Label(params.getString("label"))
            else -> TargetSession.Pick.Point(parsePoint(params, "x", "y") ?: throw invalid("give box, x/y, label or from_pointing"))
        }
        val t0 = SystemClock.elapsedRealtime()
        val (status, frame) = withCamera(timing) {
            target.start(pick, params.optBoolean("follow_focus", true), params.optBoolean("resegment", true))
        }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        val image = try {
            if (params.optBoolean("include_image", true)) annotate(frame, status.optJSONObject("box")) else null
        } finally {
            frame.recycle()
        }
        if (image == null) return Reply(status, source = "AI target")
        val data = imageMeta(image)
        for (k in status.keys()) data.put(k, status.get(k))
        return Reply(data, image, "AI target")
    }

    private suspend fun doTargetStatus(params: JSONObject, timing: Timing): Reply {
        val status = target.status()
        if (!params.optBoolean("include_image", false) || !target.active) return Reply(status, source = "AI target")
        val frame = withCamera(timing) { camera.grabBitmap(960) }
        val image = try {
            annotate(frame, status.optJSONObject("box"))
        } finally {
            frame.recycle()
        }
        val data = imageMeta(image)
        for (k in status.keys()) data.put(k, status.get(k))
        return Reply(data, image, "AI target")
    }

    /** JPEG of [frame] (max 960 px) with [box] (normalized) outlined. */
    private suspend fun annotate(frame: android.graphics.Bitmap, box: JSONObject?): CameraController.CaptureResult =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            val s = minOf(1f, 960f / maxOf(frame.width, frame.height))
            val scaled = android.graphics.Bitmap.createScaledBitmap(frame, maxOf(1, (frame.width * s).toInt()), maxOf(1, (frame.height * s).toInt()), true)
            val out = scaled.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
            if (scaled !== frame) scaled.recycle()
            if (box != null) {
                val c = android.graphics.Canvas(out)
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = android.graphics.Color.rgb(255, 40, 40)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = maxOf(3f, out.width / 200f)
                }
                c.drawRect(
                    (box.optDouble("x") * out.width).toFloat(), (box.optDouble("y") * out.height).toFloat(),
                    ((box.optDouble("x") + box.optDouble("w")) * out.width).toFloat(), ((box.optDouble("y") + box.optDouble("h")) * out.height).toFloat(),
                    paint,
                )
            }
            val baos = java.io.ByteArrayOutputStream()
            out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, baos)
            CameraController.CaptureResult(baos.toByteArray(), out.width, out.height, camera.activeCameraId).also { out.recycle() }
        }

    /**
     * Isolate one object (segmentation model) and remove or replace its
     * background. Select it by point (x, y), box {x, y, w, h}, COCO label, or
     * from_pointing (the person points at it, then takes the hand away).
     * Coordinates are full-frame 0..1; crop_* captures only that region.
     */
    private suspend fun doCutout(params: JSONObject, timing: Timing): Reply {
        val crop = parseCrop(params)
        val fromPointing = params.optBoolean("from_pointing", false)
        val label = params.optString("label", "").trim()
        val boxObj = params.optJSONObject("box")
        val background = params.optString("background", if (gatewayBlob) "transparent" else "white").lowercase()
        if (background !in listOf("transparent", "white", "black", "blur", "dim")) {
            throw invalid("background must be transparent | white | black | blur | dim")
        }
        val tight = params.optBoolean("tight", true)
        val maxDim = params.optInt("max_dimension", 2048).let { if (it <= 0) 0 else it.coerceIn(320, 8192) }
        val feather = params.optInt("feather_px", 1).coerceIn(0, 20)
        val refine = params.optBoolean("refine", true)
        val quality = params.optInt("quality", 92).coerceIn(1, 100)
        val still = params.optBoolean("still", true)

        // Frame coordinates -> coordinates of the captured region.
        fun toLocal(p: NormPoint): NormPoint = crop?.clamped()?.let { c ->
            val lx = (p.x - c.x) / c.w
            val ly = (p.y - c.y) / c.h
            if (lx !in 0f..1f || ly !in 0f..1f) throw invalid("the selection must lie inside the crop region")
            NormPoint(lx, ly)
        } ?: p

        val t0 = SystemClock.elapsedRealtime()
        var pointedAt: NormPoint? = null
        val selection: MlOps.CutSelection = when {
            fromPointing -> {
                val (meta, _) = withCamera(timing) {
                    ml.waitHands("pointing", "", 600, (optDouble(params, "pointing_timeout_s", 20.0) * 1000).toLong(), false, 960, 80)
                }
                val pt = meta.optJSONObject("point")
                    ?: throw CameraOpException("REQUEST_TIMEOUT", "No pointing finger seen; point at the object with the index finger and hold still")
                pointedAt = NormPoint(pt.getDouble("x").toFloat(), pt.getDouble("y").toFloat())
                // Let the hand leave so it is not part of the object.
                withCamera(timing) { ml.waitHands("hands_clear", "", 400, 8_000, false, 640, 70) }
                MlOps.CutSelection.Point(toLocal(pointedAt!!))
            }
            boxObj != null -> {
                val b = parseRect(boxObj, "box")
                val a = toLocal(NormPoint(b.x, b.y))
                val z = toLocal(NormPoint(b.x + b.w, b.y + b.h))
                MlOps.CutSelection.Box(NormRect(a.x, a.y, z.x - a.x, z.y - a.y))
            }
            label.isNotEmpty() -> MlOps.CutSelection.Label(label)
            else -> MlOps.CutSelection.Point(
                toLocal(parsePoint(params, "x", "y") ?: throw invalid("give x/y, box, label or from_pointing"))
            )
        }

        val jpeg = withCamera(timing) {
            if (still) {
                camera.capture(95, null, null, crop = crop).jpeg
            } else {
                val bmp = camera.grabBitmap(if (maxDim > 0) maxDim else 1280, crop)
                try {
                    java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
                } finally {
                    bmp.recycle()
                }
            }
        }
        timing.captureMs = SystemClock.elapsedRealtime() - t0 - timing.queueMs
        val t1 = SystemClock.elapsedRealtime()
        val (meta, image) = ml.cutout(jpeg, selection, background, tight, maxDim, feather, refine, gatewayBlob, quality)
        timing.encodeMs = SystemClock.elapsedRealtime() - t1
        pointedAt?.let { meta.put("pointed_at", JSONObject().put("x", it.x.toDouble()).put("y", it.y.toDouble())) }
        crop?.clamped()?.let { c ->
            val b = meta.getJSONObject("object_box")
            meta.put(
                "object_box_frame",
                JSONObject()
                    .put("x", c.x + b.getDouble("x") * c.w)
                    .put("y", c.y + b.getDouble("y") * c.h)
                    .put("w", b.getDouble("w") * c.w)
                    .put("h", b.getDouble("h") * c.h),
            )
        }
        val data = imageMeta(image)
        for (key in meta.keys()) data.put(key, meta.get(key))
        return Reply(data, image, "AI cutout")
    }

    /**
     * Pixelate faces in an outgoing image when the request asks for
     * privacy_blur or "always blur faces" is on. Fails closed: if blurring
     * was asked for and cannot run, the command fails instead of leaking.
     */
    private suspend fun maybeBlurFaces(params: JSONObject, reply: Reply): Reply {
        val img = reply.image ?: return reply
        if (!ml.wantsBlur(params)) return reply
        if (img.mimeType == "video/mp4") {
            throw CameraOpException("PRIVACY_BLUR", "Video cannot be face-blurred; turn 'always blur faces' off to fetch clips")
        }
        val (jpeg, count) = ml.blurFaces(img.jpeg, 90, png = img.mimeType == "image/png")
        val blurred = img.copy(jpeg = jpeg)
        reply.data.put("faces_blurred", count)
        reply.data.put("bytes", jpeg.size)
        return Reply(reply.data, blurred, reply.source, historyImage = blurred)
    }

    /** A normalized upright rectangle {x, y, w, h}, each in 0..1. */
    private fun parseRect(o: JSONObject, what: String): com.androidcameramcp.agent.vision.NormRect {
        if (!o.has("x") || !o.has("y") || !o.has("w") || !o.has("h")) throw invalid("$what needs x, y, w, h (0..1)")
        val x = o.getDouble("x")
        val y = o.getDouble("y")
        val w = o.getDouble("w")
        val h = o.getDouble("h")
        if (listOf(x, y, w, h).any { it.isNaN() } || x < 0 || y < 0 || w <= 0 || h <= 0 || x + w > 1.0001 || y + h > 1.0001) {
            throw invalid("$what must lie within the image: 0 <= x, y and x + w, y + h <= 1")
        }
        return com.androidcameramcp.agent.vision.NormRect(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat())
    }

    private fun optDouble(params: JSONObject, key: String, default: Double): Double =
        params.optDouble(key, default).let { if (it.isNaN()) default else it }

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
        put("mime_type", r.mimeType)
        if (r.mimeType != "image/jpeg") put("payload_type", r.mimeType)
        put("width", r.width)
        put("height", r.height)
        put("camera_id", r.cameraId ?: JSONObject.NULL)
        put("bytes", r.jpeg.size)
        put("payload_follows", true)
        put("captured_at_ms", System.currentTimeMillis() - r.encodeMs)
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
                if (image.mimeType == "image/jpeg") {
                    client.sendJsonThenJpeg(responseJson(requestId, reply.data), image.jpeg)
                } else {
                    client.sendJsonThenBlob(responseJson(requestId, reply.data), image.jpeg)
                }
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
        "probe" -> "AI probe"
        "burst" -> "AI burst"
        "wait_change" -> "AI wait"
        "ml" -> "AI models"
        "cutout" -> "AI cutout"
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
            "probe" -> data.optString("summary", "").ifEmpty { null }
            "burst" -> "${data.optInt("frames")} frames"
            "wait_change" -> "${data.optString("reason")} after ${data.optLong("elapsed_ms")} ms"
            "cutout" -> "cut-out ${data.optString("background")}, area ${data.optDouble("area_fraction")}"
            "ml" -> "tier ${data.optString("tier")}"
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
        private val HAND_WAIT_MODES = setOf("hands_clear", "gesture", "pointing")
        private val TARGET_ACTIONS = setOf("capture", "preview_frame", "analyze", "burst", "wait_change", "cutout", "clip")
    }
}
// placeholder - will use edit instead
