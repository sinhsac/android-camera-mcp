package com.androidcameramcp.agent.vision.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.PowerManager
import android.os.SystemClock
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import com.androidcameramcp.agent.vision.NormPoint
import com.androidcameramcp.agent.vision.NormRect
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.components.containers.NormalizedKeypoint
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenterOptions
import com.google.mediapipe.tasks.vision.interactivesegmenter.Stroke
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.FileInputStream
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.hypot

/** A detected hand. Coordinates are normalized to the analysed image. */
data class HandInfo(
    val handedness: String,
    val score: Float,
    val gesture: String?,
    val gestureScore: Float,
    val box: NormRect,
    val indexTip: NormPoint,
    /** Index finger extended, the other fingers curled: the person is pointing at [indexTip]. */
    val pointing: Boolean,
)

data class Detection2D(val label: String?, val score: Float, val box: NormRect)

/** Foreground confidence per pixel (0..1), row-major, at the model's output size. */
class SegMask(val width: Int, val height: Int, val values: FloatArray)

/**
 * Runs the optional MediaPipe models. Each model is created on first use with
 * the backend its benchmark chose (GPU / NPU / CPU, falling back when one
 * cannot be created), runs on one dedicated thread, and is unloaded after
 * [IDLE_UNLOAD_MS] without use. At a SEVERE thermal state only the CPU is used.
 */
class MlEngine(private val context: Context, val store: ModelStore) : AutoCloseable {
    private val tag = "MlEngine"
    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ml") }
    private val dispatcher = executor.asCoroutineDispatcher()

    private class Loaded(val task: AutoCloseable, val backend: String) {
        var lastUsed = SystemClock.elapsedRealtime()
    }

    private val loaded = HashMap<String, Loaded>()

    init {
        executor.scheduleWithFixedDelay({ unloadIdle() }, 60, 60, TimeUnit.SECONDS)
    }

    // ---- public API (all suspend, run on the ml thread) ----

    suspend fun hands(bitmap: Bitmap): List<HandInfo> = run(ModelCatalog.GESTURES) { task ->
        val r = (task as GestureRecognizer).recognize(BitmapImageBuilder(bitmap).build())
        r.landmarks().indices.map { i ->
            val lm = r.landmarks()[i]
            val pts = lm.map { NormPoint(it.x(), it.y()) }
            val hand = r.handedness().getOrNull(i)?.firstOrNull()
            val gesture = r.gestures().getOrNull(i)?.firstOrNull()
            val gestureName = gesture?.categoryName()?.takeIf { it.isNotBlank() && it != "None" }
            HandInfo(
                handedness = hand?.categoryName() ?: "unknown",
                score = hand?.score() ?: 0f,
                gesture = gestureName,
                gestureScore = gesture?.score() ?: 0f,
                box = boundsOf(pts),
                indexTip = pts.getOrElse(8) { pts.first() },
                pointing = gestureName == "Pointing_Up" || isPointing(pts),
            )
        }
    }

    suspend fun faces(bitmap: Bitmap): List<Detection2D> = run(ModelCatalog.FACES) { task ->
        (task as FaceDetector).detect(BitmapImageBuilder(bitmap).build()).detections().map { d ->
            Detection2D("face", d.categories().firstOrNull()?.score() ?: 0f, normBox(d.boundingBox(), bitmap))
        }
    }

    suspend fun objects(bitmap: Bitmap): List<Detection2D> = run(ModelCatalog.OBJECTS) { task ->
        (task as ObjectDetector).detect(BitmapImageBuilder(bitmap).build()).detections().map { d ->
            val c = d.categories().firstOrNull()
            Detection2D(c?.categoryName(), c?.score() ?: 0f, normBox(d.boundingBox(), bitmap))
        }
    }

    /** Segment the object at [point] (normalized coords of [bitmap]). */
    suspend fun segmentAt(bitmap: Bitmap, point: NormPoint): SegMask =
        segmentStrokes(bitmap, listOf(positive(listOf(point))))

