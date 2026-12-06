package com.androidcameramcp.agent.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Still-image clarity on plain arrays, so it can be unit-tested on the JVM:
 * a focus measure, area-average resizing, translation alignment and
 * multi-frame averaging (noise falls by about sqrt(frames) on a static scene).
 */
object Clarity {

    /** Luma below this standard deviation counts as a flat region (focus cannot be judged). */
    const val FLAT_STD = 4.0

    /** A focus measure: higher is sharper. Only compare scores of the same scene at the same size. */
    data class Score(val value: Double, val contrast: Double) {
        val flat: Boolean get() = contrast < FLAT_STD
    }

    /** Integer translation: frame(x + dx, y + dy) matches ref(x, y). residual = mean abs difference there. */
    data class Shift(val dx: Int, val dy: Int, val residual: Double = 0.0)

    /** Rec. 601 luma (0..255) of ARGB pixels. */
    fun luma(argb: IntArray): FloatArray = FloatArray(argb.size) { i ->
        val p = argb[i]
        0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
    }

    /**
     * Area-average resize of a [w] x [h] plane to [outW] x [outH]. Averaging
     * (not point sampling) matters: a sampled downscale aliases noise into
     * fake detail and would inflate [sharpness].
     */
    fun resize(src: FloatArray, w: Int, h: Int, outW: Int, outH: Int): FloatArray {
        require(src.size >= w * h && outW > 0 && outH > 0)
        if (outW == w && outH == h) return src.copyOf(w * h)
        val tmp = FloatArray(outW * h)
        for (y in 0 until h) {
            val row = y * w
            for (ox in 0 until outW) {
                val x0 = (ox.toLong() * w / outW).toInt()
                val x1 = max(x0 + 1, ((ox + 1).toLong() * w / outW).toInt())
                var s = 0f
                for (x in x0 until x1) s += src[row + x]
                tmp[y * outW + ox] = s / (x1 - x0)
            }
        }
        val out = FloatArray(outW * outH)
        for (oy in 0 until outH) {
            val y0 = (oy.toLong() * h / outH).toInt()
            val y1 = max(y0 + 1, ((oy + 1).toLong() * h / outH).toInt())
            for (ox in 0 until outW) {
                var s = 0f
                for (y in y0 until y1) s += tmp[y * outW + ox]
                out[oy * outW + ox] = s / (y1 - y0)
            }
        }
        return out
    }

    /** Size that fits within [maxSide] keeping the aspect ratio (never larger than w x h). */
    fun fit(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        val s = min(1.0, maxSide.toDouble() / max(w, h))
        return max(1, (w * s).toInt()) to max(1, (h * s).toInt())
    }

    /**
     * Variance of the 4-neighbour Laplacian over the luma variance (plus a
     * floor so flat, noisy patches do not look sharp). Blur removes fine
     * detail faster than coarse contrast, so the ratio drops; dividing by the
     * luma variance makes it mostly independent of exposure and tone curve,
     * which differ between the video stream and stills.
     */
    fun sharpness(l: FloatArray, w: Int, h: Int): Score {
        if (w < 3 || h < 3) return Score(0.0, 0.0)
        var s = 0.0
        var s2 = 0.0
        var ls = 0.0
        var ls2 = 0.0
        var n = 0
        for (y in 1 until h - 1) {
            var i = y * w + 1
            for (x in 1 until w - 1) {
                val v = l[i]
                val lap = (4f * v - l[i - 1] - l[i + 1] - l[i - w] - l[i + w]).toDouble()
                s += v
                s2 += v.toDouble() * v
                ls += lap
                ls2 += lap * lap
                n++
                i++
            }
        }
        val varI = max(0.0, s2 / n - (s / n) * (s / n))
        val varL = max(0.0, ls2 / n - (ls / n) * (ls / n))
        return Score(varL / (varI + FLAT_STD * FLAT_STD), sqrt(varI))
    }

    /**
     * Integer translation that best maps [frame] onto [ref] (both [w] x [h]
     * luma), searched within +-[radius] pixels coarse to fine on a 2x pyramid.
     * Global means are removed first, so a small exposure change between
     * frames does not pull the match.
     */
    fun align(ref: FloatArray, frame: FloatArray, w: Int, h: Int, radius: Int): Shift {
        val refs = mutableListOf(Plane(ref, w, h))
        val frames = mutableListOf(Plane(frame, w, h))
        var r = max(1, radius)
        while (r > 3 && refs.last().w >= 96 && refs.last().h >= 96) {
            val pr = refs.last()
            val pf = frames.last()
            val nw = pr.w / 2
            val nh = pr.h / 2
            refs += Plane(resize(pr.p, pr.w, pr.h, nw, nh), nw, nh)
            frames += Plane(resize(pf.p, pf.w, pf.h, nw, nh), nw, nh)
            r = (r + 1) / 2
        }
        var best = search(refs.last(), frames.last(), 0, 0, r)
        for (level in refs.size - 2 downTo 0) {
            best = search(refs[level], frames[level], best.dx * 2, best.dy * 2, 2)
        }
        return best
    }

    /**
     * Which aligned frames show a moved scene (a hand, a moving part), from
     * their residual (mean abs difference to the reference after alignment)
     * and the reference [contrast] (mean abs deviation). A static frame's
     * residual is just noise and about equal across frames; a frame is
     * "moved" when its residual is well above the quietest frame's, or a
     * large share of the contrast. Flat scenes never count as moved.
     */
    fun movedFrames(residuals: List<Double>, contrast: Double): List<Boolean> {
        if (residuals.isEmpty() || contrast < FLAT_STD) return residuals.map { false }
        val base = residuals.minOrNull()!!
        return residuals.map { r ->
            r > MOVED_SHARE * contrast || (residuals.size >= 2 && r > MOVED_FACTOR * base + MOVED_SLACK)
        }
    }

