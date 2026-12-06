package com.androidcameramcp.agent.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.vision.ChangeDetector
import com.androidcameramcp.agent.vision.ChangeEvent
import com.androidcameramcp.agent.vision.ChangeReason
import com.androidcameramcp.agent.vision.ContactSheetLayout
import com.androidcameramcp.agent.vision.LumaSampler
import com.androidcameramcp.agent.vision.NormRect
import com.androidcameramcp.agent.vision.SignalAnalyzer
import com.androidcameramcp.agent.vision.SignalResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Time-based operations on the live analysis stream for bench work:
 * - [probe]: brightness / colour / blink rate of up to 8 regions (LEDs).
 * - [burst]: several frames tiled into one contact-sheet JPEG.
 * - [waitChange]: wait until a region changes, or until it stays still.
 *
 * Frames are read through [CameraController.addFrameListener], so these work
 * while a stream is running. Callers hold the camera mutex.
 */
class BenchOps(private val camera: CameraController) {

    data class ProbeRoi(val id: String, val rect: NormRect)

    private fun requireLiveFrames() {
        if (!camera.previewFramesAvailable) {
            throw CameraOpException(
                CameraController.UNSUPPORTED_CONTROL,
                "Live frames are not available on camera ${camera.activeCameraId}",
            )
        }
    }

    // ---- probe ----

    suspend fun probe(rois: List<ProbeRoi>, durationMs: Long, minContrast: Double, series: Boolean): JSONObject {
        requireLiveFrames()
        // Under auto exposure any bright surface looks "lit"; only judge it with manual exposure.
        val manual = camera.manualExposureActive
        val cap = (durationMs * 60 / 1000).toInt() + 16
        val t = LongArray(cap)
        val ys = Array(rois.size) { FloatArray(cap) }
        val cbs = Array(rois.size) { FloatArray(cap) }
        val crs = Array(rois.size) { FloatArray(cap) }
        val lock = Any()
        var count = 0
        var finished = false
        var startNs = -1L
        var wall0 = 0L
        var rotation = 0
        val done = CompletableDeferred<Unit>()

        val handle = camera.addFrameListener { img ->
            synchronized(lock) {
                if (finished) return@addFrameListener
                val ts = img.imageInfo.timestamp
                if (startNs < 0) {
                    startNs = ts
                    wall0 = System.currentTimeMillis()
                    rotation = img.imageInfo.rotationDegrees
                }
                if (count >= cap || (ts - startNs) / 1_000_000 > durationMs) {
                    finished = true
                    done.complete(Unit)
                    return@addFrameListener
                }
                val planes = camera.yuvPlanes(img)
                val rot = img.imageInfo.rotationDegrees
                t[count] = ts
                for (k in rois.indices) {
                    val m = LumaSampler.regionMeans(planes, rot, rois[k].rect)
                    ys[k][count] = m[0]
                    cbs[k][count] = m[1]
                    crs[k][count] = m[2]
                }
                count++
            }
        }
        try {
            withTimeoutOrNull(durationMs + FIRST_FRAME_GRACE_MS) { done.await() }
        } finally {
            handle.close()
        }
        val n = synchronized(lock) {
            finished = true
            count
        }
        if (n == 0) throw noFrames()

        return withContext(Dispatchers.Default) {
            val spanMs = (t[n - 1] - t[0]) / 1e6
            val fps = if (n > 1 && spanMs > 0) (n - 1) * 1000.0 / spanMs else null
            val results = rois.indices.map { k ->
                SignalAnalyzer.analyze(t, ys[k], cbs[k], crs[k], n, minContrast, fps)
            }
            JSONObject().apply {
                put("frames", n)
                put("duration_ms", spanMs.roundToInt())
                put("fps", fps?.let { round1(it) } ?: JSONObject.NULL)
                put("started_at_ms", wall0)
                put("rotation", rotation)
                put("camera_id", camera.activeCameraId ?: JSONObject.NULL)
                put("exposure", if (manual) "manual" else "auto")
                put("rois", JSONArray(results.mapIndexed { k, r -> roiJson(rois[k], r, manual, if (series) seriesJson(t, ys[k], n) else null) }))
                put("summary", results.mapIndexed { k, r -> summary(rois[k].id, r, manual) }.joinToString("; "))
                if (!manual) {
                    put(
                        "note",
                        "lit is only judged under manual exposure (camera_set_exposure iso=100 " +
                            "exposure_time_ms=1..10); with auto exposure any bright surface looks lit",
                    )
                }
            }
        }
    }

