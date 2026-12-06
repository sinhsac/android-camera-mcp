package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidedFilterTest {

    @Test
    fun boxFilterAveragesWithClampedBorders() {
        val w = 5
        val h = 1
        val src = floatArrayOf(0f, 0f, 3f, 0f, 0f)
        val out = GuidedFilter.boxFilter(src, w, h, 1, FloatArray(w * h))
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(1f, out[1], 1e-6f)
        assertEquals(1f, out[2], 1e-6f)
        assertEquals(1f, out[3], 1e-6f)
    }

    @Test
    fun sharpensABlurryMaskAlongTheImageEdge() {
        val w = 120
        val h = 20
        val edge = 60
        // Guide: a crisp step (dark object on the left, bright background on the right).
        val guide = FloatArray(w * h) { i -> if (i % w < edge) 0.2f else 0.8f }
        // Mask from a low-res model, upscaled: correct side but a ~12 px soft ramp.
        val mask = FloatArray(w * h) { i ->
            val x = i % w
            ((edge + 6 - x) / 12f).coerceIn(0f, 1f)
        }
        val out = GuidedFilter.filter(guide, mask, w, h, radius = 8, eps = 1e-4f)
        val row = out.copyOfRange(10 * w, 11 * w)
        val inRow = mask.copyOfRange(10 * w, 11 * w)
        fun maxStep(r: FloatArray) = (1 until r.size).maxOf { kotlin.math.abs(r[it] - r[it - 1]) }
        fun stepAt(r: FloatArray) = (1 until r.size).maxByOrNull { kotlin.math.abs(r[it] - r[it - 1]) }!!
        assertTrue("input max step ${maxStep(inRow)}", maxStep(inRow) < 0.1f)
        // The refined mask jumps hard exactly where the image edge is.
        assertTrue("refined max step ${maxStep(row)}", maxStep(row) > 0.4f)
        assertEquals(edge, stepAt(row))
    }

    @Test
    fun resizeKeepsValuesAndShape() {
        val small = floatArrayOf(0f, 1f, 0f, 1f) // 2x2, right column on
        val big = MaskOps.resize(small, 2, 2, 8, 8)
        assertEquals(64, big.size)
        assertEquals(0f, big[0], 1e-6f)
        assertEquals(1f, big[7], 1e-6f)
    }

    @Test
    fun boundsAndArea() {
        val w = 10
        val h = 10
        val m = FloatArray(w * h)
        for (y in 2..4) for (x in 6..8) m[y * w + x] = 1f
        val b = MaskOps.bounds(m, w, h)
        assertNotNull(b)
        assertEquals(0.6f, b!!.x, 1e-6f)
        assertEquals(0.2f, b.y, 1e-6f)
        assertEquals(0.3f, b.w, 1e-6f)
        assertEquals(0.3f, b.h, 1e-6f)
        assertEquals(0.09, MaskOps.area(m), 1e-9)
        assertNull(MaskOps.bounds(FloatArray(4), 2, 2))
    }

    @Test
    fun clipToKeepsOnlyTheBox() {
        val w = 10
        val h = 10
        val m = FloatArray(w * h) { 1f }
        MaskOps.clipTo(m, w, h, NormRect(0.2f, 0.2f, 0.5f, 0.5f))
        assertEquals(25, m.count { it > 0f })
    }
}
