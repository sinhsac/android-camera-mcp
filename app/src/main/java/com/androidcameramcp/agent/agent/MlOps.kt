package com.androidcameramcp.agent.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.NormRect
import com.androidcameramcp.agent.vision.ml.Detection2D
import com.androidcameramcp.agent.vision.ml.HandInfo
import com.androidcameramcp.agent.vision.ml.MlCapabilityProbe
import com.androidcameramcp.agent.vision.ml.MlEngine
import com.androidcameramcp.agent.vision.ml.ModelCatalog
import com.androidcameramcp.agent.vision.ml.ModelStore
import com.androidcameramcp.agent.vision.ml.SegMask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Glue between the agent protocol and the optional on-device models:
 * model management (`ml` action), detections for `analyze`, face blur,
 * object cut-out, and waits driven by hands / gestures.
 */
class MlOps(private val context: Context, private val camera: CameraController) {
    private val tag = "MlOps"
    val store = ModelStore(context)
    val engine = MlEngine(context, store)

    /** Compact summary for the capabilities message. */
    fun capabilitiesJson(): JSONObject {
        val p = MlCapabilityProbe.profile(context)
        return JSONObject().apply {
            put("tier", p.tier.label)
            put("ready", JSONArray(ModelCatalog.ALL.filter { store.isEnabled(it) && store.isReady(it) }.map { it.id }))
            put("always_blur_faces", store.alwaysBlurFaces)
        }
    }

    // ---- ml action ----

    /** op: status | enable | disable | download | benchmark | delete | blur_faces. */
    suspend fun manage(params: JSONObject): JSONObject {
        val op = params.optString("op", "status").lowercase()
        if (op == "status") return engine.status()
        if (op == "blur_faces") {
            val on = params.optBoolean("enabled", true)
            if (on) requireModel(ModelCatalog.FACES)
            store.alwaysBlurFaces = on
            return engine.status()
        }
        val id = params.optString("model", "")
        val spec = ModelCatalog.byId(id)
            ?: throw CameraOpException("INVALID_ARGUMENT", "Unknown model '$id'. Known: ${ModelCatalog.ALL.map { it.id }}")
        when (op) {
            "enable" -> {
                if (!store.isReady(spec)) store.download(spec)
                store.setEnabled(spec, true)
                if (store.benchmark(spec) == null && params.optBoolean("benchmark", true)) {
                    try {
                        engine.benchmark(spec)
                    } catch (e: CameraOpException) {
                        TraceLog.w(tag, "Benchmark of ${spec.id} failed: ${e.message}")
                    }
                }
            }
            "disable" -> {
                store.setEnabled(spec, false)
                engine.unloadAll()
            }
            "download" -> store.download(spec)
            "benchmark" -> engine.benchmark(spec)
            "delete" -> {
                engine.unloadAll()
                store.delete(spec)
                if (spec == ModelCatalog.FACES) store.alwaysBlurFaces = false
            }
            else -> throw CameraOpException(
                "INVALID_ARGUMENT",
                "op must be status | enable | disable | download | benchmark | delete | blur_faces",
            )
        }
        return engine.status()
    }

    private fun requireModel(spec: com.androidcameramcp.agent.vision.ml.ModelSpec) {
        if (!store.isEnabled(spec) || !store.isReady(spec)) {
            throw CameraOpException(
                "ML_NOT_ENABLED",
                "Model '${spec.id}' must be enabled first: camera_ml(action=\"enable\", model=\"${spec.id}\")",
            )
        }
    }

    // ---- analyze: detections ----

    /** Run the requested detectors on an analysed bitmap; coordinates are 0..1 of that bitmap. */
    suspend fun detect(bitmap: Bitmap, kinds: List<String>): JSONObject {
        val out = JSONObject()
        for (kind in kinds.map { it.trim().lowercase() }.distinct()) {
            val t0 = SystemClock.elapsedRealtime()
            when (kind) {
                "hands", "gestures" -> out.put("hands", JSONArray(engine.hands(bitmap).map { handJson(it) }))
                "faces" -> out.put("faces", JSONArray(engine.faces(bitmap).map { detJson(it) }))
                "objects" -> out.put("objects", JSONArray(engine.objects(bitmap).map { detJson(it) }))
                else -> throw CameraOpException("INVALID_ARGUMENT", "detect items must be hands | faces | objects")
            }
            out.put("${kind}_ms", SystemClock.elapsedRealtime() - t0)
        }
        return out
    }

    // ---- face blur ----