    private fun roiJson(roi: ProbeRoi, r: SignalResult, manual: Boolean, series: JSONArray?) = JSONObject().apply {
        put("id", roi.id)
        put("box", rectJson(roi.rect))
        put("state", r.state)
        put("lit", (if (manual) r.lit else null) ?: JSONObject.NULL)
        put("color", r.color ?: JSONObject.NULL)
        put(
            "brightness",
            JSONObject()
                .put("mean", round1(r.meanLuma))
                .put("min", round1(r.minLuma))
                .put("max", round1(r.maxLuma))
                .put("contrast", round1(r.contrast)),
        )
        put("frequency_hz", r.frequencyHz?.let { round3(it) } ?: JSONObject.NULL)
        put("period_ms", r.periodMs?.let { round1(it) } ?: JSONObject.NULL)
        put("period_jitter_ms", r.periodJitterMs?.let { round1(it) } ?: JSONObject.NULL)
        put("duty", r.duty?.let { round3(it) } ?: JSONObject.NULL)
        put("initial_on", r.initialOn ?: JSONObject.NULL)
        put("edges_ms", JSONArray(r.edgesMs))
        put("pattern_ms", JSONArray(r.patternMs))
        put("saturated", r.saturated)
        put("warnings", JSONArray(r.warnings))
        if (series != null) put("series", series)
    }

    private fun summary(id: String, r: SignalResult, manual: Boolean): String = buildString {
        append(id).append(": ").append(r.state)
        r.color?.let { append(' ').append(it) }
        r.frequencyHz?.let { append(String.format(java.util.Locale.US, " %.2f Hz", it)) }
        r.duty?.takeIf { r.state == "blinking" }?.let { append(String.format(java.util.Locale.US, " duty %.0f%%", it * 100)) }
        if (manual && r.state == "steady") r.lit?.let { append(if (it) " (lit)" else " (dark)") }
    }

    /** At most 120 [t_ms, luma] points, evenly picked. */
    private fun seriesJson(t: LongArray, y: FloatArray, n: Int): JSONArray {
        val step = max(1, (n + 119) / 120)
        val out = JSONArray()
        var i = 0
        while (i < n) {
            out.put(JSONArray().put((t[i] - t[0]) / 1_000_000).put(round1(y[i].toDouble())))
            i += step
        }
        return out
    }

    // ---- burst ----

    /** @return metadata and the contact-sheet JPEG. */
    suspend fun burst(
        frames: Int,
        fps: Double,
        sheetMaxDimension: Int,
        quality: Int,
        crop: CameraController.CropRect?,
        /** Per-frame crop (e.g. following a tracked target); overrides [crop] when it returns non-null. */
        cropProvider: (() -> CameraController.CropRect?)? = null,
    ): Pair<JSONObject, CameraController.CaptureResult> {
        requireLiveFrames()
        val intervalNs = (1e9 / fps).toLong()
        val tiles = ArrayList<Pair<Long, Bitmap>>(frames)
        val lock = Any()
        var finished = false
        var lastNs = Long.MIN_VALUE
        var startNs = -1L
        var wall0 = 0L
        var layout: ContactSheetLayout? = null
        val done = CompletableDeferred<Unit>()

        val handle = camera.addFrameListener { img ->
            synchronized(lock) {
                if (finished) return@addFrameListener
                val ts = img.imageInfo.timestamp
                // Allow 10 % early so frame-time jitter does not skip a frame.
                if (lastNs != Long.MIN_VALUE && ts - lastNs < intervalNs * 9 / 10) return@addFrameListener
                if (startNs < 0) {
                    startNs = ts
                    wall0 = System.currentTimeMillis()
                }
                val l = layout ?: ContactSheetLayout.compute(frames, uprightAspect(img, crop), sheetMaxDimension)
                    .also { layout = it }
                tiles += ts to camera.frameToBitmap(img, max(l.tileWidth, l.tileHeight), cropProvider?.invoke() ?: crop)
                lastNs = ts
                if (tiles.size >= frames) {
                    finished = true
                    done.complete(Unit)
                }
            }
        }
        val budget = (frames / fps * 1000).toLong() + FIRST_FRAME_GRACE_MS
        try {
            withTimeoutOrNull(budget) { done.await() }
        } finally {
            handle.close()
        }
        val collected = synchronized(lock) {
            finished = true
            tiles.toList()
        }
        if (collected.isEmpty()) throw noFrames()
        val l = layout!!
        return withContext(Dispatchers.Default) {
            val times = collected.map { (it.first - startNs) / 1_000_000 }
            val labels = collected.indices.map { i -> "#${i + 1}  +${times[i]} ms" }
            val sheetLayout = ContactSheetLayout.compute(collected.size, l.tileWidth.toFloat() / l.tileHeight, sheetMaxDimension)
            val sheet = renderSheet(sheetLayout, collected.map { it.second }, labels, highlight = null)
            val result = encode(sheet, quality)
            val span = times.last()
            val meta = JSONObject().apply {
                put("frames", collected.size)
                put("requested_frames", frames)
                put("fps_requested", fps)
                put("fps", if (collected.size > 1 && span > 0) round1((collected.size - 1) * 1000.0 / span) else JSONObject.NULL)
                put("frame_times_ms", JSONArray(times))
                put("started_at_ms", wall0)
                put("cols", sheetLayout.cols)
                put("rows", sheetLayout.rows)
                put("tile_width", collected[0].second.width)
                put("tile_height", collected[0].second.height)
            }
            collected.forEach { it.second.recycle() }
            meta to result
        }
    }

