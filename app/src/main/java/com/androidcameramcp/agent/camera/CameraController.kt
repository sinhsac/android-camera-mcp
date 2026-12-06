package com.androidcameramcp.agent.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.SystemClock
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.TorchState
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.RoiMapper
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A camera operation failed with a protocol error code. */
class CameraOpException(val code: String, message: String) : Exception(message)

/** What one camera (CameraX logical camera) supports. */
data class CameraCaps(
    val id: String,
    val facing: String,
    val hasFlash: Boolean,
    val zoomMin: Float,
    val zoomMax: Float,
    val exposureMin: Int,
    val exposureMax: Int,
    val exposureStep: Double,
    val autofocus: Boolean,
    val manualFocus: Boolean,
    val minFocusDiopters: Float,
    val focalLengthsMm: List<Float>,
    val maxJpegWidth: Int,
    val maxJpegHeight: Int,
    /** MANUAL_SENSOR with ISO and exposure-time ranges: manual ISO / shutter. */
    val manualExposure: Boolean = false,
    val isoMin: Int = 0,
    val isoMax: Int = 0,
    val exposureTimeMinNs: Long = 0,
    val exposureTimeMaxNs: Long = 0,
    val aeLock: Boolean = false,
    val awbLock: Boolean = false,
    val antibandingModes: List<String> = emptyList(),
    /** Number of AF regions; > 0 means focus can be placed on a point. */
    val afRegions: Int = 0,
) {
    val focusPoint: Boolean get() = autofocus && afRegions > 0

    val controls: List<String>
        get() = buildList {
            if (zoomMax > zoomMin) add("zoom")
            if (hasFlash) {
                add("torch")
                add("flash")
            }
            if (autofocus) add("autofocus")
            if (focusPoint) add("focus_point")
            if (manualFocus) add("manual_focus")
            if (exposureMax > exposureMin) add("exposure")
            if (manualExposure) add("manual_exposure")
            if (aeLock) add("ae_lock")
            if (awbLock) add("awb_lock")
            if (antibandingModes.size > 1) add("antibanding")
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("facing", facing)
        put("controls", JSONArray(controls))
        put("flash", hasFlash)
        put("zoom_range", JSONObject().put("min", zoomMin.toDouble()).put("max", zoomMax.toDouble()))
        put(
            "exposure_compensation_range",
            JSONObject().put("min", exposureMin).put("max", exposureMax).put("step_ev", exposureStep),
        )
        put("autofocus", autofocus)
        put("manual_focus", manualFocus)
        put("focal_lengths_mm", JSONArray(focalLengthsMm.map { it.toDouble() }))
        put("max_jpeg_width", maxJpegWidth)
        put("max_jpeg_height", maxJpegHeight)
        put("focus_point", focusPoint)
        put("manual_exposure", manualExposure)
        if (manualExposure) {
            put("iso_range", isoRangeJson())
            put("exposure_time_range_ns", exposureTimeRangeJson())
        }
        put("ae_lock", aeLock)
        put("awb_lock", awbLock)
        put("antibanding_modes", JSONArray(antibandingModes))
    }

    fun isoRangeJson(): JSONObject = JSONObject().put("min", isoMin).put("max", isoMax)

    fun exposureTimeRangeJson(): JSONObject =
        JSONObject().put("min", exposureTimeMinNs).put("max", exposureTimeMaxNs)
}

/** Requested change to exposure-related settings; null fields are left as they are. */
data class ExposureRequest(
    /** auto | manual. Omitted with iso or exposure time set means manual. */
    val mode: String? = null,
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    val aeLock: Boolean? = null,
    val awbLock: Boolean? = null,
    /** off | 50hz | 60hz | auto */
    val antibanding: String? = null,
)