    /** See [movedFrames]. */
    const val MOVED_SHARE = 0.25
    const val MOVED_FACTOR = 2.0
    const val MOVED_SLACK = 2.0

    /** Mean absolute deviation of a plane from its mean (a contrast measure in luma levels). */
    fun meanAbsDeviation(l: FloatArray, w: Int, h: Int): Double {
        val n = w * h
        if (n == 0) return 0.0
        var s = 0.0
        for (i in 0 until n) s += l[i]
        val m = s / n
        var d = 0.0
        val step = max(1, n / 65_536)
        var k = 0
        var i = 0
        while (i < n) {
            d += abs(l[i] - m)
            k++
            i += step
        }
        return d / k
    }

    private class Plane(val p: FloatArray, val w: Int, val h: Int)

    private fun search(ref: Plane, frame: Plane, cx: Int, cy: Int, r: Int): Shift {
        val w = ref.w
        val h = ref.h
        val margin = max(abs(cx), abs(cy)) + r
        val x0 = margin
        val x1 = w - margin
        val y0 = margin
        val y1 = h - margin
        if (x1 - x0 < 8 || y1 - y0 < 8) return Shift(cx, cy, Double.MAX_VALUE)
        // Sample at most ~40k pixels per candidate.
        val step = max(1, sqrt((x1 - x0).toDouble() * (y1 - y0) / 40_000.0).toInt())
        val mr = mean(ref.p, w, x0, x1, y0, y1, step, 0, 0)
        val mf = mean(frame.p, w, x0, x1, y0, y1, step, cx, cy).toFloat()
        val mrf = mr.toFloat()
        var best = Shift(cx, cy, Double.MAX_VALUE)
        // Centre first so ties keep the smaller shift.
        val order = buildList {
            add(0 to 0)
            for (dy in -r..r) for (dx in -r..r) if (dx != 0 || dy != 0) add(dx to dy)
        }
        for ((ox, oy) in order) {
            val dx = cx + ox
            val dy = cy + oy
            var cost = 0.0
            var n = 0
            var y = y0
            while (y < y1) {
                val rRow = y * w
                val fRow = (y + dy) * w + dx
                var x = x0
                while (x < x1) {
                    cost += abs((frame.p[fRow + x] - mf) - (ref.p[rRow + x] - mrf))
                    n++
                    x += step
                }
                y += step
            }
            val c = cost / n
            if (c < best.residual) best = Shift(dx, dy, c)
        }
        return best
    }

    private fun mean(p: FloatArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int, step: Int, dx: Int, dy: Int): Double {
        var s = 0.0
        var n = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                s += p[(y + dy) * w + x + dx]
                n++
                x += step
            }
            y += step
        }
        return if (n == 0) 0.0 else s / n
    }

    /**
     * Per-pixel RGB sums of shifted frames; [result] is their average.
     * Shorts keep it at 7 bytes a pixel (up to [MAX_FRAMES] frames).
     */
    class Accumulator(val w: Int, val h: Int) {
        private val r = ShortArray(w * h)
        private val g = ShortArray(w * h)
        private val b = ShortArray(w * h)
        private val n = ByteArray(w * h)
        var frames = 0
            private set

        /** Add [argb] (w x h) so that its pixel (x + dx, y + dy) lands on (x, y). */
        fun add(argb: IntArray, shift: Shift) {
            require(argb.size >= w * h)
            require(frames < MAX_FRAMES) { "at most $MAX_FRAMES frames" }
            for (y in 0 until h) {
                val sy = y + shift.dy
                if (sy < 0 || sy >= h) continue
                val srcRow = sy * w
                val dstRow = y * w
                for (x in 0 until w) {
                    val sx = x + shift.dx
                    if (sx < 0 || sx >= w) continue
                    val p = argb[srcRow + sx]
                    val i = dstRow + x
                    r[i] = (r[i] + ((p shr 16) and 0xFF)).toShort()
                    g[i] = (g[i] + ((p shr 8) and 0xFF)).toShort()
                    b[i] = (b[i] + (p and 0xFF)).toShort()
                    n[i]++
                }
            }
            frames++
        }

        companion object {
            /** 127 * 255 still fits in a Short. */
            const val MAX_FRAMES = 127
        }

        /** Take back a frame added with [add] (same pixels, same shift). */
        fun remove(argb: IntArray, shift: Shift) {
            require(argb.size >= w * h && frames > 0)
            for (y in 0 until h) {
                val sy = y + shift.dy
                if (sy < 0 || sy >= h) continue
                val srcRow = sy * w
                val dstRow = y * w
                for (x in 0 until w) {
                    val sx = x + shift.dx
                    if (sx < 0 || sx >= w) continue
                    val p = argb[srcRow + sx]
                    val i = dstRow + x
                    r[i] = (r[i] - ((p shr 16) and 0xFF)).toShort()
                    g[i] = (g[i] - ((p shr 8) and 0xFF)).toShort()
                    b[i] = (b[i] - (p and 0xFF)).toShort()
                    n[i]--
                }
            }
            frames--
        }

        /** Rounded average; a pixel no frame covered is black. */
        fun result(): IntArray = IntArray(w * h) { i ->
            val c = n[i].toInt()
            if (c == 0) {
                0xFF000000.toInt()
            } else {
                val half = c / 2
                (0xFF shl 24) or (((r[i] + half) / c) shl 16) or (((g[i] + half) / c) shl 8) or ((b[i] + half) / c)
            }
        }
    }
}