    // ---- wait for change / stillness ----

    suspend fun waitChange(
        stable: Boolean,
        roi: NormRect,
        threshold: Double,
        stableMs: Long,
        timeoutMs: Long,
        includeImage: Boolean,
        maxDimension: Int,
        quality: Int,
    ): Pair<JSONObject, CameraController.CaptureResult?> {
        requireLiveFrames()
        val detector = ChangeDetector(GRID_COLS, GRID_ROWS, stable, threshold, stableMs = stableMs)
        val crop = if (roi == NormRect.FULL) null else CameraController.CropRect(roi.x, roi.y, roi.w, roi.h)
        val lock = Any()
        var finished = false
        var startNs = -1L
        var wall0 = 0L
        var before: Bitmap? = null
        var after: Bitmap? = null
        var event: ChangeEvent? = null
        var timedOut = false
        var tileMax = 0
        val done = CompletableDeferred<Unit>()

        val handle = camera.addFrameListener { img ->
            synchronized(lock) {
                if (finished) return@addFrameListener
                val ts = img.imageInfo.timestamp
                if (startNs < 0) {
                    startNs = ts
                    wall0 = System.currentTimeMillis()
                    if (includeImage) {
                        val l = ContactSheetLayout.compute(2, uprightAspect(img, crop), maxDimension)
                        tileMax = max(l.tileWidth, l.tileHeight)
                        before = camera.frameToBitmap(img, tileMax, crop)
                    }
                }
                val tMs = (ts - startNs) / 1_000_000
                val grid = LumaSampler.uprightGrid(camera.yuvPlanes(img), img.imageInfo.rotationDegrees, roi, GRID_COLS, GRID_ROWS)
                val e = detector.offer(grid, tMs)
                val expired = tMs >= timeoutMs
                if (e != null || expired) {
                    event = e
                    timedOut = e == null
                    if (includeImage) after = camera.frameToBitmap(img, tileMax, crop)
                    finished = true
                    done.complete(Unit)
                }
            }
        }
        try {
            withTimeoutOrNull(timeoutMs + FIRST_FRAME_GRACE_MS) { done.await() }
        } finally {
            handle.close()
        }
        synchronized(lock) {
            if (!finished) timedOut = true
            finished = true
        }
        if (detector.frames == 0) throw noFrames()

        val e = event
        val elapsedMs = e?.tMs ?: if (startNs >= 0) timeoutMs else 0
        val reason = when {
            e == null -> "timeout"
            e.reason == ChangeReason.STABLE -> "stable"
            e.cameraMoving -> "camera_moving"
            else -> "changed"
        }
        val frameBox = e?.box?.let { b -> NormRect(roi.x + b.x * roi.w, roi.y + b.y * roi.h, b.w * roi.w, b.h * roi.h) }
        val meta = JSONObject().apply {
            put("triggered", e != null)
            put("reason", reason)
            put("mode", if (stable) "stable" else "change")
            put("elapsed_ms", elapsedMs)
            put("frames", detector.frames)
            put("changed_fraction", round3(e?.changedFraction ?: detector.lastFraction))
            put("max_changed_fraction", round3(detector.maxFraction))
            put("changed_box", frameBox?.let { rectJson(it) } ?: JSONObject.NULL)
            put("camera_moving", e?.cameraMoving ?: false)
            put("roi", rectJson(roi))
            put("started_at_ms", wall0)
        }
        val b = before
        val a = after
        if (!includeImage || b == null || a == null) {
            b?.recycle()
            a?.recycle()
            return meta to null
        }
        val image = withContext(Dispatchers.Default) {
            val layout = ContactSheetLayout.compute(2, b.width.toFloat() / b.height, maxDimension)
            val afterLabel = when (reason) {
                "timeout" -> "after ${elapsedMs} ms (timeout)"
                "stable" -> "still since +${elapsedMs} ms"
                else -> String.format(java.util.Locale.US, "after +%d ms (%.1f%% changed)", elapsedMs, (e?.changedFraction ?: 0.0) * 100)
            }
            val sheet = renderSheet(layout, listOf(b, a), listOf("before", afterLabel), highlight = e?.box?.let { 1 to it })
            b.recycle()
            a.recycle()
            encode(sheet, quality)
        }
        return meta to image
    }