/**
 * CameraX wrapper with per-camera capability discovery and controls.
 *
 * Two use cases are bound:
 * - ImageCapture for full-quality stills.
 * - ImageAnalysis (~1280x960 YUV) for fast preview frames and streaming. If a
 *   camera cannot run both, it falls back to ImageCapture only and preview
 *   frames are reported as unavailable.
 *
 * Camera ids are CameraX/Camera2 logical camera ids. Only cameras that CameraX
 * can open are reported, so every reported id can actually be selected.
 * Lifecycle and control calls must come from the main thread.
 *
 * [closeIdle] closes the camera to save power while no one uses it; the next
 * [ensureStarted] opens it again with the same settings.
 */
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class CameraController(
    private val context: Context,
    private val executor: Executor,
    private val onCameraError: (String) -> Unit = {},
    /** Called with true when a camera is bound and false when it is closed. */
    private val onOpenChanged: (Boolean) -> Unit = {},
) {
    private val tag = "Camera"
    private var provider: ProcessCameraProvider? = null
    private var lifecycleOwner: LifecycleOwner? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    @Volatile private var imageAnalysis: ImageAnalysis? = null
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "camera-frames")
    }
    private var flashMode: Int = ImageCapture.FLASH_MODE_OFF
    @Volatile private var targetRotation: Int = Surface.ROTATION_0
    private var orientationListener: OrientationEventListener? = null

    /** One-shot frame request (preview_frame). Runs on the analysis thread. */
    private val pendingGrab = AtomicReference<((ImageProxy) -> Unit)?>(null)

    /** Continuous frame consumer while streaming. Runs on the analysis thread. */
    @Volatile private var frameSink: ((ImageProxy) -> Unit)? = null

    @Volatile var activeCameraId: String? = null
        private set

    /**
     * True when the active camera delivers live frames (preview_frame / stream).
     * While the camera is closed to save power, this is what it did when last open.
     */
    val previewFramesAvailable: Boolean
        get() = imageAnalysis != null ||
            (camera == null && activeCameraId?.let { liveFramesByCamera[it] } == true)

    /** Whether each camera delivered live frames when it was last bound. */
    private val liveFramesByCamera = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** True while a camera is bound (open or opening). */
    val isOpen: Boolean get() = camera != null

    /** True while something reads live frames outside a command (stream, tracked target). */
    val hasFrameUsers: Boolean
        get() = frameSink != null || frameListeners.isNotEmpty() || pendingGrab.get() != null

    /** Set by [closeIdle] until the camera has opened again. */
    @Volatile private var closedForIdle = false

    /** True while manual ISO / shutter is applied (brightness then means light emitted, not scene exposure). */
    val manualExposureActive: Boolean get() = sensorOptions.manualExposure

    /**
     * Camera2 request options this app sets on top of CameraX. They are kept
     * here and always applied together, so changing exposure does not drop a
     * manual focus distance (and the other way round).
     */
    private data class SensorOptions(
        val focusDiopters: Float? = null,
        val iso: Int? = null,
        val exposureTimeNs: Long? = null,
        val aeLock: Boolean = false,
        val awbLock: Boolean = false,
        val antibanding: Int? = null,
    ) {
        val manualExposure: Boolean get() = iso != null && exposureTimeNs != null
        fun isEmpty(): Boolean = this == SensorOptions()
    }

    // Control state; touched from the main thread only (like all control calls).
    private var sensorOptions = SensorOptions()
    private var sensorOptionsCameraId: String? = null
    private var focusMode = "continuous"
    private var focusPoint: NormPoint? = null
    private var focusDistance: Float? = null

    // CameraX forgets these when the camera closes; they are put back when the
    // same camera opens again and dropped when another camera is selected.
    private var wantedZoom: Float? = null
    private var wantedEv: Int? = null
    private var wantedTorch = false

    // Last values the camera reported for a frame (auto or manual).
    @Volatile private var measuredIso: Int? = null
    @Volatile private var measuredExposureNs: Long? = null
    @Volatile private var measuredFocusDiopters: Float? = null
    @Volatile private var measuredAeState: Int? = null
    @Volatile private var measuredAfState: Int? = null

    private val resultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)?.let { measuredIso = it }
            result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)?.let { measuredExposureNs = it }
            result.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE)?.let { measuredFocusDiopters = it }
            result.get(android.hardware.camera2.CaptureResult.CONTROL_AE_STATE)?.let { measuredAeState = it }
            result.get(android.hardware.camera2.CaptureResult.CONTROL_AF_STATE)?.let { measuredAfState = it }
        }
    }

    /**
     * Normalized crop rectangle in upright image coordinates (0..1).
     * x/y = top-left; w/h = size. Applied on-device before JPEG encode so the
     * gateway only receives the region of interest.
     */
    data class CropRect(
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
    ) {
        fun clamped(): CropRect {
            val cx = x.coerceIn(0f, 0.99f)
            val cy = y.coerceIn(0f, 0.99f)
            val cw = w.coerceIn(0.02f, 1f - cx)
            val ch = h.coerceIn(0.02f, 1f - cy)
            return CropRect(cx, cy, cw, ch)
        }
    }

    data class CaptureResult(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val cameraId: String?,
        val captureMs: Long = 0,
        val encodeMs: Long = 0,
        /** Applied crop in upright normalized coords, if any. */
        val crop: CropRect? = null,
        /** image/jpeg (sent as a JPEG frame) or image/png / video/mp4 (sent as a blob frame). */
        val mimeType: String = "image/jpeg",
    )

    /** Extra per-frame consumers (probe, wait, burst) that run next to a stream. */
    private val frameListeners = java.util.concurrent.CopyOnWriteArrayList<(ImageProxy) -> Unit>()

    private val analyzer = ImageAnalysis.Analyzer { image ->
        try {
            runHandler { pendingGrab.getAndSet(null)?.invoke(image) }
            frameSink?.let { sink -> runHandler { sink(image) } }
            for (listener in frameListeners) runHandler { listener(image) }
        } finally {
            image.close()
        }
    }

    /** One failing frame consumer must not starve the others. */
    private inline fun runHandler(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            TraceLog.e(tag, "Frame handler failed", t)
        }
    }

    // ---- Lifecycle ----

    suspend fun start(owner: LifecycleOwner) {
        lifecycleOwner = owner
        ensureStarted()
        startOrientationListener()
    }

    /** Bind the camera if it is not bound (e.g. after an earlier failure). */
    suspend fun ensureStarted() {
        if (camera != null && stuckForMs() > STUCK_MS) {
            needsProviderReset = true
            invalidate("camera stuck in ${lastStateType} for ${stuckForMs() / 1000}s")
        }
        if (needsProviderReset) resetProvider()
        if (camera != null) return
        val owner = lifecycleOwner
            ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera not started")
        val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
        val id = activeCameraId?.takeIf { wanted -> p.availableCameraInfos.any { idOf(it) == wanted } }
            ?: defaultCameraId(p)
            ?: throw CameraOpException(CAMERA_UNAVAILABLE, "No usable camera found")
        open(p, owner, id)
    }

    /** Bind [id], put back the settings CameraX forgot, and wait for exposure and focus. */
    private suspend fun open(p: ProcessCameraProvider, owner: LifecycleOwner, id: String) {
        val afterIdle = closedForIdle
        clearMeasured() // values from the previous session would look settled
        try {
            bindTo(p, owner, id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A bad camera_id stays INVALID_ARGUMENT; only a failed open gets the hint.
            val badArgument = e is CameraOpException && e.code == INVALID_ARGUMENT
            if (!afterIdle || badArgument) throw e
            throw reopenFailed(e.message)
        }
        restoreControls(id)
        awaitSettled(afterIdle)
        closedForIdle = false
    }

    private fun reopenFailed(detail: String?) = CameraOpException(
        CAMERA_UNAVAILABLE,
        "The camera was closed to save power and could not open again ($detail). " +
            "If this keeps happening, set 'Close camera when idle' to Never in the app's Settings.",
    )

    /**
     * Close the camera to save power while no one uses it. Settings, the
     * selected camera and the provider stay; the next [ensureStarted] opens
     * the camera again and puts the settings back.
     */
    fun closeIdle(reason: String) {
        val cam = camera ?: return
        val owner = lifecycleOwner
        if (owner != null) cam.cameraInfo.cameraState.removeObservers(owner)
        imageAnalysis?.clearAnalyzer()
        try {
            provider?.unbindAll()
        } catch (e: Exception) {
            TraceLog.w(tag, "unbindAll failed", e)
        }
        camera = null
        imageCapture = null
        imageAnalysis = null
        transitionalSince = 0L
        clearMeasured()
        closedForIdle = true
        TraceLog.i(tag, "Camera closed ($reason); it opens again on the next command")
        onOpenChanged(false)
    }

    private fun clearMeasured() {
        measuredIso = null
        measuredExposureNs = null
        measuredFocusDiopters = null
        measuredAeState = null
        measuredAfState = null
        lastStateError = null
    }

    fun stop() {
        orientationListener?.disable()
        orientationListener = null
        frameSink = null
        frameListeners.clear()
        pendingGrab.set(null)
        val owner = lifecycleOwner
        camera?.let { cam ->
            try {
                if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(false)
            } catch (_: Exception) {
            }
            if (owner != null) cam.cameraInfo.cameraState.removeObservers(owner)
        }
        imageAnalysis?.clearAnalyzer()
        provider?.unbindAll()
        val wasOpen = camera != null
        camera = null
        imageCapture = null
        imageAnalysis = null
        TraceLog.i(tag, "Camera closed")
        if (wasOpen) onOpenChanged(false)
    }

    /** Free the frame thread. Call once, when the owner is destroyed. */
    fun release() {
        analysisExecutor.shutdown()
    }

    /**
     * Drop the current binding so the next command reopens the camera.
     * Used when the camera stops answering.
     */
    fun invalidate(reason: String) {
        TraceLog.w(tag, "Reopening camera on next command: $reason")
        // A rebind reuses CameraX's internal camera object. If that object is
        // wedged (e.g. the camera HAL restarted while it was opening), only a
        // fresh CameraX instance recovers, so reset the provider as well.
        if (stuckForMs() > 0) needsProviderReset = true
        val owner = lifecycleOwner
        camera?.let { cam -> if (owner != null) cam.cameraInfo.cameraState.removeObservers(owner) }
        imageAnalysis?.clearAnalyzer()
        try {
            provider?.unbindAll()
        } catch (e: Exception) {
            TraceLog.w(tag, "unbindAll failed", e)
        }
        val wasOpen = camera != null
        camera = null
        imageCapture = null
        imageAnalysis = null
        if (wasOpen) onOpenChanged(false)
    }

    // ---- Recovery from a wedged CameraX camera ----

    /** Last public camera state and since when (elapsedRealtime) it is OPENING/CLOSING; 0 otherwise. */
    @Volatile private var lastStateType: CameraState.Type? = null
    @Volatile private var transitionalSince = 0L
    @Volatile private var needsProviderReset = false
    /** The last camera error since the camera was bound, e.g. "disabled by policy". */
    @Volatile private var lastStateError: String? = null

    private fun stuckForMs(): Long {
        val since = transitionalSince
        return if (since == 0L) 0L else SystemClock.elapsedRealtime() - since
    }

    private fun noteState(type: CameraState.Type) {
        lastStateType = type
        if (type == CameraState.Type.OPENING || type == CameraState.Type.CLOSING) {
            if (transitionalSince == 0L) transitionalSince = SystemClock.elapsedRealtime()
        } else {
            transitionalSince = 0L
        }
    }

    /**
     * Shut down CameraX completely so the next bind creates new internal
     * camera objects. Used after a camera got stuck opening/closing, which a
     * normal unbind/rebind cannot clear. Settings stay as they are.
     */
    private suspend fun resetProvider() {
        needsProviderReset = false
        val p = provider ?: return
        TraceLog.w(tag, "Restarting CameraX (camera was stuck)")
        try {
            p.unbindAll()
            @Suppress("VisibleForTests")
            p.shutdownAsync().await()
        } catch (e: Exception) {
            TraceLog.w(tag, "CameraX shutdown failed: ${e.message}")
        }
        provider = null
        camera = null
        imageCapture = null
        imageAnalysis = null
        transitionalSince = 0L
    }

    fun setFrameSink(sink: ((ImageProxy) -> Unit)?) {
        frameSink = sink
    }

    /**
     * Receive every live frame on the analysis thread until the returned
     * handle is closed. The frame is closed by the caller; do not keep it.
     */
    fun addFrameListener(listener: (ImageProxy) -> Unit): AutoCloseable {
        frameListeners.add(listener)
        return AutoCloseable { frameListeners.remove(listener) }
    }

    private fun startOrientationListener() {
        if (orientationListener != null) return
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return // lying flat: keep last
                val rotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation != targetRotation) {
                    targetRotation = rotation
                    imageCapture?.targetRotation = rotation
                    imageAnalysis?.targetRotation = rotation
                }
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        orientationListener = listener
    }

    private fun bindTo(p: ProcessCameraProvider, owner: LifecycleOwner, id: String) {
        val info = p.availableCameraInfos.firstOrNull { idOf(it) == id }
            ?: throw CameraOpException(
                INVALID_ARGUMENT,
                "Unknown camera_id '$id'. Available: ${p.availableCameraInfos.map { idOf(it) }}",
            )
        val t0 = SystemClock.elapsedRealtime()

        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        imageAnalysis?.clearAnalyzer()
        p.unbindAll()
        camera = null
        imageCapture = null
        imageAnalysis = null

        val icBuilder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(95)
            .setFlashMode(if (info.hasFlashUnit()) flashMode else ImageCapture.FLASH_MODE_OFF)
            .setTargetRotation(targetRotation)
        Camera2Interop.Extender(icBuilder).setSessionCaptureCallback(resultCallback)
        val ic = icBuilder.build()
        val iaBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            ANALYSIS_SIZE,
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                        )
                    )
                    .build()
            )
            .setTargetRotation(targetRotation)
        Camera2Interop.Extender(iaBuilder).setSessionCaptureCallback(resultCallback)
        val ia = iaBuilder.build()
        val selector = CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { idOf(it) == id } }
            .build()

        val cam = try {
            ia.setAnalyzer(analysisExecutor, analyzer)
            p.bindToLifecycle(owner, selector, ic, ia).also { imageAnalysis = ia }
        } catch (e: Exception) {
            // Some cameras cannot run stills and a YUV stream together.
            TraceLog.w(tag, "Camera $id: live frames unavailable (${e.message}); stills only")
            ia.clearAnalyzer()
            p.unbindAll()
            p.bindToLifecycle(owner, selector, ic)
        }

        var lastType: CameraState.Type? = null
        transitionalSince = 0L
        lastStateError = null
        cam.cameraInfo.cameraState.observe(owner) { state ->
            noteState(state.type)
            if (state.type != lastType) {
                lastType = state.type
                TraceLog.d(tag, "Camera $id state ${state.type}")
            }
            state.error?.let { err ->
                val msg = "Camera $id error: ${errorName(err.code)}"
                // CameraX retries recoverable errors while OPENING; CLOSED or
                // PENDING_OPEN with an error means the camera is not coming.
                if (state.type == CameraState.Type.CLOSED || state.type == CameraState.Type.PENDING_OPEN) {
                    lastStateError = errorName(err.code)
                }
                TraceLog.w(tag, msg, err.cause)
                onCameraError(msg)
            }
            if (state.type == CameraState.Type.OPEN) lastStateError = null
        }
        camera = cam
        imageCapture = ic
        activeCameraId = id
        liveFramesByCamera[id] = imageAnalysis != null
        restoreSensorOptions(cam, id)
        onOpenChanged(true)
        val res = imageAnalysis?.resolutionInfo?.resolution
        TraceLog.i(
            tag,
            "Camera $id bound in ${SystemClock.elapsedRealtime() - t0} ms" +
                (res?.let { ", live frames ${it.width}x${it.height}" } ?: ", stills only"),
        )
    }

    private fun errorName(code: Int): String = when (code) {
        CameraState.ERROR_CAMERA_IN_USE -> "in use by another app"
        CameraState.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open"
        CameraState.ERROR_OTHER_RECOVERABLE_ERROR -> "recoverable error"
        CameraState.ERROR_STREAM_CONFIG -> "stream configuration failed"
        CameraState.ERROR_CAMERA_DISABLED -> "disabled by policy"
        CameraState.ERROR_CAMERA_FATAL_ERROR -> "fatal error"
        CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "do-not-disturb blocks camera"
        else -> "code $code"
    }

    private fun defaultCameraId(p: ProcessCameraProvider): String? {
        val infos = p.availableCameraInfos
        val back = infos.firstOrNull { describe(it).facing == "back" }
        return idOf(back ?: infos.firstOrNull() ?: return null)
    }

    private fun idOf(info: CameraInfo): String = Camera2CameraInfo.from(info).cameraId

    private fun requireCamera(): Camera =
        camera ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera is not open")

    // ---- Capabilities ----

    fun cameras(): List<CameraCaps> = provider?.availableCameraInfos.orEmpty().map { describe(it) }

    fun activeCaps(): CameraCaps? = camera?.let { describe(it.cameraInfo) }

    fun capabilities(): JSONObject {
        val all = cameras()
        val active = all.firstOrNull { it.id == activeCameraId }
        return JSONObject().apply {
            put("camera_ids", JSONArray(all.map { it.id }))
            put("cameras", JSONArray(all.map { it.toJson() }))
            put("active_camera_id", activeCameraId ?: JSONObject.NULL)
            put("image_formats", JSONArray(listOf("jpeg")))
            put("preview_frames", previewFramesAvailable)
            // Top-level controls/ranges describe the active camera only.
            put("controls", JSONArray(active?.controls.orEmpty()))
            if (active != null) {
                val a = active.toJson()
                put("zoom_range", a.get("zoom_range"))
                put("exposure_compensation_range", a.get("exposure_compensation_range"))
                if (active.manualExposure) {
                    put("iso_range", active.isoRangeJson())
                    put("exposure_time_range_ns", active.exposureTimeRangeJson())
                }
                put("max_jpeg_width", active.maxJpegWidth)
                put("max_jpeg_height", active.maxJpegHeight)
            }
        }
    }

    private fun describe(info: CameraInfo): CameraCaps {
        val c2 = Camera2CameraInfo.from(info)
        fun <T> ch(key: CameraCharacteristics.Key<T>): T? = try {
            c2.getCameraCharacteristic(key)
        } catch (e: Exception) {
            null
        }

        val facing = when (ch(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
            else -> "unknown"
        }

        var zoomMin = 1f
        var zoomMax = ch(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ch(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                zoomMin = it.lower
                zoomMax = it.upper
            }
        }

        val ae = ch(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = ch(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: 0.0
        val afModes = ch(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val autofocus = afModes.any {
            it == CameraCharacteristics.CONTROL_AF_MODE_AUTO ||
                it == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        val minFocus = ch(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val reqCaps = ch(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val manualFocus = minFocus > 0f &&
            reqCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val maxSize = ch(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.maxByOrNull { it.width.toLong() * it.height }
        val isoRange = ch(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposureTimeRange = ch(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val manualExposure = isoRange != null && exposureTimeRange != null &&
            reqCaps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

        return CameraCaps(
            id = c2.cameraId,
            facing = facing,
            hasFlash = info.hasFlashUnit(),
            zoomMin = zoomMin,
            zoomMax = zoomMax,
            exposureMin = ae?.lower ?: 0,
            exposureMax = ae?.upper ?: 0,
            exposureStep = aeStep,
            autofocus = autofocus,
            manualFocus = manualFocus,
            minFocusDiopters = minFocus,
            focalLengthsMm = ch(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty(),
            maxJpegWidth = maxSize?.width ?: 0,
            maxJpegHeight = maxSize?.height ?: 0,
            manualExposure = manualExposure,
            isoMin = isoRange?.lower ?: 0,
            isoMax = isoRange?.upper ?: 0,
            exposureTimeMinNs = exposureTimeRange?.lower ?: 0L,
            exposureTimeMaxNs = exposureTimeRange?.upper ?: 0L,
            aeLock = ch(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: false,
            awbLock = ch(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: false,
            antibandingModes = ch(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
                ?.toList()
                ?.mapNotNull { SensorFormat.antibandingName(it) }
                .orEmpty(),
            afRegions = ch(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
        )
    }

    // ---- Controls ----

    suspend fun selectCamera(cameraId: String) {
        val owner = lifecycleOwner ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera not started")
        val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
        if (cameraId == activeCameraId && camera != null) return
        open(p, owner, cameraId)
    }

    /** @return the zoom ratio actually applied. */
    suspend fun setZoom(ratio: Float): Float {
        val cam = requireCamera()
        val state = cam.cameraInfo.zoomState.value
        if (state == null || state.maxZoomRatio <= state.minZoomRatio) {
            if (ratio == 1f) return 1f
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no zoom")
        }
        val clamped = ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        cam.cameraControl.setZoomRatio(clamped).awaitSafely()
        wantedZoom = clamped
        return clamped
    }

    suspend fun setTorch(enabled: Boolean) {
        val cam = requireCamera()
        if (!cam.cameraInfo.hasFlashUnit()) {
            if (!enabled) return
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no flash/torch")
        }
        cam.cameraControl.enableTorch(enabled).awaitSafely()
        wantedTorch = enabled
    }

    fun setFlashMode(mode: String) {
        val newMode = when (mode.lowercase()) {
            "off" -> ImageCapture.FLASH_MODE_OFF
            "on" -> ImageCapture.FLASH_MODE_ON
            "auto" -> ImageCapture.FLASH_MODE_AUTO
            else -> throw CameraOpException(INVALID_ARGUMENT, "flash mode must be off | auto | on")
        }
        val cam = requireCamera()
        if (newMode != ImageCapture.FLASH_MODE_OFF && !cam.cameraInfo.hasFlashUnit()) {
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no flash")
        }
        flashMode = newMode
        imageCapture?.flashMode = newMode
    }

    /**
     * continuous: default CameraX continuous AF.
     * auto: one AF scan at the center, or at [point] (upright 0..1 coords).
     *   With a point, exposure is metered there too and the focus is held
     *   until the next setFocus call (good for a fixed bench rig).
     * manual: fixed focus. distance 0.0 = infinity ... 1.0 = closest focus distance.
     */
    suspend fun setFocus(mode: String, distance: Float?, point: NormPoint? = null): JSONObject {
        val cam = requireCamera()
        val caps = describe(cam.cameraInfo)
        return when (mode.lowercase()) {
            "continuous" -> {
                sensorOptions = sensorOptions.copy(focusDiopters = null)
                applySensorOptions(cam)
                cam.cameraControl.cancelFocusAndMetering().awaitSafely()
                focusMode = "continuous"
                focusPoint = null
                focusDistance = null
                JSONObject().put("mode", "continuous")
            }
            "auto" -> {
                if (!caps.autofocus) {
                    throw CameraOpException(UNSUPPORTED_CONTROL, "Camera ${caps.id} has no autofocus")
                }
                if (point != null && !caps.focusPoint) {
                    throw CameraOpException(UNSUPPORTED_CONTROL, "Camera ${caps.id} cannot focus on a chosen point")
                }
                sensorOptions = sensorOptions.copy(focusDiopters = null)
                applySensorOptions(cam)
                val action = if (point == null) {
                    val center = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                    FocusMeteringAction.Builder(center, FocusMeteringAction.FLAG_AF)
                        .setAutoCancelDuration(5, TimeUnit.SECONDS)
                        .build()
                } else {
                    FocusMeteringAction.Builder(
                        meteringPoint(cam, point),
                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                    ).disableAutoCancel().build()
                }
                val result = cam.cameraControl.startFocusAndMetering(action).awaitSafely(5_000)
                focusMode = "auto"
                focusPoint = point
                focusDistance = null
                JSONObject().apply {
                    put("mode", "auto")
                    put("focused", result?.isFocusSuccessful ?: false)
                    if (point != null) {
                        put("point", pointJson(point))
                        put("held", true)
                    }
                }
            }
            "manual" -> {
                if (!caps.manualFocus) {
                    throw CameraOpException(
                        UNSUPPORTED_CONTROL,
                        "Camera ${caps.id} does not support manual focus distance",
                    )
                }
                val d = distance?.coerceIn(0f, 1f)
                    ?: throw CameraOpException(INVALID_ARGUMENT, "manual focus needs distance 0.0-1.0")
                val diopters = d * caps.minFocusDiopters
                cam.cameraControl.cancelFocusAndMetering().awaitSafely()
                sensorOptions = sensorOptions.copy(focusDiopters = diopters)
                applySensorOptions(cam)
                focusMode = "manual"
                focusPoint = null
                focusDistance = d
                JSONObject()
                    .put("mode", "manual")
                    .put("distance", d.toDouble())
                    .put("diopters", diopters.toDouble())
            }
            else -> throw CameraOpException(INVALID_ARGUMENT, "focus mode must be continuous | auto | manual")
        }
    }

    /** The focus mode set by the last setFocus call, to put back after a one-shot change. */
    data class FocusState(val mode: String, val point: NormPoint?, val distance: Float?)

    fun focusState(): FocusState = FocusState(focusMode, focusPoint, focusDistance)

    /** Put back a [focusState] snapshot (re-runs the AF scan for "auto"). */
    suspend fun restoreFocus(state: FocusState) {
        when (state.mode) {
            "manual" -> setFocus("manual", state.distance)
            "auto" -> setFocus("auto", null, state.point)
            else -> setFocus("continuous", null)
        }
    }

    /** Autofocus and focus-at-a-point support of the open camera. */
    fun focusSupport(): Pair<Boolean, Boolean> {
        val caps = describe(requireCamera().cameraInfo)
        return caps.autofocus to caps.focusPoint
    }

    /** Metering point for an upright 0..1 point, relative to a bound use case's buffer. */
    private fun meteringPoint(cam: Camera, point: NormPoint): androidx.camera.core.MeteringPoint {
        val rotation = cam.cameraInfo.getSensorRotationDegrees(targetRotation)
        val p = RoiMapper.uprightToBuffer(point, rotation)
        val useCase: UseCase? = imageAnalysis ?: imageCapture
        val factory = if (useCase != null) {
            SurfaceOrientedMeteringPointFactory(1f, 1f, useCase)
        } else {
            SurfaceOrientedMeteringPointFactory(1f, 1f)
        }
        return factory.createPoint(p.x, p.y)
    }

    /**
     * Manual ISO / shutter, AE / AWB lock and anti-banding. Fields left null in
     * [req] keep their current value. A manual exposure with only one of ISO or
     * shutter given takes the other from the last frame the camera reported.
     */
    suspend fun configureExposure(req: ExposureRequest): JSONObject {
        val cam = requireCamera()
        val caps = describe(cam.cameraInfo)
        val mode = req.mode?.trim()?.lowercase()
        if (mode != null && mode != "auto" && mode != "manual") {
            throw CameraOpException(INVALID_ARGUMENT, "exposure mode must be auto | manual")
        }
        val sensorValues = req.iso != null || req.exposureTimeNs != null
        if (mode == "auto" && sensorValues) {
            throw CameraOpException(INVALID_ARGUMENT, "iso / exposure time need mode manual")
        }
        var o = sensorOptions
        if (mode == "manual" || (mode == null && sensorValues)) {
            if (!caps.manualExposure) {
                throw CameraOpException(
                    UNSUPPORTED_CONTROL,
                    "Camera ${caps.id} does not support manual exposure (ISO / shutter)",
                )
            }
            val iso = (req.iso ?: o.iso ?: measuredIso ?: DEFAULT_ISO).coerceIn(caps.isoMin, caps.isoMax)
            val timeNs = (req.exposureTimeNs ?: o.exposureTimeNs ?: measuredExposureNs ?: DEFAULT_EXPOSURE_NS)
                .coerceIn(caps.exposureTimeMinNs, caps.exposureTimeMaxNs)
            o = o.copy(iso = iso, exposureTimeNs = timeNs)
        } else if (mode == "auto") {
            o = o.copy(iso = null, exposureTimeNs = null)
        }
        req.aeLock?.let { lock ->
            if (lock && !caps.aeLock) throw CameraOpException(UNSUPPORTED_CONTROL, "Camera ${caps.id} has no AE lock")
            o = o.copy(aeLock = lock)
        }
        req.awbLock?.let { lock ->
            if (lock && !caps.awbLock) throw CameraOpException(UNSUPPORTED_CONTROL, "Camera ${caps.id} has no AWB lock")
            o = o.copy(awbLock = lock)
        }
        req.antibanding?.let { name ->
            val value = SensorFormat.antibandingMode(name)
                ?: throw CameraOpException(INVALID_ARGUMENT, "antibanding must be off | 50hz | 60hz | auto")
            val canonical = SensorFormat.antibandingName(value) ?: name
            if (canonical !in caps.antibandingModes) {
                throw CameraOpException(
                    UNSUPPORTED_CONTROL,
                    "Camera ${caps.id} supports antibanding ${caps.antibandingModes}, not $canonical",
                )
            }
            o = o.copy(antibanding = value)
        }
        sensorOptions = o
        applySensorOptions(cam)
        return exposureJson()
    }

    /** Push [sensorOptions] to the camera as one set of Camera2 request options. */
    private suspend fun applySensorOptions(cam: Camera) {
        val c2 = Camera2CameraControl.from(cam.cameraControl)
        sensorOptionsCameraId = activeCameraId
        if (sensorOptions.isEmpty()) {
            c2.clearCaptureRequestOptions().awaitSafely()
        } else {
            c2.setCaptureRequestOptions(buildRequestOptions(sensorOptions)).awaitSafely()
        }
    }

    private fun buildRequestOptions(o: SensorOptions): CaptureRequestOptions {
        val b = CaptureRequestOptions.Builder()
        o.focusDiopters?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        if (o.iso != null && o.exposureTimeNs != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, o.iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, o.exposureTimeNs)
        }
        if (o.aeLock) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        if (o.awbLock) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        o.antibanding?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it) }
        return b.build()
    }

    /**
     * After a (re)bind: a new camera starts from automatic settings; the same
     * camera reopened after an error gets its manual settings back.
     */
    private fun restoreSensorOptions(cam: Camera, id: String) {
        if (id != sensorOptionsCameraId) {
            sensorOptions = SensorOptions()
            focusMode = "continuous"
            focusPoint = null
            focusDistance = null
            wantedZoom = null
            wantedEv = null
            wantedTorch = false
            measuredIso = null
            measuredExposureNs = null
            measuredFocusDiopters = null
            measuredAeState = null
            measuredAfState = null
            sensorOptionsCameraId = id
            return
        }
        // CameraX is back to continuous AF. A held focus point is set again by
        // restoreControls; a one-off scan at the centre is not.
        if (focusMode == "auto" && focusPoint == null) {
            focusMode = "continuous"
        }
        if (!sensorOptions.isEmpty()) {
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(buildRequestOptions(sensorOptions))
            TraceLog.i(tag, "Camera $id reopened; manual focus/exposure settings restored")
        }
    }

    /** Put back zoom, exposure compensation, torch and a held focus point after the camera reopened. */
    private suspend fun restoreControls(id: String) {
        val cam = camera ?: return
        val restored = mutableListOf<String>()
        wantedZoom?.takeIf { it != 1f }?.let { z ->
            cam.cameraControl.setZoomRatio(z).awaitSafely()
            restored += "zoom ${z}x"
        }
        wantedEv?.takeIf { it != 0 }?.let { ev ->
            cam.cameraControl.setExposureCompensationIndex(ev).awaitSafely()
            restored += "exposure compensation $ev"
        }
        if (wantedTorch && cam.cameraInfo.hasFlashUnit()) {
            cam.cameraControl.enableTorch(true).awaitSafely()
            restored += "torch"
        }
        val point = focusPoint
        if (focusMode == "auto" && point != null) {
            try {
                setFocus("auto", null, point)
                restored += "focus point"
            } catch (e: CameraOpException) {
                TraceLog.w(tag, "Focus point not restored: ${e.message}")
                focusMode = "continuous"
                focusPoint = null
            }
        }
        if (restored.isNotEmpty()) TraceLog.i(tag, "Camera $id reopened; restored ${restored.joinToString()}")
    }

    /**
     * After the camera opens, wait until auto exposure has settled and
     * autofocus stopped scanning, so the first photo is not dark or soft.
     * Gives up after [SETTLE_MAX_MS]. A camera error while waiting fails the
     * command with that error.
     */
    private suspend fun awaitSettled(afterIdle: Boolean) {
        val t0 = SystemClock.elapsedRealtime()
        var settled = false
        while (SystemClock.elapsedRealtime() - t0 < SETTLE_MAX_MS) {
            lastStateError?.let { err ->
                if (afterIdle) throw reopenFailed(err)
                throw CameraOpException(CAMERA_UNAVAILABLE, "Camera could not open: $err")
            }
            if (isSettled()) {
                settled = true
                break
            }
            delay(SETTLE_POLL_MS)
        }
        val ms = SystemClock.elapsedRealtime() - t0
        if (settled) {
            TraceLog.d(tag, "Exposure and focus settled $ms ms after opening")
        } else {
            TraceLog.w(tag, "Exposure/focus not settled after $ms ms (state $lastStateType); continuing")
        }
    }

    private fun isSettled(): Boolean {
        val ae = measuredAeState ?: return false // no frame result yet
        val aeOk = sensorOptions.manualExposure ||
            ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
            ae == CameraMetadata.CONTROL_AE_STATE_LOCKED ||
            ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED
        val af = measuredAfState
        val afOk = af != CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN &&
            af != CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN
        return aeOk && afOk
    }

    fun exposureJson(): JSONObject = JSONObject().apply {
        val o = sensorOptions
        put("mode", if (o.manualExposure) "manual" else "auto")
        put("exposure_compensation", camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: wantedEv ?: 0)
        if (o.manualExposure) {
            put("iso", o.iso)
            put("exposure_time_ns", o.exposureTimeNs)
            put("shutter", SensorFormat.shutterLabel(o.exposureTimeNs ?: 0L))
        }
        put("ae_lock", o.aeLock)
        put("awb_lock", o.awbLock)
        put("antibanding", o.antibanding?.let { SensorFormat.antibandingName(it) } ?: "default")
    }

    /** Current control settings plus what the sensor last reported, for get_status. */
    fun settingsJson(): JSONObject = JSONObject().apply {
        val info = camera?.cameraInfo
        put("camera_id", activeCameraId ?: JSONObject.NULL)
        put("open", info != null)
        put(
            "zoom_ratio",
            info?.zoomState?.value?.zoomRatio?.toDouble() ?: wantedZoom?.toDouble() ?: JSONObject.NULL,
        )
        put("torch", if (info != null) info.torchState.value == TorchState.ON else wantedTorch)
        put(
            "flash_mode",
            when (flashMode) {
                ImageCapture.FLASH_MODE_ON -> "on"
                ImageCapture.FLASH_MODE_AUTO -> "auto"
                else -> "off"
            },
        )
        put(
            "focus",
            JSONObject().apply {
                put("mode", focusMode)
                focusDistance?.let { put("distance", it.toDouble()) }
                focusPoint?.let { put("point", pointJson(it)) }
            },
        )
        put("exposure", exposureJson())
        // Readings from a closed camera would be stale, so they are left out.
        if (info != null) put(
            "measured",
            JSONObject().apply {
                measuredIso?.let { put("iso", it) }
                measuredExposureNs?.let {
                    put("exposure_time_ns", it)
                    put("shutter", SensorFormat.shutterLabel(it))
                }
                measuredFocusDiopters?.let { put("focus_diopters", it.toDouble()) }
                measuredAeState?.let { put("ae_state", SensorFormat.aeStateName(it)) }
                measuredAfState?.let { put("af_state", SensorFormat.afStateName(it)) }
            },
        )
    }

    private fun pointJson(p: NormPoint) = JSONObject().put("x", p.x.toDouble()).put("y", p.y.toDouble())

    /** @return the exposure compensation index actually applied. */
    suspend fun setExposure(steps: Int): Int {
        val cam = requireCamera()
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) {
            if (steps == 0) return 0
            throw CameraOpException(UNSUPPORTED_CONTROL, "Camera $activeCameraId has no exposure compensation")
        }
        val clamped = steps.coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        cam.cameraControl.setExposureCompensationIndex(clamped).awaitSafely()
        wantedEv = clamped
        return clamped
    }

    /**
     * Wait for a CameraX control future. These futures fail when a newer
     * request replaces them, and some never settle on odd devices, so a
     * failure or timeout is logged rather than failing the command.
     */
    private suspend fun <T> ListenableFuture<T>.awaitSafely(timeoutMs: Long = 3_000): T? =
        try {
            // Many control futures are ListenableFuture<Void> and complete with null,
            // so track completion separately from the value.
            var done = false
            val value = withTimeoutOrNull(timeoutMs) { await().also { done = true } }
            if (!done) TraceLog.w(tag, "Camera control did not finish within $timeoutMs ms")
            value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLog.w(tag, "Camera control did not complete: ${e.message}")
            null
        }

    // ---- Capture ----

    /**
     * Capture a still. The result fits within maxWidth x maxHeight (either may
     * be null), keeps the aspect ratio, is never upscaled, and has the pixels
     * rotated upright so it does not depend on EXIF orientation.
     *
     * If the camera does not deliver within [CAPTURE_TIMEOUT_MS], the binding
     * is dropped so the next command reopens the camera instead of hanging.
     */
    suspend fun capture(quality: Int, maxWidth: Int?, maxHeight: Int?, crop: CropRect? = null): CaptureResult {
        val raw = captureRaw()
        return encodeStill(raw, quality, maxWidth, maxHeight, crop)
    }

    /** A still as the camera delivered it: JPEG bytes in sensor orientation plus the rotation that makes it upright. */
    class RawStill(val jpeg: ByteArray, val rotation: Int, val cameraId: String?, val captureMs: Long)

    /**
     * Take one still without decoding it. If the camera does not deliver
     * within [CAPTURE_TIMEOUT_MS], the binding is dropped so the next command
     * reopens the camera instead of hanging.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun captureRaw(): RawStill {
        val ic = imageCapture ?: throw CameraOpException(CAMERA_UNAVAILABLE, "Camera is not open")
        ic.targetRotation = targetRotation
        val cameraId = activeCameraId
        val t0 = SystemClock.elapsedRealtime()

        val abandoned = AtomicBoolean(false)
        val pending = CompletableDeferred<ImageProxy>()
        ic.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                if (abandoned.get() || !pending.complete(image)) image.close()
            }

            override fun onError(exception: ImageCaptureException) {
                pending.completeExceptionally(
                    CameraOpException(
                        CAPTURE_FAILED,
                        "${exception.message ?: "capture error"} (code ${exception.imageCaptureError})",
                    )
                )
            }
        })
        // Release a picture nobody waits for any more; ImageCapture only has a
        // few buffers and a leaked one stalls later captures.
        fun abandon() {
            abandoned.set(true)
            pending.cancel()
            // The picture may have landed between the timeout and cancel().
            if (pending.isCompleted && !pending.isCancelled) {
                try {
                    pending.getCompleted().close()
                } catch (_: Exception) {
                }
            }
        }
        val image = try {
            withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { pending.await() }
        } catch (e: CancellationException) {
            // The command deadline (timeout_ms) expired first.
            abandon()
            throw e
        }
        if (image == null) {
            abandon()
            invalidate("still capture timed out after ${CAPTURE_TIMEOUT_MS / 1000}s")
            throw CameraOpException(
                CAPTURE_FAILED,
                "Camera did not return a picture within ${CAPTURE_TIMEOUT_MS / 1000}s; " +
                    "it will be reopened. Try again.",
            )
        }
        val captureMs = SystemClock.elapsedRealtime() - t0
        try {
            if (image.format != ImageFormat.JPEG || image.planes.isEmpty()) {
                throw CameraOpException(CAPTURE_FAILED, "Unexpected image format ${image.format}")
            }
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            return RawStill(bytes, image.imageInfo.rotationDegrees, cameraId, captureMs)
        } finally {
            image.close()
        }
    }

    /**
     * Encode a still: the result fits within maxWidth x maxHeight (either may
     * be null), keeps the aspect ratio, is never upscaled, and has the pixels
     * rotated upright so it does not depend on EXIF orientation.
     */
    suspend fun encodeStill(raw: RawStill, quality: Int, maxWidth: Int?, maxHeight: Int?, crop: CropRect? = null): CaptureResult {
        val t1 = SystemClock.elapsedRealtime()
        val result = withContext(Dispatchers.Default) {
            encode(raw.jpeg, raw.rotation, quality.coerceIn(1, 100), maxWidth, maxHeight, raw.cameraId, crop)
        }
        return result.copy(captureMs = raw.captureMs, encodeMs = SystemClock.elapsedRealtime() - t1)
    }

    /**
     * One frame from the live analysis stream: no shutter sequence, so it is
     * much faster than [capture]. Quality is lower (video pipeline, ~1 MP).
     */
    suspend fun grabFrame(quality: Int, maxDimension: Int, timeoutMs: Long = FRAME_TIMEOUT_MS, crop: CropRect? = null): CaptureResult {
        if (imageAnalysis == null) {
            throw CameraOpException(
                UNSUPPORTED_CONTROL,
                "Live frames are not available on camera $activeCameraId; use capture",
            )
        }
        val t0 = SystemClock.elapsedRealtime()
        val deferred = CompletableDeferred<CaptureResult>()
        val handler: (ImageProxy) -> Unit = { img ->
            try {
                deferred.complete(encodeFrame(img, quality, maxDimension, activeCameraId, crop))
            } catch (t: Throwable) {
                deferred.completeExceptionally(
                    t as? CameraOpException
                        ?: CameraOpException(CAPTURE_FAILED, "Frame encode failed: ${t.javaClass.simpleName} ${t.message}")
                )
            }
        }
        pendingGrab.set(handler)
        try {
            val r = withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw CameraOpException(
                    CAPTURE_FAILED,
                    "No live frame within $timeoutMs ms (camera closed or in use by another app?)",
                )
            return r.copy(captureMs = SystemClock.elapsedRealtime() - t0 - r.encodeMs)
        } finally {
            pendingGrab.compareAndSet(handler, null)
        }
    }

    /** One live frame as an upright bitmap (caller recycles it). */
    suspend fun grabBitmap(maxDimension: Int, crop: CropRect? = null, timeoutMs: Long = FRAME_TIMEOUT_MS): Bitmap {
        if (imageAnalysis == null) {
            throw CameraOpException(UNSUPPORTED_CONTROL, "Live frames are not available on camera $activeCameraId")
        }
        val deferred = CompletableDeferred<Bitmap>()
        val handle = addFrameListener { img ->
            if (!deferred.isCompleted) {
                try {
                    val bmp = frameToBitmap(img, maxDimension, crop)
                    if (!deferred.complete(bmp)) bmp.recycle()
                } catch (t: Throwable) {
                    deferred.completeExceptionally(t)
                }
            }
        }
        try {
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw CameraOpException(CAPTURE_FAILED, "No live frame within $timeoutMs ms")
        } finally {
            handle.close()
        }
    }

    /** The YUV planes of an analysis frame, for sampling without a bitmap. */
    fun yuvPlanes(image: ImageProxy): com.androidcameramcp.agent.vision.YuvPlanes {
        val p = image.planes
        return com.androidcameramcp.agent.vision.YuvPlanes(
            y = p[0].buffer,
            yRowStride = p[0].rowStride,
            u = p[1].buffer,
            v = p[2].buffer,
            uvRowStride = p[1].rowStride,
            uvPixelStride = p[1].pixelStride,
            width = image.width,
            height = image.height,
        )
    }

    /**
     * An analysis frame as an upright bitmap, optionally cropped, scaled so its
     * long edge is at most [maxDimension]. Call on the analysis thread; the
     * caller owns (and recycles) the result.
     */
    fun frameToBitmap(image: ImageProxy, maxDimension: Int, crop: CropRect? = null): Bitmap {
        val src = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        var upright = if (rotation == 0) {
            src
        } else {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
                .also { src.recycle() }
        }
        crop?.clamped()?.let { c ->
            val cropped = cropBitmap(upright, c)
            if (cropped !== upright) upright.recycle()
            upright = cropped
        }
        val scale = min(1f, maxDimension.toFloat() / max(upright.width, upright.height))
        if (scale >= 1f) return upright
        val scaled = Bitmap.createScaledBitmap(
            upright,
            max(1, (upright.width * scale).toInt()),
            max(1, (upright.height * scale).toInt()),
            true,
        )
        if (scaled !== upright) upright.recycle()
        return scaled
    }

    /** Encode an analysis frame as an upright JPEG. Call on the analysis thread. */
    fun encodeFrame(
        image: ImageProxy,
        quality: Int,
        maxDimension: Int,
        cameraId: String?,
        crop: CropRect? = null,
    ): CaptureResult {
        val t0 = SystemClock.elapsedRealtime()
        val src = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val matrix = Matrix().apply {
            if (rotation != 0) postRotate(rotation.toFloat())
        }
        var upright = if (matrix.isIdentity) src else Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        try {
            val applied = crop?.clamped()
            if (applied != null) {
                val cropped = cropBitmap(upright, applied)
                if (upright !== src) upright.recycle()
                upright = cropped
            }
            val longEdge = max(upright.width, upright.height)
            val scale = min(1f, maxDimension.toFloat() / longEdge)
            val out = if (scale >= 1f) {
                upright
            } else {
                Bitmap.createScaledBitmap(
                    upright,
                    max(1, (upright.width * scale).toInt()),
                    max(1, (upright.height * scale).toInt()),
                    true,
                )
            }
            try {
                val baos = ByteArrayOutputStream(64 * 1024)
                out.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
                return CaptureResult(
                    baos.toByteArray(), out.width, out.height, cameraId,
                    encodeMs = SystemClock.elapsedRealtime() - t0,
                    crop = applied,
                )
            } finally {
                if (out !== upright) out.recycle()
            }
        } finally {
            if (upright !== src) upright.recycle()
            src.recycle()
        }
    }

    /** Crop [src] using normalized upright coords. Caller owns recycling of the result. */
    private fun cropBitmap(src: Bitmap, crop: CropRect): Bitmap {
        val c = crop.clamped()
        val left = (c.x * src.width).toInt().coerceIn(0, src.width - 1)
        val top = (c.y * src.height).toInt().coerceIn(0, src.height - 1)
        val width = (c.w * src.width).toInt().coerceIn(1, src.width - left)
        val height = (c.h * src.height).toInt().coerceIn(1, src.height - top)
        return Bitmap.createBitmap(src, left, top, width, height)
    }

    private fun encode(
        bytes: ByteArray,
        rotation: Int,
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        cameraId: String?,
        crop: CropRect? = null,
    ): CaptureResult {

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) throw CameraOpException(CAPTURE_FAILED, "Camera returned an unreadable JPEG")

        val appliedCrop = crop?.clamped()
        val swap = rotation % 180 != 0
        val uprightW = if (swap) srcH else srcW
        val uprightH = if (swap) srcW else srcH

        // When cropping, max_dimension applies to the *cropped* region so the
        // AI can zoom into a ROI without downloading the full sensor image.
        val cropW = if (appliedCrop != null) max(1, (uprightW * appliedCrop.w).roundToInt()) else uprightW
        val cropH = if (appliedCrop != null) max(1, (uprightH * appliedCrop.h).roundToInt()) else uprightH
        val scale = minOf(
            1.0,
            maxWidth?.let { it.toDouble() / cropW } ?: 1.0,
            maxHeight?.let { it.toDouble() / cropH } ?: 1.0,
        )
        if (scale >= 1.0 && rotation == 0 && quality >= 95 && appliedCrop == null) {
            return CaptureResult(bytes, uprightW, uprightH, cameraId)
        }

        // Decode at a resolution that still has enough pixels for the crop+scale.
        // target is in sensor orientation before rotation.
        val targetUprightW = max(1, (cropW * scale).roundToInt())
        val targetUprightH = max(1, (cropH * scale).roundToInt())
        // Need enough source pixels so that after crop we still have target size.
        val needW = if (appliedCrop != null) max(1, (targetUprightW / appliedCrop.w).roundToInt()) else targetUprightW
        val needH = if (appliedCrop != null) max(1, (targetUprightH / appliedCrop.h).roundToInt()) else targetUprightH
        val needSrcW = if (swap) needH else needW
        val needSrcH = if (swap) needW else needH
        var sample = 1
        while (srcW / (sample * 2) >= needSrcW && srcH / (sample * 2) >= needSrcH) sample *= 2

        repeat(3) { attempt ->
            val s = sample shl attempt
            try {
                return transform(bytes, s, targetUprightW, targetUprightH, rotation, quality, cameraId, appliedCrop)
            } catch (e: OutOfMemoryError) {
                TraceLog.w(tag, "Out of memory processing ${srcW}x$srcH (sample $s); retrying smaller")
            }
        }
        throw CameraOpException(
            CAPTURE_FAILED,
            "Not enough memory to process a ${srcW}x$srcH picture; use a smaller max_dimension or tighter crop",
        )
    }

    private fun transform(
        bytes: ByteArray,
        sample: Int,
        targetW: Int,
        targetH: Int,
        rotation: Int,
        quality: Int,
        cameraId: String?,
        crop: CropRect?,
    ): CaptureResult {
        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: throw CameraOpException(CAPTURE_FAILED, "Could not decode JPEG")
        try {
            // Rotate upright first so crop coords match what the AI saw in preview.
            val rotated = if (rotation == 0) {
                decoded
            } else {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            }
            try {
                val cropped = if (crop != null) cropBitmap(rotated, crop) else rotated
                try {
                    val sx = min(1f, targetW.toFloat() / cropped.width)
                    val sy = min(1f, targetH.toFloat() / cropped.height)
                    val scale = min(sx, sy)
                    val out = if (scale >= 1f) {
                        cropped
                    } else {
                        Bitmap.createScaledBitmap(
                            cropped,
                            max(1, (cropped.width * scale).toInt()),
                            max(1, (cropped.height * scale).toInt()),
                            true,
                        )
                    }
                    try {
                        val baos = ByteArrayOutputStream()
                        out.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                        return CaptureResult(
                            baos.toByteArray(), out.width, out.height, cameraId, crop = crop,
                        )
                    } finally {
                        if (out !== cropped) out.recycle()
                    }
                } finally {
                    if (cropped !== rotated) cropped.recycle()
                }
            } finally {
                if (rotated !== decoded) rotated.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    companion object {
        const val CAMERA_UNAVAILABLE = "CAMERA_UNAVAILABLE"
        const val UNSUPPORTED_CONTROL = "UNSUPPORTED_CONTROL"
        const val INVALID_ARGUMENT = "INVALID_ARGUMENT"
        const val CAPTURE_FAILED = "CAPTURE_FAILED"

        /** Longest wait for a still before the camera is considered stuck. */
        const val CAPTURE_TIMEOUT_MS = 20_000L
        const val FRAME_TIMEOUT_MS = 4_000L
        private val ANALYSIS_SIZE = Size(1280, 960)

        /** A camera OPENING/CLOSING longer than this is treated as stuck. */
        const val STUCK_MS = 8_000L

        /** Longest wait for exposure and focus to settle after the camera opens. */
        const val SETTLE_MAX_MS = 1_500L
        private const val SETTLE_POLL_MS = 50L

        /** Starting values for manual exposure when nothing was measured yet. */
        private const val DEFAULT_ISO = 100
        private const val DEFAULT_EXPOSURE_NS = 16_666_667L // 1/60 s
    }
}
