package com.androidcameramcp.agent.agent

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.SystemClock
import android.view.Surface
import com.androidcameramcp.agent.camera.CameraController
import com.androidcameramcp.agent.camera.CameraOpException
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Records short MP4 clips (H.264) from the live analysis stream.
 *
 * Each frame is drawn upright (and cropped) onto the encoder's input surface
 * with a hardware canvas, so no YUV colour-format handling is needed. While
 * recording, evenly spaced keyframes are kept as small bitmaps for the
 * contact sheet the agent sees. The last few clips stay on the phone so exact
 * frames can be pulled later ([frames]) and the MP4 fetched ([file]).
 */
class ClipRecorder(private val camera: CameraController, cacheRoot: File) {
    private val tag = "Clip"
    private val dir = File(cacheRoot, "clips").apply { mkdirs() }

    data class Clip(
        val id: String,
        val file: File,
        val width: Int,
        val height: Int,
        val frames: Int,
        val durationMs: Long,
        val startedAtMs: Long,
        /** (ms from start, small upright bitmap) */
        val keyframes: List<Pair<Long, Bitmap>>,
    )

    private val recent = ArrayDeque<Clip>()

    fun file(id: String): File? = synchronized(recent) { recent.firstOrNull { it.id == id }?.file?.takeIf { it.isFile } }

