package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangeDetectorTest {
    private val cols = 16
    private val rows = 12

    private fun grid(base: Float = 100f, block: IntArray? = null, delta: Float = 60f): FloatArray {
        val g = FloatArray(cols * rows) { base + (it % 7) } // a little texture
        if (block != null) {
            val (c0, r0, c1, r1) = block.toList()
            for (r in r0..r1) for (c in c0..c1) g[r * cols + c] += delta
        }
        return g
    }

    @Test
    fun localChangeFiresWithBox() {
        val d = ChangeDetector(cols, rows, stableMode = false, threshold = 0.02)
        assertNull(d.offer(grid(), 0))
        assertNull(d.offer(grid(), 33))
        assertNull(d.offer(grid(block = intArrayOf(4, 3, 7, 5)), 66)) // needs 2 frames
        val e = d.offer(grid(block = intArrayOf(4, 3, 7, 5)), 99)
        assertNotNull(e)
        e!!
        assertEquals(ChangeReason.CHANGED, e.reason)
        assertFalse(e.cameraMoving)
        val box = e.box!!
        assertEquals(4f / cols, box.x, 1e-6f)
        assertEquals(3f / rows, box.y, 1e-6f)
        assertEquals(4f / cols, box.w, 1e-6f)
        assertEquals(3f / rows, box.h, 1e-6f)
    }

    @Test
    fun globalExposureShiftIsIgnored() {
        val d = ChangeDetector(cols, rows, stableMode = false, threshold = 0.02)
        d.offer(grid(100f), 0)
        for (i in 1..5) assertNull(d.offer(grid(100f + i * 15), i * 33L))
    }

    @Test
    fun wholeFrameChangeMeansCameraMoved() {
        val d = ChangeDetector(cols, rows, stableMode = false, threshold = 0.02)
        d.offer(grid(), 0)
        val moved = FloatArray(cols * rows) { if ((it / 3) % 2 == 0) 20f else 220f }
        d.offer(moved, 33)
        val e = d.offer(moved, 66)
        assertNotNull(e)
        assertTrue(e!!.cameraMoving)
    }

    @Test
    fun stableAfterMotionStops() {
        val d = ChangeDetector(cols, rows, stableMode = true, threshold = 0.01, stableMs = 1000)
        var t = 0L
        // 0.5 s of motion: a block moving across the grid.
        for (i in 0 until 15) {
            val c = i % (cols - 3)
            assertNull(d.offer(grid(block = intArrayOf(c, 2, c + 2, 4)), t))
            t += 33
        }
        val stillFrom = t
        var fired: ChangeEvent? = null
        while (fired == null && t < stillFrom + 3000) {
            fired = d.offer(grid(block = intArrayOf(5, 2, 7, 4)), t)
            t += 33
        }
        assertNotNull(fired)
        assertEquals(ChangeReason.STABLE, fired!!.reason)
        val stillFor = fired.tMs - stillFrom
        assertTrue("fired after $stillFor ms", stillFor in 1000..1100)
    }
}
