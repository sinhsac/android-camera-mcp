package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class LumaSamplerTest {
    private val w = 8
    private val h = 4

    /** Y = 0 on the buffer's left half, 200 on the right; U/V interleaved (pixel stride 2). */
    private fun planes(u: Int = 128, v: Int = 128): YuvPlanes {
        val y = ByteBuffer.allocate(w * h)
        for (row in 0 until h) for (col in 0 until w) y.put(row * w + col, (if (col < w / 2) 0 else 200).toByte())
        val uvRowStride = w
        val uv = ByteBuffer.allocate(uvRowStride * (h / 2))
        val vv = ByteBuffer.allocate(uvRowStride * (h / 2))
        for (i in 0 until uv.capacity()) {
            uv.put(i, u.toByte())
            vv.put(i, v.toByte())
        }
        return YuvPlanes(y, w, uv, vv, uvRowStride, 2, w, h)
    }

    @Test
    fun regionMeansWithoutRotation() {
        val p = planes()
        assertEquals(0f, LumaSampler.regionMeans(p, 0, NormRect(0f, 0f, 0.5f, 1f))[0], 0.01f)
        assertEquals(200f, LumaSampler.regionMeans(p, 0, NormRect(0.5f, 0f, 0.5f, 1f))[0], 0.01f)
    }

    @Test
    fun rotation90MapsBufferLeftToUprightTop() {
        // Turning the buffer 90° clockwise puts its left half on top.
        val p = planes()
        assertEquals(0f, LumaSampler.regionMeans(p, 90, NormRect(0f, 0f, 1f, 0.5f))[0], 0.01f)
        assertEquals(200f, LumaSampler.regionMeans(p, 90, NormRect(0f, 0.5f, 1f, 0.5f))[0], 0.01f)
    }

    @Test
    fun rotation270MapsBufferLeftToUprightBottom() {
        val p = planes()
        assertEquals(200f, LumaSampler.regionMeans(p, 270, NormRect(0f, 0f, 1f, 0.5f))[0], 0.01f)
        assertEquals(0f, LumaSampler.regionMeans(p, 270, NormRect(0f, 0.5f, 1f, 0.5f))[0], 0.01f)
    }

    @Test
    fun chromaIsReadFromInterleavedPlanes() {
        val means = LumaSampler.regionMeans(planes(u = 90, v = 240), 0, NormRect.FULL)
        assertEquals(90f, means[1], 0.01f)
        assertEquals(240f, means[2], 0.01f)
    }

    @Test
    fun uprightGridFollowsRotation() {
        val g0 = LumaSampler.uprightGrid(planes(), 0, NormRect.FULL, cols = 2, rows = 1)
        assertEquals(0f, g0[0], 0.01f)
        assertEquals(200f, g0[1], 0.01f)
        val g180 = LumaSampler.uprightGrid(planes(), 180, NormRect.FULL, cols = 2, rows = 1)
        assertEquals(200f, g180[0], 0.01f)
        assertEquals(0f, g180[1], 0.01f)
    }
}