    /**
     * Record [seconds] of video at up to [fps]. [cropProvider] gives the crop
     * per frame (fixed crop, or a moving one following a target); its first
     * value fixes the output size.
     */
    suspend fun record(
        seconds: Double,
        fps: Int,
        maxDimension: Int,
        keyframeCount: Int,
        keyframeSide: Int,
        cropProvider: () -> CameraController.CropRect?,
    ): Clip {
        if (!camera.previewFramesAvailable) {
            throw CameraOpException(CameraController.UNSUPPORTED_CONTROL, "Live frames are not available on this camera")
        }
        val durationNs = (seconds * 1e9).toLong()
        val minIntervalNs = (1e9 / fps).toLong() * 9 / 10
        val keyEveryNs = max(1L, durationNs / keyframeCount)
        val id = "clip-" + UUID.randomUUID().toString().take(8)
        val out = File(dir, "$id.mp4")

        var codec: MediaCodec? = null
        var surface: Surface? = null
        var muxer: MediaMuxer? = null
        var track = -1
        var muxerStarted = false
        var outW = 0
        var outH = 0
        var startNs = -1L
        var lastNs = Long.MIN_VALUE
        var frames = 0
        var wall0 = 0L
        val keyframes = ArrayList<Pair<Long, Bitmap>>()
        var nextKeyNs = 0L
        val lock = Any()
        var finished = false
        var failure: Throwable? = null
        val done = CompletableDeferred<Unit>()
        val info = MediaCodec.BufferInfo()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        fun drain(endOfStream: Boolean) {
            val c = codec ?: return
            if (endOfStream) c.signalEndOfInputStream()
            var waits = 0
            while (true) {
                val idx = c.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream || ++waits > 300) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer!!.addTrack(c.outputFormat)
                        muxer!!.start()
                        muxerStarted = true
                    }
                    idx >= 0 -> {
                        val buf = c.getOutputBuffer(idx)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxerStarted) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer!!.writeSampleData(track, buf, info)
                        }
                        c.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        val handle = camera.addFrameListener { img ->
            synchronized(lock) {
                if (finished) return@addFrameListener
                try {
                    val ts = img.imageInfo.timestamp
                    if (lastNs != Long.MIN_VALUE && ts - lastNs < minIntervalNs) return@addFrameListener
                    val crop = cropProvider()?.clamped()
                    val rot = img.imageInfo.rotationDegrees
                    val uprightW = if (rot % 180 == 0) img.width else img.height
                    val uprightH = if (rot % 180 == 0) img.height else img.width
                    if (codec == null) {
                        // Output size from the first frame: crop region, long edge <= maxDimension, multiples of 16.
                        val cw = uprightW * (crop?.w ?: 1f)
                        val ch = uprightH * (crop?.h ?: 1f)
                        val s = min(1f, maxDimension / max(cw, ch))
                        outW = max(64, ((cw * s).toInt() / 16) * 16)
                        outH = max(64, ((ch * s).toInt() / 16) * 16)
                        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, (outW * outH * fps * 0.2).toInt().coerceIn(1_000_000, 16_000_000))
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        }
                        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                            it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            surface = it.createInputSurface()
                            it.start()
                        }
                        muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        startNs = ts
                        wall0 = System.currentTimeMillis()
                    }
                    // Draw the frame upright and cropped onto the encoder surface.
                    val src = img.toBitmap()
                    val m = Matrix()
                    m.postRotate(rot.toFloat())
                    val rotated = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()).also { m.mapRect(it) }
                    m.postTranslate(-rotated.left, -rotated.top)
                    val c = crop ?: CameraController.CropRect(0f, 0f, 1f, 1f)
                    m.postTranslate(-c.x * uprightW, -c.y * uprightH)
                    m.postScale(outW / (c.w * uprightW), outH / (c.h * uprightH))
                    val canvas = surface!!.lockHardwareCanvas()
                    try {
                        canvas.drawBitmap(src, m, paint)
                    } finally {
                        surface!!.unlockCanvasAndPost(canvas)
                    }
                    val rel = ts - startNs
                    if (rel >= nextKeyNs && keyframes.size < keyframeCount) {
                        keyframes += rel / 1_000_000 to camera.frameToBitmap(img, keyframeSide, crop)
                        nextKeyNs += keyEveryNs
                    }
                    src.recycle()
                    lastNs = ts
                    frames++
                    drain(false)
                    if (rel >= durationNs) {
                        finished = true
                        done.complete(Unit)
                    }
                } catch (t: Throwable) {
                    failure = t
                    finished = true
                    done.complete(Unit)
                }
            }
        }
        try {
            withTimeoutOrNull((seconds * 1000).toLong() + 6_000) { done.await() }
        } finally {
            handle.close()
        }
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                finished = true
                try {
                    if (codec != null) drain(true)
                } catch (t: Throwable) {
                    if (failure == null) failure = t
                } finally {
                    try { codec?.stop() } catch (_: Throwable) {}
                    codec?.release()
                    surface?.release()
                    try { if (muxerStarted) muxer?.stop() } catch (t: Throwable) { if (failure == null) failure = t }
                    muxer?.release()
                }
            }
            failure?.let {
                keyframes.forEach { k -> k.second.recycle() }
                out.delete()
                throw CameraOpException("CAPTURE_FAILED", "Clip recording failed: ${it.javaClass.simpleName} ${it.message}")
            }
            if (frames == 0 || !out.isFile) {
                throw CameraOpException(CameraController.CAPTURE_FAILED, "No frames recorded (camera closed or busy?)")
            }
            val durationMs = ((lastNs - startNs) / 1_000_000)
            val clip = Clip(id, out, outW, outH, frames, durationMs, wall0, keyframes)
            synchronized(recent) {
                recent.addFirst(clip)
                while (recent.size > KEEP) recent.removeLast().file.delete()
            }
            TraceLog.i(tag, "Clip $id: $frames frames, ${outW}x$outH, $durationMs ms, ${out.length()} bytes")
            clip
        }
    }

    /** Frames of a kept clip at [atMs] (ms from start), upright, long edge <= maxDimension. */
    suspend fun frames(id: String, atMs: List<Long>, maxDimension: Int): List<Pair<Long, Bitmap>> = withContext(Dispatchers.IO) {
        val f = file(id) ?: throw CameraOpException("INVALID_ARGUMENT", "Unknown or expired clip_id '$id' (the last $KEEP clips are kept)")
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(f.absolutePath)
            atMs.map { ms ->
                val bmp = mmr.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: throw CameraOpException("INVALID_ARGUMENT", "No frame at $ms ms")
                val s = min(1f, maxDimension.toFloat() / max(bmp.width, bmp.height))
                val out = if (s >= 1f) bmp else Bitmap.createScaledBitmap(bmp, (bmp.width * s).roundToInt(), (bmp.height * s).roundToInt(), true).also { bmp.recycle() }
                ms to out
            }
        } finally {
            mmr.release()
        }
    }

    companion object {
        const val KEEP = 3

        @Suppress("unused")
        private fun now() = SystemClock.elapsedRealtime()
    }
}
