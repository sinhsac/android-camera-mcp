package com.androidcameramcp.agent.vision

import java.nio.ByteBuffer

/** A rectangle in normalized upright image coordinates (0..1, origin top-left). */
data class NormRect(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun clamped(): NormRect {
        val cx = x.coerceIn(0f, 0.999f)
        val cy = y.coerceIn(0f, 0.999f)
        return NormRect(cx, cy, w.coerceIn(0.001f, 1f - cx), h.coerceIn(0.001f, 1f - cy))
    }

    companion object {
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

/**
 * The three planes of a YUV_420_888 frame, in sensor orientation. Plain
 * ByteBuffers so the sampling code can be unit-tested on the JVM.
 */
class YuvPlanes(
    val y: ByteBuffer,
    val yRowStride: Int,
    val u: ByteBuffer,
    val v: ByteBuffer,
    val uvRowStride: Int,
    val uvPixelStride: Int,
    val width: Int,
    val height: Int,
)

/**
 * Reads brightness and colour straight from YUV planes without building a
 * bitmap, so it can keep up with every analysis frame (~30 fps).
 * Regions are given in upright coordinates (what the AI sees) and each sample
 * point is mapped into the sensor-oriented buffer with [rotationDegrees].
 */
object LumaSampler {

    /**
     * Mean Y, Cb and Cr (0..255) over [roi], sampled on an evenly spaced grid
     * of at most [samplesPerAxis]² points. Returns [y, cb, cr].
     */
    fun regionMeans(planes: YuvPlanes, rotationDegrees: Int, roi: NormRect, samplesPerAxis: Int = 16): FloatArray {
        val r = roi.clamped()
        val n = samplesPerAxis.coerceAtLeast(1)
        var sy = 0.0
        var su = 0.0
        var sv = 0.0
        var count = 0
        val px = IntArray(2)
        for (j in 0 until n) {
            val uy = r.y + r.h * (j + 0.5f) / n
            for (i in 0 until n) {
                val ux = r.x + r.w * (i + 0.5f) / n
                toBufferPixel(ux, uy, rotationDegrees, planes.width, planes.height, px)
                sy += lumaAt(planes, px[0], px[1])
                val ci = chromaIndex(planes, px[0], px[1])
                su += planes.u.get(ci).toInt() and 0xFF
                sv += planes.v.get(ci).toInt() and 0xFF
                count++
            }
        }
        return floatArrayOf((sy / count).toFloat(), (su / count).toFloat(), (sv / count).toFloat())
    }

    /**
     * Mean luma per cell of a [cols] x [rows] grid laid over [roi] in upright
     * coordinates (row-major, top-left first). Each cell averages
     * [samplesPerCell]² points.
     */
    fun uprightGrid(
        planes: YuvPlanes,
        rotationDegrees: Int,
        roi: NormRect,
        cols: Int,
        rows: Int,
        samplesPerCell: Int = 3,
    ): FloatArray {
        val r = roi.clamped()
        val out = FloatArray(cols * rows)
        val s = samplesPerCell.coerceAtLeast(1)
        val px = IntArray(2)
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                var sum = 0
                for (j in 0 until s) {
                    val uy = r.y + r.h * (row + (j + 0.5f) / s) / rows
                    for (i in 0 until s) {
                        val ux = r.x + r.w * (col + (i + 0.5f) / s) / cols
                        toBufferPixel(ux, uy, rotationDegrees, planes.width, planes.height, px)
                        sum += lumaAt(planes, px[0], px[1])
                    }
                }
                out[row * cols + col] = sum.toFloat() / (s * s)
            }
        }
        return out
    }

    private fun lumaAt(p: YuvPlanes, x: Int, y: Int): Int = p.y.get(y * p.yRowStride + x).toInt() and 0xFF

    private fun chromaIndex(p: YuvPlanes, x: Int, y: Int): Int = (y / 2) * p.uvRowStride + (x / 2) * p.uvPixelStride

    /** Upright normalized point -> integer pixel in the sensor-oriented buffer. */
    private fun toBufferPixel(ux: Float, uy: Float, rotationDegrees: Int, w: Int, h: Int, out: IntArray) {
        val bx: Float
        val by: Float
        when (((rotationDegrees % 360) + 360) % 360) {
            90 -> { bx = uy; by = 1f - ux }
            180 -> { bx = 1f - ux; by = 1f - uy }
            270 -> { bx = 1f - uy; by = ux }
            else -> { bx = ux; by = uy }
        }
        out[0] = (bx * w).toInt().coerceIn(0, w - 1)
        out[1] = (by * h).toInt().coerceIn(0, h - 1)
    }
}