    /**
     * Segment the object inside [box] (normalized coords of [bitmap]): a lasso
     * stroke around the box; if that finds nothing, positive points inside it.
     * The result is clipped to the box (plus a small margin).
     */
    suspend fun segmentBox(bitmap: Bitmap, box: NormRect): SegMask {
        val lasso = Stroke.builder()
            .setBrushMode(Stroke.BrushMode.LASSO)
            .setPoints(boxOutline(box).map { NormalizedKeypoint.create(it.x, it.y) })
            .setCompleted(true)
            .build()
        var mask = segmentStrokes(bitmap, listOf(lasso))
        if (com.androidcameramcp.agent.vision.MaskOps.area(mask.values) < 0.001) {
            val cx = box.x + box.w / 2
            val cy = box.y + box.h / 2
            val inner = listOf(
                NormPoint(cx, cy),
                NormPoint(box.x + box.w * 0.3f, cy), NormPoint(box.x + box.w * 0.7f, cy),
                NormPoint(cx, box.y + box.h * 0.3f), NormPoint(cx, box.y + box.h * 0.7f),
            )
            mask = segmentStrokes(bitmap, listOf(positive(inner)))
        }
        val margin = 0.05f
        com.androidcameramcp.agent.vision.MaskOps.clipTo(
            mask.values, mask.width, mask.height,
            NormRect(box.x - box.w * margin, box.y - box.h * margin, box.w * (1 + 2 * margin), box.h * (1 + 2 * margin)),
        )
        return mask
    }

    private suspend fun segmentStrokes(bitmap: Bitmap, strokes: List<Stroke>): SegMask = run(ModelCatalog.SEGMENTER) { task ->
        val seg = (task as SegmenterHandle).seg
        seg.setImage(BitmapImageBuilder(bitmap).build())
        val mask = seg.segment(strokes)
        try {
            readMask(mask.width, mask.height, ByteBufferExtractor.extract(mask))
        } finally {
            mask.close()
        }
    }

