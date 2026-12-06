package com.androidcameramcp.agent.vision

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Edge-aware refinement of a soft mask (He et al., "Guided Image Filtering").
 * A segmentation mask computed at low resolution and upscaled is blurry at
 * the object's border; filtering it with the full-resolution luma as guide
 * snaps the border to the real image edges. O(n) with box filters.
 * Pure Kotlin (FloatArrays) so it can be unit-tested on the JVM.
 */
object GuidedFilter {

    /**
     * @param guide luma 0..1, row-major w*h
     * @param input mask 0..1, row-major w*h
     * @param radius box radius in pixels
     * @param eps regularization; smaller keeps more edges (1e-4 .. 1e-2)
     */
    fun filter(guide: FloatArray, input: FloatArray, w: Int, h: Int, radius: Int, eps: Float): FloatArray {
        require(guide.size == w * h && input.size == w * h) { "size mismatch" }
        val n = w * h
        val tmp = FloatArray(n)
        val meanI = boxFilter(guide, w, h, radius, tmp)
        val meanP = boxFilter(input, w, h, radius, tmp)
        val prod = FloatArray(n)
        for (i in 0 until n) prod[i] = guide[i] * guide[i]
        val corrI = boxFilter(prod, w, h, radius, tmp)
        for (i in 0 until n) prod[i] = guide[i] * input[i]
        val corrIp = boxFilter(prod, w, h, radius, tmp)
        // Reuse arrays: a -> corrI, b -> corrIp.
        for (i in 0 until n) {
            val varI = corrI[i] - meanI[i] * meanI[i]
            val covIp = corrIp[i] - meanI[i] * meanP[i]
            val a = covIp / (varI + eps)
            corrI[i] = a
            corrIp[i] = meanP[i] - a * meanI[i]
        }
        val meanA = boxFilter(corrI, w, h, radius, tmp)
        val meanB = boxFilter(corrIp, w, h, radius, tmp)
        val out = FloatArray(n)
        for (i in 0 until n) out[i] = (meanA[i] * guide[i] + meanB[i]).coerceIn(0f, 1f)
        return out
    }

    /** Mean over a (2r+1)² window, clamped at the borders. Returns a new array; [tmp] is scratch (size w*h). */
    fun boxFilter(src: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray): FloatArray {
        // Horizontal pass into tmp.
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            var count = 0
            for (x in 0..min(r, w - 1)) {
                sum += src[row + x]
                count++
            }
            for (x in 0 until w) {
                tmp[row + x] = sum / count
                val add = x + r + 1
                val drop = x - r
                if (add < w) {
                    sum += src[row + add]
                    count++
                }
                if (drop >= 0) {
                    sum -= src[row + drop]
                    count--
                }
            }
        }
        // Vertical pass into out.
        val out = FloatArray(w * h)
        for (x in 0 until w) {
            var sum = 0f
            var count = 0
            for (y in 0..min(r, h - 1)) {
                sum += tmp[y * w + x]
                count++
            }
            for (y in 0 until h) {
                out[y * w + x] = sum / count
                val add = y + r + 1
                val drop = y - r
                if (add < h) {
                    sum += tmp[add * w + x]
                    count++
                }
                if (drop >= 0) {
                    sum -= tmp[drop * w + x]
                    count--
                }
            }
        }
        return out
    }
}

/** Small helpers for soft masks (0..1 FloatArrays). */
object MaskOps {

    /** Bilinear resize of a w*h mask to outW*outH. */
    fun resize(src: FloatArray, w: Int, h: Int, outW: Int, outH: Int): FloatArray {
        val out = FloatArray(outW * outH)
        val sx = w.toFloat() / outW
        val sy = h.toFloat() / outH
        for (y in 0 until outH) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (h - 1).toFloat())
            val y0 = floor(fy).toInt()
            val y1 = min(y0 + 1, h - 1)
            val ty = fy - y0
            for (x in 0 until outW) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (w - 1).toFloat())
                val x0 = floor(fx).toInt()
                val x1 = min(x0 + 1, w - 1)
                val tx = fx - x0
                val top = src[y0 * w + x0] * (1 - tx) + src[y0 * w + x1] * tx
                val bottom = src[y1 * w + x0] * (1 - tx) + src[y1 * w + x1] * tx
                out[y * outW + x] = top * (1 - ty) + bottom * ty
            }
        }
        return out
    }

    /** Bounding box (normalized) of values >= [threshold], or null when empty. */
    fun bounds(mask: FloatArray, w: Int, h: Int, threshold: Float = 0.5f): NormRect? {
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (mask[row + x] >= threshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return null
        return NormRect(
            minX.toFloat() / w, minY.toFloat() / h,
            (maxX - minX + 1).toFloat() / w, (maxY - minY + 1).toFloat() / h,
        )
    }

    /** Fraction of pixels >= threshold. */
    fun area(mask: FloatArray, threshold: Float = 0.5f): Double = mask.count { it >= threshold }.toDouble() / max(1, mask.size)

    /** Zero the mask outside [keep] (normalized), e.g. to stop a box selection from leaking. */
    fun clipTo(mask: FloatArray, w: Int, h: Int, keep: NormRect) {
        val x0 = (keep.x * w).toInt().coerceIn(0, w)
        val y0 = (keep.y * h).toInt().coerceIn(0, h)
        val x1 = ((keep.x + keep.w) * w).toInt().coerceIn(0, w)
        val y1 = ((keep.y + keep.h) * h).toInt().coerceIn(0, h)
        for (y in 0 until h) for (x in 0 until w) {
            if (x < x0 || x >= x1 || y < y0 || y >= y1) mask[y * w + x] = 0f
        }
    }
}