    /** True when images must be blurred: asked for, or the "always blur faces" setting is on. */
    fun wantsBlur(params: JSONObject): Boolean =
        params.optBoolean("privacy_blur", false) ||
            (store.alwaysBlurFaces && store.isEnabled(ModelCatalog.FACES) && store.isReady(ModelCatalog.FACES))

    /** Pixelate every detected face in a JPEG. Returns the new JPEG and the face count. */
    suspend fun blurFaces(jpeg: ByteArray, quality: Int, png: Boolean = false): Pair<ByteArray, Int> {
        requireModel(ModelCatalog.FACES)
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: throw CameraOpException("CAPTURE_FAILED", "Could not decode image for face blur")
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true).also { src.recycle() }
        try {
            val faces = engine.faces(bmp)
            if (faces.isEmpty()) return jpeg to 0
            withContext(Dispatchers.Default) {
                val canvas = Canvas(bmp)
                for (f in faces) {
                    val r = expand(f.box, 0.2f).toRect(bmp.width, bmp.height)
                    if (r.width() < 2 || r.height() < 2) continue
                    val region = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
                    val small = Bitmap.createScaledBitmap(region, max(1, r.width() / 16), max(1, r.height() / 16), true)
                    canvas.drawBitmap(small, null, r, Paint())
                    small.recycle()
                    region.recycle()
                }
            }
            if (png) {
                val baos = ByteArrayOutputStream(512 * 1024)
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                return baos.toByteArray() to faces.size
            }
            return encode(bmp, quality) to faces.size
        } finally {
            bmp.recycle()
        }
    }

    // ---- cut-out ----

    /** What to cut out, in coordinates of the captured image (0..1). */
    sealed interface CutSelection {
        data class Point(val p: NormPoint) : CutSelection
        data class Box(val r: NormRect) : CutSelection
        data class Label(val name: String) : CutSelection
    }

    /**
     * Isolate one object from a full-resolution JPEG.
     * 1. Segment on a <= 1024 px copy (fast); 2. decode only the object's
     * region at native resolution (BitmapRegionDecoder, low memory);
     * 3. upscale the mask and snap its border to the real edges (guided
     * filter); 4. compose: transparent PNG, or white / black / blur / dim
     * background as JPEG.
     */
    suspend fun cutout(
        jpeg: ByteArray,
        selection: CutSelection,
        background: String,
        tight: Boolean,
        maxDimension: Int,
        featherPx: Int,
        refine: Boolean,
        allowPng: Boolean,
        quality: Int,
    ): Pair<JSONObject, CameraController.CaptureResult> {
        requireModel(ModelCatalog.SEGMENTER)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val fullW = bounds.outWidth
        val fullH = bounds.outHeight
        if (fullW <= 0 || fullH <= 0) throw CameraOpException("CAPTURE_FAILED", "Could not read the captured image")

        // 1. Segmentation copy.
        val segBmp = withContext(Dispatchers.Default) { decodeScaled(jpeg, fullW, fullH, SEG_MAX) }
        val t0 = SystemClock.elapsedRealtime()
        var labelHit: Detection2D? = null
        val mask = try {
            when (selection) {
                is CutSelection.Point -> engine.segmentAt(segBmp, selection.p)
                is CutSelection.Box -> engine.segmentBox(segBmp, selection.r)
                is CutSelection.Label -> {
                    val found = engine.objects(segBmp)
                    val want = selection.name.trim().lowercase()
                    labelHit = found.filter { it.label?.lowercase()?.contains(want) == true }.maxByOrNull { it.score }
                        ?: throw CameraOpException(
                            "INVALID_ARGUMENT",
                            "No '${selection.name}' found. Detected: " +
                                found.joinToString { "${it.label} ${"%.2f".format(java.util.Locale.US, it.score)}" }.ifEmpty { "nothing" },
                        )
                    engine.segmentBox(segBmp, labelHit!!.box)
                }
            }
        } finally {
            segBmp.recycle()
        }
        val segMs = SystemClock.elapsedRealtime() - t0

        return withContext(Dispatchers.Default) {
            val t1 = SystemClock.elapsedRealtime()
            val box = com.androidcameramcp.agent.vision.MaskOps.bounds(mask.values, mask.width, mask.height)
                ?: throw CameraOpException("ML_FAILED", "Nothing was segmented there; pick a point on the object itself or give a box")
            val area = com.androidcameramcp.agent.vision.MaskOps.area(mask.values)
            val region = if (tight) expand(box, 0.08f) else NormRect.FULL

            // 2. The region at native resolution (optionally capped).
            val regionRect = region.toRect(fullW, fullH)
            var crop = decodeRegion(jpeg, regionRect, maxDimension)
            if (crop.width.toLong() * crop.height > MAX_OUT_PIXELS) {
                val s = kotlin.math.sqrt(MAX_OUT_PIXELS.toDouble() / (crop.width.toLong() * crop.height))
                val scaled = Bitmap.createScaledBitmap(crop, max(1, (crop.width * s).toInt()), max(1, (crop.height * s).toInt()), true)
                if (scaled !== crop) crop.recycle()
                crop = scaled
            }
            val ow = crop.width
            val oh = crop.height

            // 3. Mask for the region, refined against the luma.
            val refineScale = min(1.0, REFINE_MAX.toDouble() / max(ow, oh))
            val rw = max(1, (ow * refineScale).roundToInt())
            val rh = max(1, (oh * refineScale).roundToInt())
            val sub = subMask(mask, region)
            var alpha = com.androidcameramcp.agent.vision.MaskOps.resize(sub.values, sub.width, sub.height, rw, rh)
            if (refine) {
                val guideBmp = if (rw == ow && rh == oh) crop else Bitmap.createScaledBitmap(crop, rw, rh, true)
                val guide = luma(guideBmp)
                if (guideBmp !== crop) guideBmp.recycle()
                alpha = com.androidcameramcp.agent.vision.GuidedFilter.filter(guide, alpha, rw, rh, max(3, max(rw, rh) / 160), 1e-3f)
            }
            if (featherPx > 0) {
                val r = max(1, (featherPx * refineScale).roundToInt())
                alpha = com.androidcameramcp.agent.vision.GuidedFilter.boxFilter(alpha, rw, rh, r, FloatArray(rw * rh))
            }
            if (rw != ow || rh != oh) alpha = com.androidcameramcp.agent.vision.MaskOps.resize(alpha, rw, rh, ow, oh)
            val refineMs = SystemClock.elapsedRealtime() - t1

            // 4. Compose.
            val transparent = background == "transparent" && allowPng
            val used = if (background == "transparent" && !allowPng) "white" else background
            val px = IntArray(ow * oh)
            crop.getPixels(px, 0, ow, 0, 0, ow, oh)
            val bg: IntArray? = when (used) {
                "blur" -> {
                    val small = Bitmap.createScaledBitmap(crop, max(1, ow / 24), max(1, oh / 24), true)
                    val big = Bitmap.createScaledBitmap(small, ow, oh, true)
                    IntArray(ow * oh).also { big.getPixels(it, 0, ow, 0, 0, ow, oh) }.also { small.recycle(); big.recycle() }
                }
                "dim" -> IntArray(ow * oh) { i ->
                    val c = px[i]
                    Color.rgb(Color.red(c) / 3, Color.green(c) / 3, Color.blue(c) / 3)
                }
                else -> null
            }
            crop.recycle()
            val solid = if (used == "black") Color.BLACK else Color.WHITE
            for (i in px.indices) {
                val a = alpha[i].coerceIn(0f, 1f)
                val c = px[i]
                px[i] = if (transparent) {
                    ((a * 255f).roundToInt() shl 24) or (c and 0x00FFFFFF)
                } else {
                    val b = bg?.get(i) ?: solid
                    Color.rgb(
                        (Color.red(c) * a + Color.red(b) * (1 - a)).roundToInt(),
                        (Color.green(c) * a + Color.green(b) * (1 - a)).roundToInt(),
                        (Color.blue(c) * a + Color.blue(b) * (1 - a)).roundToInt(),
                    )
                }
            }
            val out = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
            val baos = ByteArrayOutputStream(512 * 1024)
            if (transparent) {
                out.setHasAlpha(true)
                out.compress(Bitmap.CompressFormat.PNG, 100, baos)
            } else {
                out.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
            }
            out.recycle()
            val result = CameraController.CaptureResult(
                baos.toByteArray(), ow, oh, camera.activeCameraId,
                mimeType = if (transparent) "image/png" else "image/jpeg",
            )
            val meta = JSONObject().apply {
                put("object_box", rectJson(box))
                put("region", rectJson(region))
                put("area_fraction", round3(area))
                put("source_width", fullW)
                put("source_height", fullH)
                put("background", used)
                if (used != background) put("note", "transparent output needs a gateway with blob support; white background used")
                put("refined", refine)
                put("segment_ms", segMs)
                put("refine_ms", refineMs)
                when (selection) {
                    is CutSelection.Point -> put("selection", JSONObject().put("point", JSONObject().put("x", round3(selection.p.x.toDouble())).put("y", round3(selection.p.y.toDouble()))))
                    is CutSelection.Box -> put("selection", JSONObject().put("box", rectJson(selection.r)))
                    is CutSelection.Label -> put(
                        "selection",
                        JSONObject().put("label", labelHit?.label).put("score", round3((labelHit?.score ?: 0f).toDouble())).put("box", labelHit?.let { rectJson(it.box) }),
                    )
                }
            }
            meta to result
        }
    }

    /** Decode a JPEG so its long edge is about [maxSide] (ARGB_8888). */
    private fun decodeScaled(jpeg: ByteArray, w: Int, h: Int, maxSide: Int): Bitmap {
        var sample = 1
        while (max(w, h) / (sample * 2) >= maxSide) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            jpeg, 0, jpeg.size,
            BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 },
        ) ?: throw CameraOpException("CAPTURE_FAILED", "Could not decode the captured image")
        val s = min(1f, maxSide.toFloat() / max(decoded.width, decoded.height))
        if (s >= 1f) return decoded
        val scaled = Bitmap.createScaledBitmap(decoded, max(1, (decoded.width * s).toInt()), max(1, (decoded.height * s).toInt()), true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    /** Decode only [rect] of a JPEG at native resolution, or reduced so the long edge <= maxDimension (0 = native). */
    @Suppress("DEPRECATION")
    private fun decodeRegion(jpeg: ByteArray, rect: Rect, maxDimension: Int): Bitmap {
        val decoder = android.graphics.BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
            ?: throw CameraOpException("CAPTURE_FAILED", "Could not open the image for region decoding")
        try {
            var sample = 1
            if (maxDimension > 0) {
                while (max(rect.width(), rect.height()) / (sample * 2) >= maxDimension) sample *= 2
            }
            val bmp = decoder.decodeRegion(rect, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: throw CameraOpException("CAPTURE_FAILED", "Region decode failed")
            if (maxDimension <= 0 || max(bmp.width, bmp.height) <= maxDimension) return bmp
            val s = maxDimension.toFloat() / max(bmp.width, bmp.height)
            val scaled = Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * s).toInt()), max(1, (bmp.height * s).toInt()), true)
            if (scaled !== bmp) bmp.recycle()
            return scaled
        } finally {
            decoder.recycle()
        }
    }

    /** The part of [mask] inside [region] (normalized), as its own mask. */
    private fun subMask(mask: SegMask, region: NormRect): SegMask {
        val x0 = (region.x * mask.width).toInt().coerceIn(0, mask.width - 1)
        val y0 = (region.y * mask.height).toInt().coerceIn(0, mask.height - 1)
        val x1 = ((region.x + region.w) * mask.width).roundToInt().coerceIn(x0 + 1, mask.width)
        val y1 = ((region.y + region.h) * mask.height).roundToInt().coerceIn(y0 + 1, mask.height)
        val w = x1 - x0
        val h = y1 - y0
        val v = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) v[y * w + x] = mask.values[(y0 + y) * mask.width + x0 + x]
        return SegMask(w, h, v)
    }

    private fun luma(bmp: Bitmap): FloatArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return FloatArray(px.size) { i ->
            val c = px[i]
            (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
        }
    }

    // ---- waits on hands ----

    /**
     * mode: hands_clear (no hand visible for [stableMs]), gesture (a hand shows
     * [gesture]), pointing (a pointing finger held still for [stableMs]).
     * Returns metadata and the last frame (with the pointed spot marked).
     */
    suspend fun waitHands(
        mode: String,
        gesture: String,
        stableMs: Long,
        timeoutMs: Long,
        includeImage: Boolean,
        maxDimension: Int,
        quality: Int,
    ): Pair<JSONObject, CameraController.CaptureResult?> {
        requireModel(ModelCatalog.GESTURES)
        val start = SystemClock.elapsedRealtime()
        var since: Long? = null
        var lastTip: NormPoint? = null
        var checks = 0
        var last: Bitmap? = null
        var lastHands: List<HandInfo> = emptyList()
        var reason = "timeout"
        try {
            while (SystemClock.elapsedRealtime() - start < timeoutMs) {
                val bmp = camera.grabBitmap(maxDimension)
                last?.recycle()
                last = bmp
                val hands = engine.hands(bmp)
                lastHands = hands
                checks++
                val now = SystemClock.elapsedRealtime()
                val met = when (mode) {
                    "hands_clear" -> hands.isEmpty()
                    "gesture" -> hands.any { it.gesture.equals(gesture, ignoreCase = true) && it.gestureScore >= 0.6f }
                    else -> {
                        val p = hands.firstOrNull { it.pointing }
                        val steady = p != null && lastTip?.let { hypot((it.x - p.indexTip.x).toDouble(), (it.y - p.indexTip.y).toDouble()) < 0.03 } == true
                        lastTip = p?.indexTip
                        p != null && (steady || stableMs <= 0)
                    }
                }
                if (met) {
                    if (since == null) since = now
                    val needed = if (mode == "gesture") 0L else stableMs
                    if (now - since!! >= needed) {
                        reason = mode
                        break
                    }
                } else {
                    since = null
                }
                delay(120)
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            val pointing = lastHands.firstOrNull { it.pointing }
            val meta = JSONObject().apply {
                put("triggered", reason != "timeout")
                put("reason", reason)
                put("mode", mode)
                put("elapsed_ms", elapsed)
                put("checks", checks)
                put("hands", JSONArray(lastHands.map { handJson(it) }))
                if (mode == "pointing" && pointing != null) {
                    put("point", JSONObject().put("x", round3(pointing.indexTip.x.toDouble())).put("y", round3(pointing.indexTip.y.toDouble())))
                }
                if (mode == "gesture") put("gesture", gesture)
            }
            val img = last
            if (!includeImage || img == null) return meta to null
            val image = withContext(Dispatchers.Default) {
                val marked = img.copy(Bitmap.Config.ARGB_8888, true)
                if (pointing != null) {
                    val c = Canvas(marked)
                    val r = max(8f, min(marked.width, marked.height) * 0.035f)
                    val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.rgb(255, 40, 40)
                        style = Paint.Style.STROKE
                        strokeWidth = r / 3
                    }
                    c.drawCircle(pointing.indexTip.x * marked.width, pointing.indexTip.y * marked.height, r, ring)
                }
                CameraController.CaptureResult(encode(marked, quality), marked.width, marked.height, camera.activeCameraId)
                    .also { marked.recycle() }
            }
            return meta to image
        } finally {
            last?.recycle()
        }
    }

    // ---- helpers ----

    private fun handJson(h: HandInfo) = JSONObject().apply {
        put("handedness", h.handedness)
        put("score", round3(h.score.toDouble()))
        put("gesture", h.gesture ?: JSONObject.NULL)
        put("gesture_score", round3(h.gestureScore.toDouble()))
        put("box", rectJson(h.box))
        put("index_tip", JSONObject().put("x", round3(h.indexTip.x.toDouble())).put("y", round3(h.indexTip.y.toDouble())))
        put("pointing", h.pointing)
    }

    private fun detJson(d: Detection2D) = JSONObject().apply {
        put("label", d.label ?: JSONObject.NULL)
        put("score", round3(d.score.toDouble()))
        put("box", rectJson(d.box))
    }

    private fun expand(r: NormRect, by: Float): NormRect {
        val dx = r.w * by
        val dy = r.h * by
        val x = (r.x - dx).coerceAtLeast(0f)
        val y = (r.y - dy).coerceAtLeast(0f)
        return NormRect(x, y, min(1f - x, r.w + 2 * dx), min(1f - y, r.h + 2 * dy))
    }

    private fun NormRect.toRect(w: Int, h: Int) = Rect(
        (x * w).toInt().coerceIn(0, w - 1),
        (y * h).toInt().coerceIn(0, h - 1),
        ((x + this.w) * w).toInt().coerceIn(1, w),
        ((y + this.h) * h).toInt().coerceIn(1, h),
    )

    private fun encode(bmp: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream(256 * 1024)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), baos)
        return baos.toByteArray()
    }

    private fun rectJson(r: NormRect) = JSONObject()
        .put("x", round3(r.x.toDouble()))
        .put("y", round3(r.y.toDouble()))
        .put("w", round3(r.w.toDouble()))
        .put("h", round3(r.h.toDouble()))

    private fun round3(v: Double) = Math.round(v * 1000) / 1000.0

    fun close() = engine.close()

    companion object {
        /** Long edge of the copy the segmenter sees. */
        private const val SEG_MAX = 1024
        /** Long edge at which the mask border is refined. */
        private const val REFINE_MAX = 1600
        /** Cap for the composed output (memory). */
        private const val MAX_OUT_PIXELS = 8_000_000L
    }
}