    private fun positive(points: List<NormPoint>): Stroke = Stroke.builder()
        .setBrushMode(Stroke.BrushMode.POSITIVE)
        .setPoints(points.map { NormalizedKeypoint.create(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f)) })
        .setCompleted(true)
        .build()

    /** Closed polygon along the box border (corners and edge midpoints). */
    private fun boxOutline(b: NormRect): List<NormPoint> {
        val x0 = b.x.coerceIn(0f, 1f)
        val y0 = b.y.coerceIn(0f, 1f)
        val x1 = (b.x + b.w).coerceIn(0f, 1f)
        val y1 = (b.y + b.h).coerceIn(0f, 1f)
        val xm = (x0 + x1) / 2
        val ym = (y0 + y1) / 2
        return listOf(
            NormPoint(x0, y0), NormPoint(xm, y0), NormPoint(x1, y0), NormPoint(x1, ym),
            NormPoint(x1, y1), NormPoint(xm, y1), NormPoint(x0, y1), NormPoint(x0, ym), NormPoint(x0, y0),
        )
    }

    /** Status for camera_ml / camera_info: tier, device and every model's state. */
    fun status(): JSONObject {
        val p = MlCapabilityProbe.profile(context)
        val recommended = ModelCatalog.recommended(p.tier).map { it.id }.toSet()
        return JSONObject().apply {
            put("tier", p.tier.label)
            put(
                "device",
                JSONObject()
                    .put("soc", p.soc)
                    .put("ram_mb", p.totalRamMb)
                    .put("gpu", p.gpuRenderer)
                    .put("gles", p.glesVersion)
                    .put("opencl", p.openCl)
                    .put("play_services", p.playServices)
                    .put("cpu_cores", p.cpuCores),
            )
            put("always_blur_faces", store.alwaysBlurFaces)
            put(
                "models",
                org.json.JSONArray(
                    ModelCatalog.ALL.map { m ->
                        JSONObject().apply {
                            put("id", m.id)
                            put("title", m.title)
                            put("description", m.description)
                            put("size_mb", Math.round(m.sizeBytes / 100_000.0) / 10.0)
                            put("recommended", m.id in recommended)
                            put("enabled", store.isEnabled(m))
                            put("state", store.state(m))
                            store.benchmark(m)?.let { put("benchmark", it) }
                            synchronized(loaded) { loaded[m.id] }?.let { put("loaded_backend", it.backend) }
                        }
                    }
                ),
            )
        }
    }

    /** Time the model on GPU, NPU and CPU; remember the fastest backend that works. */
    suspend fun benchmark(spec: ModelSpec): JSONObject = withContext(dispatcher) {
        if (!store.isReady(spec)) throw notReady(spec)
        unload(spec.id)
        val img = syntheticImage()
        val results = JSONObject()
        var best: Pair<String, Double>? = null
        for (d in listOf(Delegate.GPU, Delegate.NPU, Delegate.CPU)) {
            val name = d.name.lowercase()
            try {
                val task = create(spec, d)
                try {
                    inferOnce(spec, task, img) // warm-up (GPU shader compile, NPU graph prep)
                    val times = (1..5).map {
                        val t0 = System.nanoTime()
                        inferOnce(spec, task, img)
                        (System.nanoTime() - t0) / 1e6
                    }.sorted()
                    val p50 = times[2]
                    results.put(name, JSONObject().put("p50_ms", round1(p50)).put("max_ms", round1(times.last())))
                    if (best == null || p50 < best!!.second) best = name to p50
                } finally {
                    task.close()
                }
            } catch (t: Throwable) {
                results.put(name, JSONObject().put("error", (t.message ?: t.javaClass.simpleName).take(160)))
            }
        }
        img.recycle()
        val b = best ?: throw CameraOpException("ML_FAILED", "No backend could run ${spec.id}: $results")
        val out = JSONObject().put("backend", b.first).put("p50_ms", round1(b.second)).put("results", results)
        store.saveBenchmark(spec, out)
        TraceLog.i(tag, "Benchmark ${spec.id}: $out")
        out
    }

    fun unloadAll() = executor.execute { synchronized(loaded) { loaded.keys.toList() }.forEach { unload(it) } }

    override fun close() {
        unloadAll()
        executor.shutdown()
    }

    // ---- internals ----

    private suspend fun <T> run(spec: ModelSpec, block: (AutoCloseable) -> T): T = withContext(dispatcher) {
        if (!store.isEnabled(spec)) {
            throw CameraOpException(
                "ML_NOT_ENABLED",
                "Model '${spec.id}' is off. Enable it on the phone (Settings → On-device AI) or with " +
                    "camera_ml(action=\"enable\", model=\"${spec.id}\").",
            )
        }
        if (!store.isReady(spec)) throw notReady(spec)
        val l = obtain(spec)
        l.lastUsed = SystemClock.elapsedRealtime()
        block(l.task)
    }

    private fun notReady(spec: ModelSpec) = CameraOpException(
        "ML_NOT_ENABLED",
        "Model '${spec.id}' is not downloaded. Use camera_ml(action=\"download\", model=\"${spec.id}\") " +
            "or adb push ${spec.fileName} into ${store.sideloadDir}.",
    )

    private fun obtain(spec: ModelSpec): Loaded {
        synchronized(loaded) { loaded[spec.id] }?.let { return it }
        val hot = thermalSevere()
        val preferred = store.benchmark(spec)?.optString("backend")?.let { delegateOf(it) }
        val order = if (hot) listOf(Delegate.CPU) else listOfNotNull(preferred, Delegate.GPU, Delegate.CPU).distinct()
        var last: Throwable? = null
        for (d in order) {
            try {
                val task = create(spec, d)
                val l = Loaded(task, d.name.lowercase())
                synchronized(loaded) { loaded[spec.id] = l }
                TraceLog.i(tag, "Loaded ${spec.id} on ${l.backend}" + if (hot) " (thermal: CPU only)" else "")
                return l
            } catch (t: Throwable) {
                last = t
                TraceLog.w(tag, "Could not load ${spec.id} on $d: ${t.message}")
            }
        }
        throw CameraOpException("ML_FAILED", "Could not load model '${spec.id}': ${last?.message}")
    }

    /** InteractiveSegmenter plus the file descriptor its model was opened from. */
    private class SegmenterHandle(
        val seg: InteractiveSegmenter,
        private val pfd: android.os.ParcelFileDescriptor?,
    ) : AutoCloseable {
        override fun close() {
            try {
                seg.close()
            } finally {
                pfd?.close()
            }
        }
    }

    private fun create(spec: ModelSpec, delegate: Delegate): AutoCloseable {
        if (spec.id == ModelCatalog.SEGMENTER.id) return createSegmenter(spec, delegate)
        val base = BaseOptions.builder()
            .setModelAssetBuffer(map(spec))
            .setDelegate(delegate)
            .build()
        return when (spec.id) {
            ModelCatalog.GESTURES.id -> GestureRecognizer.createFromOptions(
                context,
                GestureRecognizer.GestureRecognizerOptions.builder()
                    .setBaseOptions(base)
                    .setRunningMode(RunningMode.IMAGE)
                    .setNumHands(2)
                    .setMinHandDetectionConfidence(0.5f)
                    .build(),
            )
            ModelCatalog.FACES.id -> FaceDetector.createFromOptions(
                context,
                FaceDetector.FaceDetectorOptions.builder()
                    .setBaseOptions(base)
                    .setRunningMode(RunningMode.IMAGE)
                    .setMinDetectionConfidence(0.5f)
                    .build(),
            )
            ModelCatalog.OBJECTS.id -> ObjectDetector.createFromOptions(
                context,
                ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(base)
                    .setRunningMode(RunningMode.IMAGE)
                    .setMaxResults(10)
                    .setScoreThreshold(0.35f)
                    .build(),
            )
            else -> throw IllegalArgumentException("unknown model ${spec.id}")
        }
    }

    /**
     * tasks-vision 1.3's InteractiveSegmenter does not accept a model given as
     * a ByteBuffer ("ExternalFile must specify at least one of ..."), so open
     * it by file descriptor, falling back to the absolute path.
     */
    private fun createSegmenter(spec: ModelSpec, delegate: Delegate): AutoCloseable {
        val file = store.file(spec)
        val pfd = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        return try {
            val base = BaseOptions.builder().setModelAssetFileDescriptor(pfd.fd).setDelegate(delegate).build()
            SegmenterHandle(
                InteractiveSegmenter.createFromOptions(context, InteractiveSegmenterOptions.builder().setBaseOptions(base).build()),
                pfd,
            )
        } catch (t: Throwable) {
            pfd.close()
            TraceLog.w(tag, "Segmenter by file descriptor failed (${t.message}); trying the file path")
            val base = BaseOptions.builder().setModelAssetPath(file.absolutePath).setDelegate(delegate).build()
            SegmenterHandle(
                InteractiveSegmenter.createFromOptions(context, InteractiveSegmenterOptions.builder().setBaseOptions(base).build()),
                null,
            )
        }
    }

    private fun inferOnce(spec: ModelSpec, task: AutoCloseable, img: Bitmap) {
        val mp = BitmapImageBuilder(img).build()
        when (task) {
            is GestureRecognizer -> task.recognize(mp)
            is FaceDetector -> task.detect(mp)
            is ObjectDetector -> task.detect(mp)
            is SegmenterHandle -> {
                task.seg.setImage(mp)
                val stroke = Stroke.builder()
                    .setBrushMode(Stroke.BrushMode.POSITIVE)
                    .setPoints(listOf(NormalizedKeypoint.create(0.5f, 0.5f)))
                    .setCompleted(true)
                    .build()
                task.seg.segment(listOf(stroke)).close()
            }
            else -> error("unknown task for ${spec.id}")
        }
    }

    private fun map(spec: ModelSpec): MappedByteBuffer =
        FileInputStream(store.file(spec)).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }

    private fun unload(id: String) {
        val l = synchronized(loaded) { loaded.remove(id) } ?: return
        try {
            l.task.close()
        } catch (t: Throwable) {
            TraceLog.w(tag, "Closing $id failed", t)
        }
        TraceLog.i(tag, "Unloaded $id")
    }

    private fun unloadIdle() {
        val now = SystemClock.elapsedRealtime()
        val idle = synchronized(loaded) { loaded.filterValues { now - it.lastUsed > IDLE_UNLOAD_MS }.keys.toList() }
        idle.forEach { unload(it) }
    }

    private fun thermalSevere(): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private fun delegateOf(name: String): Delegate? = Delegate.values().firstOrNull { it.name.equals(name, true) }

    private fun readMask(w: Int, h: Int, buf: java.nio.ByteBuffer): SegMask {
        val n = w * h
        val values = FloatArray(n)
        buf.rewind()
        when (buf.remaining()) {
            n * 4 -> {
                val fb = buf.order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until n) values[i] = fb.get(i).coerceIn(0f, 1f)
            }
            n -> {
                var max = 1
                for (i in 0 until n) max = maxOf(max, buf.get(i).toInt() and 0xFF)
                for (i in 0 until n) values[i] = (buf.get(i).toInt() and 0xFF).toFloat() / max
            }
            else -> throw CameraOpException("ML_FAILED", "Unexpected mask format: ${buf.remaining()} bytes for ${w}x$h")
        }
        return SegMask(w, h, values)
    }

    private fun normBox(r: android.graphics.RectF, bmp: Bitmap) = NormRect(
        (r.left / bmp.width).coerceIn(0f, 1f),
        (r.top / bmp.height).coerceIn(0f, 1f),
        (r.width() / bmp.width).coerceIn(0f, 1f),
        (r.height() / bmp.height).coerceIn(0f, 1f),
    )

    private fun boundsOf(pts: List<NormPoint>): NormRect {
        val minX = pts.minOf { it.x }.coerceIn(0f, 1f)
        val minY = pts.minOf { it.y }.coerceIn(0f, 1f)
        val maxX = pts.maxOf { it.x }.coerceIn(0f, 1f)
        val maxY = pts.maxOf { it.y }.coerceIn(0f, 1f)
        return NormRect(minX, minY, maxX - minX, maxY - minY)
    }

    /** Index finger extended, middle/ring/pinky curled (MediaPipe hand landmark indices). */
    private fun isPointing(p: List<NormPoint>): Boolean {
        if (p.size < 21) return false
        fun d(a: Int, b: Int) = hypot((p[a].x - p[b].x).toDouble(), (p[a].y - p[b].y).toDouble())
        fun extended(tip: Int, pip: Int) = d(tip, 0) > d(pip, 0) * 1.15
        return extended(8, 6) && !extended(12, 10) && !extended(16, 14) && !extended(20, 18)
    }

    private fun syntheticImage(): Bitmap {
        val bmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawPaint(Paint().apply {
            shader = LinearGradient(0f, 0f, 640f, 480f, Color.DKGRAY, Color.LTGRAY, Shader.TileMode.CLAMP)
        })
        c.drawCircle(320f, 240f, 90f, Paint().apply { color = Color.rgb(200, 60, 40) })
        return bmp
    }

    private fun round1(v: Double) = Math.round(v * 10) / 10.0

    companion object {
        const val IDLE_UNLOAD_MS = 120_000L
    }
}
