package com.androidcameramcp.agent.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Tracker output for one frame. Box is normalized (0..1) in the frame. */
data class TrackState(
    val box: NormRect,
    val score: Float,
    /** ok | weak (low match, box kept) | lost */
    val state: String,
)

/**
 * Follows one object across frames by normalized cross-correlation (NCC) of a
 * small luma template, searched around the last position at a few scales.
 * Works on a downsampled luma image (e.g. 160x120 from [LumaSampler]), so a
 * search costs a few milliseconds. NCC ignores brightness/contrast changes;
 * the template adapts slowly so gradual appearance changes are followed.
 * When the match stays poor the target is reported lost; [reacquire] then
 * searches the whole frame. Pure Kotlin for JVM unit tests.
 */
class TemplateTracker(
    private val frameW: Int,
    private val frameH: Int,
    /** Max template cells along the longer side. */
    private val templateSide: Int = 24,
    private val okScore: Float = 0.6f,
    private val lostScore: Float = 0.35f,
    private val lostAfter: Int = 6,
    private val adaptRate: Float = 0.08f,
) {
    private var tw = 0
    private var th = 0
    private var template = FloatArray(0)
    // Box in frame pixels (float).
    private var bx = 0f
    private var by = 0f
    private var bw = 0f
    private var bh = 0f
    private var misses = 0
    var lost = false
        private set
    var lastScore = 0f
        private set

    val box: NormRect get() = NormRect(bx / frameW, by / frameH, bw / frameW, bh / frameH)

    /** Start (or restart) on [box] in [frame] (row-major frameW*frameH luma). */
    fun init(frame: FloatArray, box: NormRect) {
        require(frame.size == frameW * frameH)
        bx = box.x * frameW
        by = box.y * frameH
        bw = max(4f, box.w * frameW)
        bh = max(4f, box.h * frameH)
        val aspect = bw / bh
        if (aspect >= 1f) {
            tw = templateSide
            th = max(4, (templateSide / aspect).roundToInt())
        } else {
            th = templateSide
            tw = max(4, (templateSide * aspect).roundToInt())
        }
        template = normalized(sample(frame, bx, by, bw, bh))
        misses = 0
        lost = false
        lastScore = 1f
    }

    /** Track into the next frame. */
    fun update(frame: FloatArray): TrackState {
        require(frame.size == frameW * frameH)
        if (lost) return TrackState(box, lastScore, "lost")
        val radiusX = max(3f, bw * 0.5f)
        val radiusY = max(3f, bh * 0.5f)
        val fine = max(1f, min(bw, bh) / tw / 2f)
        val coarse = fine * 2f
        var best = -2f
        var bestX = bx
        var bestY = by
        var bestS = 1f
        // Coarse pass over all scales, then a 1-step refinement around the winner.
        for (s in SCALES) {
            val w = bw * s
            val h = bh * s
            val cx0 = bx + bw / 2
            val cy0 = by + bh / 2
            var dy = -radiusY
            while (dy <= radiusY) {
                var dx = -radiusX
                while (dx <= radiusX) {
                    val x = cx0 + dx - w / 2
                    val y = cy0 + dy - h / 2
                    if (x >= 0 && y >= 0 && x + w <= frameW && y + h <= frameH) {
                        val score = ncc(frame, x, y, w, h)
                        if (score > best) {
                            best = score
                            bestX = x
                            bestY = y
                            bestS = s
                        }
                    }
                    dx += coarse
                }
                dy += coarse
            }
        }
        run {
            val w = bw * bestS
            val h = bh * bestS
            val x0 = bestX
            val y0 = bestY
            var y = y0 - coarse
            while (y <= y0 + coarse) {
                var x = x0 - coarse
                while (x <= x0 + coarse) {
                    if (x >= 0 && y >= 0 && x + w <= frameW && y + h <= frameH) {
                        val score = ncc(frame, x, y, w, h)
                        if (score > best) {
                            best = score
                            bestX = x
                            bestY = y
                        }
                    }
                    x += fine
                }
                y += fine
            }
        }
        lastScore = best
        if (best >= okScore) {
            // Only a confident match moves/rescales the box; while the match is
            // weak (occlusion, blur) the last good box is held, so it does not
            // drift onto background that happens to correlate.
            bx = bestX
            by = bestY
            bw *= bestS
            bh *= bestS
            misses = 0
            adapt(frame)
            return TrackState(box, best, "ok")
        }
        misses++
        if (misses >= lostAfter) {
            lost = true
            return TrackState(box, best, "lost")
        }
        return TrackState(box, best, "weak")
    }

    /**
     * Search the whole frame (coarse grid, current size) for the template.
     * Resumes tracking and returns true when the best match is good enough.
     */
    fun reacquire(frame: FloatArray): Boolean {
        val step = max(2f, min(bw, bh) / 4f)
        // Coarse grid over the whole frame; keep the best few candidates,
        // because the true position can fall between grid points and score
        // lower there than some background patch.
        val candidates = ArrayList<Triple<Float, Float, Float>>()
        var y = 0f
        while (y + bh <= frameH) {
            var x = 0f
            while (x + bw <= frameW) {
                candidates += Triple(ncc(frame, x, y, bw, bh), x, y)
                x += step
            }
            y += step
        }
        var best = -2f
        var bestX = bx
        var bestY = by
        for ((_, cx, cy) in candidates.sortedByDescending { it.first }.take(REACQUIRE_CANDIDATES)) {
            var fy = cy - step
            while (fy <= cy + step) {
                var fx = cx - step
                while (fx <= cx + step) {
                    if (fx >= 0 && fy >= 0 && fx + bw <= frameW && fy + bh <= frameH) {
                        val sc = ncc(frame, fx, fy, bw, bh)
                        if (sc > best) {
                            best = sc
                            bestX = fx
                            bestY = fy
                        }
                    }
                    fx += 1f
                }
                fy += 1f
            }
        }
        lastScore = best
        if (best < okScore) return false
        bx = bestX
        by = bestY
        lost = false
        misses = 0
        update(frame) // refine scale
        return !lost
    }

    /** Replace position and template, e.g. after a fresh segmentation. */
    fun reset(frame: FloatArray, box: NormRect) = init(frame, box)

    private fun adapt(frame: FloatArray) {
        val cur = normalized(sample(frame, bx, by, bw, bh))
        for (i in template.indices) template[i] = template[i] * (1 - adaptRate) + cur[i] * adaptRate
        // Keep it normalized so NCC stays in -1..1.
        val n = normalized(template)
        n.copyInto(template)
    }

    private var scratch = FloatArray(0)

    private fun ncc(frame: FloatArray, x: Float, y: Float, w: Float, h: Float): Float {
        val n = tw * th
        if (scratch.size != n) scratch = FloatArray(n)
        val p = scratch
        sampleInto(frame, x, y, w, h, p)
        var mean = 0f
        for (i in 0 until n) mean += p[i]
        mean /= n
        var dot = 0f
        var norm = 0f
        for (i in 0 until n) {
            val d = p[i] - mean
            dot += d * template[i]
            norm += d * d
        }
        if (norm <= 1e-6f) return 0f
        return dot / sqrt(norm)
    }

    /** Nearest-neighbour sample of a w x h frame region onto the tw x th template grid. */
    private fun sample(frame: FloatArray, x: Float, y: Float, w: Float, h: Float): FloatArray =
        FloatArray(tw * th).also { sampleInto(frame, x, y, w, h, it) }

    private fun sampleInto(frame: FloatArray, x: Float, y: Float, w: Float, h: Float, out: FloatArray) {
        for (j in 0 until th) {
            val fy = (y + (j + 0.5f) * h / th).toInt().coerceIn(0, frameH - 1)
            for (i in 0 until tw) {
                val fx = (x + (i + 0.5f) * w / tw).toInt().coerceIn(0, frameW - 1)
                out[j * tw + i] = frame[fy * frameW + fx]
            }
        }
    }

    /** Zero mean, unit L2 norm. */
    private fun normalized(v: FloatArray): FloatArray {
        var mean = 0f
        for (x in v) mean += x
        mean /= v.size
        var norm = 0f
        val out = FloatArray(v.size) { v[it] - mean }
        for (x in out) norm += x * x
        val n = sqrt(norm)
        if (n > 1e-6f) for (i in out.indices) out[i] /= n
        return out
    }

    companion object {
        private val SCALES = floatArrayOf(0.93f, 1f, 1.07f)
        private const val REACQUIRE_CANDIDATES = 6

        /** Intersection over union of two boxes. */
        fun iou(a: NormRect, b: NormRect): Float {
            val ix = max(0f, min(a.x + a.w, b.x + b.w) - max(a.x, b.x))
            val iy = max(0f, min(a.y + a.h, b.y + b.h) - max(a.y, b.y))
            val inter = ix * iy
            val union = a.w * a.h + b.w * b.h - inter
            return if (union <= 0f) 0f else inter / union
        }

        @Suppress("unused")
        private fun absDiff(a: Float, b: Float) = abs(a - b)
    }
}
