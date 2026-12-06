package com.androidcameramcp.agent.agent

import android.graphics.Bitmap
import android.os.SystemClock
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.vision.LumaSampler
import com.androidcameramcp.agent.vision.MaskOps
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.NormRect
import com.androidcameramcp.agent.vision.TemplateTracker
import com.androidcameramcp.agent.vision.ml.ModelCatalog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * "Keep seeing this object": one tracked target on the live analysis stream.
 *
 * - Selection: a box (works without any model), a COCO label (object model),
 *   a point or the person pointing (segmentation model gives the box).
 * - Every frame a [TemplateTracker] follows it on a 160x120 luma image (a few ms).
 * - Every few seconds, when the segmenter is enabled, the object is
 *   re-segmented to refresh its size and template (corrects drift).
 * - follow_focus re-runs AF/AE on the target when it has moved.
 * Other commands use [cropFor] to work only on the target.
 */
class TargetSession(
    private val camera: CameraController,
    private val ml: () -> MlOps,
    private val scope: CoroutineScope,
) {
    private val tag = "Target"
    private val lock = Any()

    @Volatile var active = false
        private set

    private var tracker: TemplateTracker? = null
    private var handle: AutoCloseable? = null
    private var state = "none"
    private var score = 0f
    private var frames = 0
    private var startedAt = 0L
    private var followFocus = true
    private var resegment = false
    private var resegments = 0
    private var resegmentRunning = false
    private var lastResegmentAt = 0L
    private var lastFocusAt = 0L
    private var lastFocusCenter: NormPoint? = null
    private var lastTrajAt = 0L
    private val trajectory = ArrayDeque<Triple<Long, Float, Float>>()
    private var latestGrid: FloatArray? = null
    private var selection = JSONObject()

    /** Selection modes (frame coordinates, 0..1). */
    sealed interface Pick {
        data class Box(val r: NormRect) : Pick
        data class Point(val p: NormPoint) : Pick
        data class Label(val name: String) : Pick
        data object Pointing : Pick
    }

    /**
     * Select the target and start tracking. Returns status plus the frame it
     * was selected on (the box is drawn by the caller).
     */
    suspend fun start(pick: Pick, followFocus: Boolean, resegmentWanted: Boolean): Pair<JSONObject, Bitmap> {
        stop()
        if (!camera.previewFramesAvailable) {
            throw CameraOpException(CameraController.UNSUPPORTED_CONTROL, "Live frames are not available on this camera")
        }
        val ops = ml()
        val segReady = ops.store.isEnabled(ModelCatalog.SEGMENTER) && ops.store.isReady(ModelCatalog.SEGMENTER)
        var pointed: NormPoint? = null
        if (pick is Pick.Pointing) {
            val (meta, _) = ops.waitHands("pointing", "", 600, 20_000, false, 960, 80)
            val pt = meta.optJSONObject("point")
                ?: throw CameraOpException("REQUEST_TIMEOUT", "No pointing finger seen; point at the object and hold still")
            pointed = NormPoint(pt.getDouble("x").toFloat(), pt.getDouble("y").toFloat())
            ops.waitHands("hands_clear", "", 400, 8_000, false, 640, 70)
        }
        val (grid, bmp) = grabGridAndBitmap()
        val box: NormRect = try {
            when (pick) {
                is Pick.Box -> if (segReady) segmentedBox(ops, bmp, pick.r) ?: pick.r else pick.r
                is Pick.Label -> {
                    val found = ops.engine.objects(bmp)
                    val want = pick.name.trim().lowercase()
                    found.filter { it.label?.lowercase()?.contains(want) == true }.maxByOrNull { it.score }?.box
                        ?: throw CameraOpException(
                            "INVALID_ARGUMENT",
                            "No '${pick.name}' found. Detected: " + found.joinToString { "${it.label}" }.ifEmpty { "nothing" },
                        )
                }
                is Pick.Point, Pick.Pointing -> {
                    if (!segReady) {
                        throw CameraOpException(
                            "ML_NOT_ENABLED",
                            "Selecting by point needs the 'segmenter' model (camera_ml enable segmenter), or give a box",
                        )
                    }
                    val p = (pick as? Pick.Point)?.p ?: pointed!!
                    val mask = ops.engine.segmentAt(bmp, p)
                    MaskOps.bounds(mask.values, mask.width, mask.height)
                        ?: throw CameraOpException("ML_FAILED", "Nothing was segmented at that point")
                }
            }
        } catch (t: Throwable) {
            bmp.recycle()
            throw t
        }
        synchronized(lock) {
            tracker = TemplateTracker(GRID_W, GRID_H).also { it.init(grid, box) }
            state = "ok"
            score = 1f
            frames = 0
            startedAt = SystemClock.elapsedRealtime()
            this.followFocus = followFocus
            resegment = resegmentWanted && segReady
            resegments = 0
            lastResegmentAt = startedAt
            lastFocusAt = 0L
            lastFocusCenter = null
            trajectory.clear()
            selection = JSONObject().apply {
                when (pick) {
                    is Pick.Box -> put("box", rectJson(pick.r))
                    is Pick.Point -> put("point", pointJson(pick.p))
                    is Pick.Label -> put("label", pick.name)
                    Pick.Pointing -> put("pointed_at", pointed?.let { pointJson(it) } ?: JSONObject.NULL)
                }
            }
            active = true
        }
        handle = camera.addFrameListener { img -> onFrame(img) }
        if (followFocus) focusOn(box)
        TraceLog.i(tag, "Target selected at $box (resegment=$resegment)")
        return status() to bmp
    }

    fun stop() {
        handle?.close()
        handle = null
        synchronized(lock) {
            active = false
            tracker = null
            state = "none"
        }
    }

    /** Current target box expanded by [margin] (fraction of its size), or null if none / lost. */
    fun cropFor(margin: Float): NormRect? = synchronized(lock) {
        val t = tracker ?: return null
        if (state == "lost") return null
        expand(t.box, margin)
    }

    /** Fixed-size crop centered on the target (for bursts, so tiles keep one size). */
    fun centeredCrop(size: NormRect): NormRect? = synchronized(lock) {
        val t = tracker ?: return null
        if (state == "lost") return null
        val b = t.box
        val cx = b.x + b.w / 2
        val cy = b.y + b.h / 2
        NormRect(
            (cx - size.w / 2).coerceIn(0f, 1f - size.w),
            (cy - size.h / 2).coerceIn(0f, 1f - size.h),
            size.w, size.h,
        )
    }

    fun status(): JSONObject = synchronized(lock) {
        val t = tracker
        JSONObject().apply {
            put("active", active)
            put("state", state)
            if (t != null) {
                put("box", rectJson(t.box))
                put("center", pointJson(NormPoint(t.box.x + t.box.w / 2, t.box.y + t.box.h / 2)))
            }
            put("score", round3(score.toDouble()))
            val age = if (startedAt > 0) SystemClock.elapsedRealtime() - startedAt else 0
            put("tracked_frames", frames)
            put("tracking_fps", if (age > 0) round1(frames * 1000.0 / age) else 0.0)
            put("selected", selection)
            put("follow_focus", followFocus)
            put("resegment", resegment)
            put("resegments", resegments)
            val traj = trajectory.toList()
            if (traj.size >= 2) {
                val (t1, x1, y1) = traj[traj.size - 1]
                val ref = traj.lastOrNull { t1 - it.first >= 400 } ?: traj.first()
                val dt = (t1 - ref.first) / 1000.0
                if (dt > 0) {
                    put(
                        "velocity_per_s",
                        JSONObject().put("x", round3((x1 - ref.second) / dt)).put("y", round3((y1 - ref.third) / dt)),
                    )
                }
            }
            put("trajectory", JSONArray(traj.takeLast(30).map { (tm, x, y) -> JSONArray().put(tm).put(round3(x.toDouble())).put(round3(y.toDouble())) }))
        }
    }

    // ---- per frame (analysis thread) ----

    private fun onFrame(img: androidx.camera.core.ImageProxy) {
        val grid = LumaSampler.uprightGrid(camera.yuvPlanes(img), img.imageInfo.rotationDegrees, NormRect.FULL, GRID_W, GRID_H, 1)
        val now = SystemClock.elapsedRealtime()
        var reseg = false
        var focusBox: NormRect? = null
        synchronized(lock) {
            val t = tracker ?: return
            latestGrid = grid
            frames++
            if (t.lost) {
                if (frames % 10 == 0 && t.reacquire(grid)) {
                    state = "ok"
                    score = t.lastScore
                    TraceLog.i(tag, "Target re-acquired at ${t.box}")
                }
                return
            }
            val s = t.update(grid)
            state = s.state
            score = s.score
            val b = s.box
            val cx = b.x + b.w / 2
            val cy = b.y + b.h / 2
            if (now - lastTrajAt >= 100) {
                lastTrajAt = now
                trajectory.addLast(Triple(now - startedAt, cx, cy))
                while (trajectory.size > 120) trajectory.removeFirst()
            }
            if (state == "ok" && followFocus && now - lastFocusAt > 1500) {
                val last = lastFocusCenter
                if (last == null || hypot((cx - last.x).toDouble(), (cy - last.y).toDouble()) > 0.05) focusBox = b
            }
            if (state == "ok" && resegment && !resegmentRunning && now - lastResegmentAt > RESEGMENT_MS) {
                resegmentRunning = true
                lastResegmentAt = now
                reseg = true
            }
        }
        focusBox?.let { focusOn(it) }
        if (reseg) {
            val bmp = camera.frameToBitmap(img, SEG_SIDE)
            val boxThen = synchronized(lock) { tracker?.box }
            scope.launch(Dispatchers.Default) { refresh(bmp, grid, boxThen) }
        }
    }

    /** Re-segment around the tracked box to correct size/template drift. */
    private suspend fun refresh(bmp: Bitmap, gridThen: FloatArray, boxThen: NormRect?) {
        try {
            if (boxThen == null) return
            val fresh = segmentedBox(ml(), bmp, expand(boxThen, 0.15f)) ?: return
            synchronized(lock) {
                val t = tracker ?: return
                // Apply only if the object did not move much while segmenting (~1 s) and the result is plausible.
                if (TemplateTracker.iou(boxThen, t.box) > 0.6f && TemplateTracker.iou(boxThen, fresh) > 0.3f) {
                    t.reset(gridThen, fresh)
                    latestGrid?.let { t.update(it) }
                    resegments++
                }
            }
        } catch (t: Throwable) {
            TraceLog.w(tag, "Re-segmentation failed: ${t.message}")
        } finally {
            bmp.recycle()
            synchronized(lock) { resegmentRunning = false }
        }
    }

    private suspend fun segmentedBox(ops: MlOps, bmp: Bitmap, box: NormRect): NormRect? {
        val mask = ops.engine.segmentBox(bmp, box)
        return MaskOps.bounds(mask.values, mask.width, mask.height)
    }

    private fun focusOn(box: NormRect) {
        val c = NormPoint(box.x + box.w / 2, box.y + box.h / 2)
        synchronized(lock) {
            lastFocusAt = SystemClock.elapsedRealtime()
            lastFocusCenter = c
        }
        scope.launch(Dispatchers.Main) {
            try {
                camera.setFocus("auto", null, c)
            } catch (t: Throwable) {
                TraceLog.w(tag, "Follow focus failed: ${t.message}")
            }
        }
    }

    /** One live frame as a 160x120 luma grid and a <= 1024 px bitmap, from the same image. */
    private suspend fun grabGridAndBitmap(): Pair<FloatArray, Bitmap> {
        val d = CompletableDeferred<Pair<FloatArray, Bitmap>>()
        val h = camera.addFrameListener { img ->
            if (d.isCompleted) return@addFrameListener
            try {
                val g = LumaSampler.uprightGrid(camera.yuvPlanes(img), img.imageInfo.rotationDegrees, NormRect.FULL, GRID_W, GRID_H, 1)
                val b = camera.frameToBitmap(img, SEG_SIDE)
                if (!d.complete(g to b)) b.recycle()
            } catch (t: Throwable) {
                d.completeExceptionally(t)
            }
        }
        try {
            return withTimeoutOrNull(4_000) { d.await() }
                ?: throw CameraOpException(CameraController.CAPTURE_FAILED, "No live frame for target selection")
        } finally {
            h.close()
        }
    }

    private fun expand(r: NormRect, by: Float): NormRect {
        val dx = r.w * by
        val dy = r.h * by
        val x = (r.x - dx).coerceIn(0f, 1f)
        val y = (r.y - dy).coerceIn(0f, 1f)
        return NormRect(x, y, min(1f - x, r.w + 2 * dx), min(1f - y, r.h + 2 * dy))
    }

    private fun rectJson(r: NormRect) = JSONObject()
        .put("x", round3(r.x.toDouble())).put("y", round3(r.y.toDouble()))
        .put("w", round3(r.w.toDouble())).put("h", round3(r.h.toDouble()))

    private fun pointJson(p: NormPoint) = JSONObject().put("x", round3(p.x.toDouble())).put("y", round3(p.y.toDouble()))
    private fun round3(v: Double) = (v * 1000).roundToInt() / 1000.0
    private fun round1(v: Double) = (v * 10).roundToInt() / 10.0

    companion object {
        const val GRID_W = 160
        const val GRID_H = 120
        private const val SEG_SIDE = 1024
        private const val RESEGMENT_MS = 4_000L

        @Suppress("unused")
        private fun clampSize(v: Float) = max(0.02f, min(1f, v))
    }
}
