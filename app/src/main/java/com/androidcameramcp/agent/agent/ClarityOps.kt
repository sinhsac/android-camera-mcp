package com.androidcameramcp.agent.agent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.os.SystemClock
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.vision.Clarity
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.NormRect
import com.androidcameramcp.agent.vision.RoiMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Clearer stills of a small region (camera_capture options):
 * - focus_on_crop: one AF + AE scan at the crop centre before the shot, then
 *   the previous focus mode is put back;
 * - ensure_sharp: focus on the crop (unless the user set the focus), then
 *   shoot until two stills agree on the focus measure (max 3) and keep the
 *   sharpest; disagreement means vibration or motion;
 * - stack: N stills, drop the blurred ones, align (translation) and average
 *   them. Noise falls by about sqrt(N) on a static scene: small print, LEDs
 *   and markings in poor light. No generative "super resolution": it would
 *   invent characters.
 * Runs inside the camera lock; heavy pixel work runs on Dispatchers.Default.
 */
class ClarityOps(private val camera: CameraController) {

    data class Options(val focusOnCrop: Boolean, val ensureSharp: Boolean, val stack: Int) {
        val active: Boolean get() = focusOnCrop || ensureSharp || stack > 1
    }

    suspend fun capture(
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        crop: CameraController.CropRect?,
        opts: Options,
        explicitFocus: Boolean,
    ): Pair<CameraController.CaptureResult, JSONObject> {
        val info = JSONObject()
        val before = camera.focusState()
        var focusChanged = false
        val (autofocus, focusAtPoint) = camera.focusSupport()
        val c = crop?.clamped()
        val centre = if (c != null) NormPoint(c.x + c.w / 2, c.y + c.h / 2) else NormPoint(0.5f, 0.5f)

        suspend fun refocus(): JSONObject? {
            if (!autofocus) return null
            focusChanged = true
            return camera.setFocus("auto", null, if (focusAtPoint) centre else null)
        }

        try {
            // ensure_sharp also focuses on the crop, unless the user chose the focus.
            val userFocus = explicitFocus || before.mode == "manual" || (before.mode == "auto" && before.point != null)
            if (opts.focusOnCrop || (opts.ensureSharp && !userFocus)) {
                info.put(
                    "focus_on_crop",
                    when {
                        explicitFocus -> JSONObject().put("skipped", "focus_x/focus_y given")
                        !focusAtPoint -> JSONObject().put("skipped", "this camera cannot focus on a point")
                        else -> refocus()
                    },
                )
            }
            if (opts.ensureSharp && opts.stack > 1) {
                info.put("ensure_sharp", JSONObject().put("note", "stack drops blurred frames itself"))
            }
            val result = when {
                opts.stack > 1 -> stack(opts.stack, quality, maxWidth, maxHeight, c, info)
                opts.ensureSharp -> sharpest(quality, maxWidth, maxHeight, c, info)
                else -> camera.capture(quality, maxWidth, maxHeight, c)
            }
            if (focusChanged) info.put("focus_restored", before.mode)
            return result to info
        } finally {
            if (focusChanged) {
                withContext(NonCancellable) {
                    try {
                        camera.restoreFocus(before)
                    } catch (t: Throwable) {
                        TraceLog.w(TAG, "Could not restore focus mode ${before.mode}", t)
                    }
                }
            }
        }
    }

    // ---- ensure_sharp ----

    /**
     * Shoot until two stills agree on the focus measure (at most
     * [MAX_SHARP_ATTEMPTS]) and keep the sharpest. Stills are only compared
     * with stills: a live video frame is far noisier in dim light, and noise
     * reads as detail. Disagreement means vibration or motion blur.
     */
    private suspend fun sharpest(
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        crop: CameraController.CropRect?,
        info: JSONObject,
    ): CameraController.CaptureResult {
        val shots = ArrayList<Pair<CameraController.RawStill, Clarity.Score>>()
        var captureMs = 0L
        var steady = false
        while (shots.size < MAX_SHARP_ATTEMPTS) {
            val raw = camera.captureRaw()
            captureMs += raw.captureMs
            val s = withContext(Dispatchers.Default) { stillScore(raw, crop, SCORE_SIDE) }
            steady = s.flat || shots.any { (_, o) ->
                o.flat || min(o.value, s.value) >= AGREE_RATIO * max(o.value, s.value)
            }
            shots += raw to s
            if (steady) break
        }
        val best = shots.indices.maxByOrNull { shots[it].second.value } ?: 0
        info.put(
            "ensure_sharp",
            JSONObject()
                .put("attempts", shots.size)
                .put("scores", JSONArray(shots.map { round3(it.second.value) }))
                .put("kept", best + 1)
                .put("steady", steady)
                .put("flat", shots[best].second.flat),
        )
        val out = camera.encodeStill(shots[best].first, quality, maxWidth, maxHeight, crop)
        return out.copy(captureMs = captureMs)
    }

