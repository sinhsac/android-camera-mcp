package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TemplateTrackerTest {
    private val w = 160
    private val h = 120

    /** Smooth-ish random texture so NCC has structure (pure noise per pixel is too easy). */
    private fun texture(tw: Int, th: Int, seed: Int): FloatArray {
        val rnd = Random(seed)
        val coarse = FloatArray(((tw + 3) / 4 + 1) * ((th + 3) / 4 + 1)) { rnd.nextFloat() }
        val cw = (tw + 3) / 4 + 1
        return FloatArray(tw * th) { i ->
            val x = i % tw
            val y = i / tw
            coarse[(y / 4) * cw + x / 4] * 200f + 20f
        }
    }

    private val background = texture(w, h, 7).map { it * 0.5f + 40f }.toFloatArray()
    private val objectTex = texture(30, 24, 99)

    /** Frame with the object (30x24, optionally scaled) at (ox, oy); [hidden] leaves it out. */
    private fun frame(ox: Int, oy: Int, scale: Float = 1f, hidden: Boolean = false): FloatArray {
        val f = background.copyOf()
        if (hidden) return f
        val ow = (30 * scale).toInt()
        val oh = (24 * scale).toInt()
        for (y in 0 until oh) for (x in 0 until ow) {
            val fx = ox + x
            val fy = oy + y
            if (fx in 0 until w && fy in 0 until h) {
                val sx = (x / scale).toInt().coerceIn(0, 29)
                val sy = (y / scale).toInt().coerceIn(0, 23)
                f[fy * w + fx] = objectTex[sy * 30 + sx]
            }
        }
        return f
    }

    private fun box(ox: Int, oy: Int, scale: Float = 1f) =
        NormRect(ox.toFloat() / w, oy.toFloat() / h, 30 * scale / w, 24 * scale / h)

    @Test
    fun followsAMovingObject() {
        val t = TemplateTracker(w, h)
        t.init(frame(10, 30), box(10, 30))
        var x = 10
        var y = 30
        for (i in 1..22) { // stays inside the 160 px frame
            x += 3 + i % 3 // 3..5 px per frame
            y += if (i % 2 == 0) 1 else 0
            val s = t.update(frame(x, y))
            assertEquals("frame $i state", "ok", s.state)
        }
        val b = t.box
        assertEquals(x.toFloat(), b.x * w, 2.5f)
        assertEquals(y.toFloat(), b.y * h, 2.5f)
    }

    @Test
    fun followsSlowScaleChange() {
        val t = TemplateTracker(w, h)
        t.init(frame(60, 40), box(60, 40))
        var scale = 1f
        for (i in 1..6) {
            scale *= 1.05f
            val s = t.update(frame(60, 40, scale))
            assertTrue("frame $i ${s.state} ${s.score}", s.state != "lost")
        }
        assertEquals(30 * scale, t.box.w * w, 30 * scale * 0.2f)
    }

    @Test
    fun occlusionLeadsToLostAndReacquire() {
        val t = TemplateTracker(w, h)
        t.init(frame(40, 40), box(40, 40))
        var last = ""
        repeat(10) { last = t.update(frame(40, 40, hidden = true)).state }
        assertEquals("lost after occlusion (score ${t.lastScore})", "lost", last)
        assertTrue(t.lost)
        // The object comes back elsewhere; a full-frame search finds it.
        assertTrue("reacquire (score ${t.lastScore})", t.reacquire(frame(100, 70)))
        assertFalse(t.lost)
        assertEquals(100f, t.box.x * w, 3f)
        assertEquals(70f, t.box.y * h, 3f)
    }

    @Test
    fun brightnessChangeDoesNotBreakTracking() {
        val t = TemplateTracker(w, h)
        t.init(frame(50, 50), box(50, 50))
        val brighter = frame(53, 51).map { it * 1.3f + 10f }.toFloatArray()
        assertEquals("ok", t.update(brighter).state)
    }

    @Test
    fun iou() {
        assertEquals(1f, TemplateTracker.iou(NormRect(0f, 0f, 0.5f, 0.5f), NormRect(0f, 0f, 0.5f, 0.5f)), 1e-6f)
        assertEquals(0f, TemplateTracker.iou(NormRect(0f, 0f, 0.2f, 0.2f), NormRect(0.5f, 0.5f, 0.2f, 0.2f)), 1e-6f)
        assertEquals(1f / 3f, TemplateTracker.iou(NormRect(0f, 0f, 0.2f, 0.2f), NormRect(0.1f, 0f, 0.2f, 0.2f)), 1e-4f)
    }
}