    /** A labelled contact sheet of [tiles] (recycled by the caller) as one JPEG. */
    suspend fun composeSheet(
        tiles: List<Bitmap>,
        labels: List<String>,
        maxDimension: Int,
        quality: Int,
    ): CameraController.CaptureResult = withContext(Dispatchers.Default) {
        require(tiles.isNotEmpty())
        val layout = ContactSheetLayout.compute(tiles.size, tiles[0].width.toFloat() / tiles[0].height, maxDimension)
        encode(renderSheet(layout, tiles, labels, highlight = null), quality)
    }

    // ---- helpers ----

    private fun uprightAspect(img: ImageProxy, crop: CameraController.CropRect?): Float {
        val rotated = img.imageInfo.rotationDegrees % 180 != 0
        val w = (if (rotated) img.height else img.width).toFloat()
        val h = (if (rotated) img.width else img.height).toFloat()
        val c = crop?.clamped()
        return if (c == null) w / h else (w * c.w) / (h * c.h)
    }

    /** Draw tiles into one sheet with a label per tile; [highlight] boxes a region (tile-relative 0..1) on one tile. */
    private fun renderSheet(
        layout: ContactSheetLayout,
        tiles: List<Bitmap>,
        labels: List<String>,
        highlight: Pair<Int, NormRect>?,
    ): Bitmap {
        val sheet = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(24, 24, 24))
        val textSize = (layout.tileHeight * 0.07f).coerceIn(12f, 32f)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            isFakeBoldText = true
        }
        val labelBg = Paint().apply { color = Color.argb(170, 0, 0, 0) }
        val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 40, 40)
            style = Paint.Style.STROKE
            strokeWidth = max(2f, layout.tileWidth / 160f)
        }
        tiles.forEachIndexed { i, bmp ->
            val (ox, oy) = layout.origin(i)
            val dst = Rect(ox, oy, ox + layout.tileWidth, oy + layout.tileHeight)
            canvas.drawBitmap(bmp, null, dst, null)
            val label = labels.getOrNull(i) ?: return@forEachIndexed
            val pad = textSize * 0.3f
            canvas.drawRect(
                ox.toFloat(), oy.toFloat(),
                ox + text.measureText(label) + 2 * pad, oy + textSize + 2 * pad,
                labelBg,
            )
            canvas.drawText(label, ox + pad, oy + pad + textSize * 0.85f, text)
            if (highlight != null && highlight.first == i) {
                val r = highlight.second
                canvas.drawRect(
                    RectF(
                        ox + r.x * layout.tileWidth, oy + r.y * layout.tileHeight,
                        ox + (r.x + r.w) * layout.tileWidth, oy + (r.y + r.h) * layout.tileHeight,
                    ),
                    box,
                )
            }
        }
        return sheet
    }

    private fun encode(bmp: Bitmap, quality: Int): CameraController.CaptureResult {
        val baos = ByteArrayOutputStream(256 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
        val r = CameraController.CaptureResult(baos.toByteArray(), bmp.width, bmp.height, camera.activeCameraId)
        bmp.recycle()
        return r
    }

    private fun noFrames() = CameraOpException(
        CameraController.CAPTURE_FAILED,
        "No live frames arrived (camera closed, in use by another app, or stuck?)",
    )

    private fun rectJson(r: NormRect) = JSONObject()
        .put("x", round3(r.x.toDouble()))
        .put("y", round3(r.y.toDouble()))
        .put("w", round3(r.w.toDouble()))
        .put("h", round3(r.h.toDouble()))

    private fun round1(v: Double) = (v * 10).roundToInt() / 10.0
    private fun round3(v: Double) = (v * 1000).roundToInt() / 1000.0

    companion object {
        /** Extra time for the first frame to arrive (camera warm-up). */
        const val FIRST_FRAME_GRACE_MS = 4_000L
        const val GRID_COLS = 32
        const val GRID_ROWS = 24
        const val MAX_ROIS = 8
    }
}