    // ---- stack ----

    private suspend fun stack(
        n: Int,
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        crop: CameraController.CropRect?,
        info: JSONObject,
    ): CameraController.CaptureResult {
        val t0 = SystemClock.elapsedRealtime()
        val raws = ArrayList<CameraController.RawStill>(n)
        repeat(n) { raws += camera.captureRaw() }
        val captureMs = SystemClock.elapsedRealtime() - t0
        val t1 = SystemClock.elapsedRealtime()
        val out = withContext(Dispatchers.Default) { stackRaws(raws, quality, maxWidth, maxHeight, crop, info) }
        return out.copy(captureMs = captureMs, encodeMs = SystemClock.elapsedRealtime() - t1)
    }

    private fun stackRaws(
        raws: List<CameraController.RawStill>,
        quality: Int,
        maxWidth: Int?,
        maxHeight: Int?,
        crop: CameraController.CropRect?,
        info: JSONObject,
    ): CameraController.CaptureResult {
        val first = raws[0]
        val (fw, fh) = jpegSize(first.jpeg)
        val rect = bufferRect(crop, first.rotation, fw, fh)
        val swap = first.rotation % 180 != 0
        val uprightW = if (swap) rect.height() else rect.width()
        val uprightH = if (swap) rect.width() else rect.height()
        // Stack at the output size: max_dimension / width / height, at most STACK_MAX_PIXELS.
        val pixelCap = sqrt(STACK_MAX_PIXELS.toDouble() / (rect.width().toLong() * rect.height()))
        val wanted = minOf(
            1.0,
            maxWidth?.let { it.toDouble() / uprightW } ?: 1.0,
            maxHeight?.let { it.toDouble() / uprightH } ?: 1.0,
        )
        val scale = min(wanted, pixelCap)
        val tw = max(1, (rect.width() * scale).roundToInt())
        val th = max(1, (rect.height() * scale).roundToInt())
        var sample = 1
        while (rect.width() / (sample * 2) >= tw && rect.height() / (sample * 2) >= th) sample *= 2

        // Pass 1: focus measure of every frame; drop the blurred ones.
        val scores = raws.map { stillScore(it, rect, SCORE_SIDE) }
        val bestIdx = scores.indices.maxByOrNull { scores[it].value } ?: 0
        val bestScore = scores[bestIdx]
        val frames = JSONArray()
        val keep = raws.indices.filter { i -> bestScore.flat || scores[i].value >= KEEP_RATIO * bestScore.value }

        // Pass 2: align each kept frame to the sharpest one and average.
        val refArgb = decodeArgb(raws[bestIdx].jpeg, rect, sample, tw, th)
        val refLuma = Clarity.luma(refArgb)
        val contrast = Clarity.meanAbsDeviation(refLuma, tw, th)
        val acc = Clarity.Accumulator(tw, th)
        acc.add(refArgb, Clarity.Shift(0, 0))
        val radius = (max(tw, th) * 0.03).roundToInt().coerceIn(8, 64)
        val status = arrayOfNulls<JSONObject>(raws.size)
        val aligned = ArrayList<Pair<Int, Clarity.Shift>>()
        status[bestIdx] = JSONObject().put("used", true).put("reference", true)
        for (i in raws.indices) {
            if (i == bestIdx) continue
            if (i !in keep) {
                status[i] = JSONObject().put("used", false).put("why", "blurred")
                continue
            }
            if (jpegSize(raws[i].jpeg) != (fw to fh) || raws[i].rotation != first.rotation) {
                status[i] = JSONObject().put("used", false).put("why", "different size")
                continue
            }
            val argb = decodeArgb(raws[i].jpeg, rect, sample, tw, th)
            val shift = Clarity.align(refLuma, Clarity.luma(argb), tw, th, radius)
            status[i] = JSONObject()
                .put("used", true)
                .put("shift", JSONArray().put(shift.dx).put(shift.dy))
                .put("residual", round3(shift.residual))
            acc.add(argb, shift)
            aligned += i to shift
        }
        // Take frames where the scene moved back out (decoded again: holding
        // every frame's pixels would cost too much memory).
        val moved = Clarity.movedFrames(aligned.map { it.second.residual }, contrast)
        aligned.forEachIndexed { k, (i, shift) ->
            if (moved[k]) {
                acc.remove(decodeArgb(raws[i].jpeg, rect, sample, tw, th), shift)
                status[i]!!.put("used", false).put("why", "scene moved")
            }
        }
        raws.indices.forEach { i -> frames.put(status[i]!!.put("score", round3(scores[i].value))) }

        val stacked = Bitmap.createBitmap(acc.result(), tw, th, Bitmap.Config.ARGB_8888)
        val upright = if (first.rotation == 0) stacked else {
            Bitmap.createBitmap(stacked, 0, 0, tw, th, Matrix().apply { postRotate(first.rotation.toFloat()) }, true)
                .also { if (it !== stacked) stacked.recycle() }
        }
        try {
            val bytes = ByteArrayOutputStream().use { os ->
                upright.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), os)
                os.toByteArray()
            }
            info.put(
                "stack",
                JSONObject()
                    .put("requested", raws.size)
                    .put("used", acc.frames)
                    .put("frames", frames)
                    .put("contrast", round3(contrast))
                    .put("reduced_for_memory", pixelCap < wanted)
                    .put("note", "translation-only alignment; for a still scene on a rig or stand"),
            )
            return CameraController.CaptureResult(bytes, upright.width, upright.height, first.cameraId, crop = crop)
        } finally {
            upright.recycle()
        }
    }

    // ---- helpers ----

    /** Focus measure of a still's region, at [side] px on the long edge. */
    private fun stillScore(raw: CameraController.RawStill, crop: CameraController.CropRect?, side: Int): Clarity.Score {
        val (fw, fh) = jpegSize(raw.jpeg)
        return stillScore(raw, bufferRect(crop, raw.rotation, fw, fh), side)
    }

    private fun stillScore(raw: CameraController.RawStill, rect: Rect, side: Int): Clarity.Score {
        var sample = 1
        while (max(rect.width(), rect.height()) / (sample * 2) >= side) sample *= 2
        val bmp = decodeRegion(raw.jpeg, rect, sample)
        try {
            return score(bmp, side)
        } finally {
            bmp.recycle()
        }
    }

    /** Area-average to [side] px on the long edge, then the focus measure (rotation does not matter). */
    private fun score(bmp: Bitmap, side: Int): Clarity.Score {
        val argb = IntArray(bmp.width * bmp.height)
        bmp.getPixels(argb, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val (w, h) = Clarity.fit(bmp.width, bmp.height, side)
        return Clarity.sharpness(Clarity.resize(Clarity.luma(argb), bmp.width, bmp.height, w, h), w, h)
    }

    private fun decodeArgb(jpeg: ByteArray, rect: Rect, sample: Int, w: Int, h: Int): IntArray {
        var bmp = decodeRegion(jpeg, rect, sample)
        if (bmp.width != w || bmp.height != h) {
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        try {
            val argb = IntArray(w * h)
            bmp.getPixels(argb, 0, w, 0, 0, w, h)
            return argb
        } finally {
            bmp.recycle()
        }
    }

    private fun jpegSize(jpeg: ByteArray): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw CameraOpException("CAPTURE_FAILED", "Camera returned an unreadable JPEG")
        return o.outWidth to o.outHeight
    }

    /** The crop (upright, normalized) as a pixel rectangle of the sensor-oriented JPEG. */
    private fun bufferRect(crop: CameraController.CropRect?, rotation: Int, fw: Int, fh: Int): Rect {
        if (crop == null) return Rect(0, 0, fw, fh)
        val c = crop.clamped()
        val b = RoiMapper.uprightRectToBuffer(NormRect(c.x, c.y, c.w, c.h), rotation)
        val l = (b.x * fw).toInt().coerceIn(0, fw - 1)
        val t = (b.y * fh).toInt().coerceIn(0, fh - 1)
        val r = ((b.x + b.w) * fw).roundToInt().coerceIn(l + 1, fw)
        val bt = ((b.y + b.h) * fh).roundToInt().coerceIn(t + 1, fh)
        return Rect(l, t, r, bt)
    }

    @Suppress("DEPRECATION")
    private fun decodeRegion(jpeg: ByteArray, rect: Rect, sample: Int): Bitmap {
        val decoder = android.graphics.BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
            ?: throw CameraOpException("CAPTURE_FAILED", "Could not open the still for region decoding")
        try {
            return decoder.decodeRegion(rect, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: throw CameraOpException("CAPTURE_FAILED", "Region decode failed")
        } finally {
            decoder.recycle()
        }
    }

    private fun round3(v: Double) = (v * 1000).roundToInt() / 1000.0

    companion object {
        private const val TAG = "ClarityOps"
        /** Long edge used to compare focus between frames. */
        const val SCORE_SIDE = 384
        const val MAX_SHARP_ATTEMPTS = 3
        /** Two stills "agree" when the lower focus measure is at least this share of the higher. */
        const val AGREE_RATIO = 0.85
        /** Stack frames below this share of the sharpest frame's focus measure are dropped. */
        const val KEEP_RATIO = 0.75
        /** Memory bound for stacking (~7 bytes a pixel of sums plus working planes). */
        const val STACK_MAX_PIXELS = 6_000_000
        const val MAX_STACK = 8
    }
}
