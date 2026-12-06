package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

class ClarityTest {

    /** Smooth random texture: a coarse random grid, bilinearly interpolated (like a PCB or printed text at a distance). */
    private fun texture(w: Int, h: Int, cell: Int, seed: Int): FloatArray {
        val rnd = Random(seed)
        val cw = w / cell + 2
        val ch = h / cell + 2
        val coarse = FloatArray(cw * ch) { rnd.nextFloat() * 180f + 40f }
        return FloatArray(w * h) { i ->
            val fx = (i % w).toFloat() / cell
            val fy = (i / w).toFloat() / cell
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val ax = fx - x0
            val ay = fy - y0
            val top = coarse[y0 * cw + x0] * (1 - ax) + coarse[y0 * cw + x0 + 1] * ax
            val bottom = coarse[(y0 + 1) * cw + x0] * (1 - ax) + coarse[(y0 + 1) * cw + x0 + 1] * ax
            top * (1 - ay) + bottom * ay
        }
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray = FloatArray(w * h) { i ->
        val x = i % w
        val y = i / w
        var s = 0f
        var n = 0
        for (dy in -r..r) for (dx in -r..r) {
            val sx = x + dx
            val sy = y + dy
            if (sx in 0 until w && sy in 0 until h) {
                s += src[sy * w + sx]
                n++
            }
        }
        s / n
    }

    /** frame(x, y) = scene(x - dx, y - dy): the camera moved so the scene appears shifted by (dx, dy). */
    private fun shifted(scene: FloatArray, sw: Int, w: Int, h: Int, ox: Int, oy: Int): FloatArray =
        FloatArray(w * h) { i -> scene[(i / w + oy) * sw + i % w + ox] }

    private fun gray(l: FloatArray): IntArray = IntArray(l.size) { i ->
        val v = l[i].toInt().coerceIn(0, 255)
        (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }

    @Test
    fun blurLowersSharpnessAndContrastDoesNotMatter() {
        val w = 200
        val h = 150
        val sharp = texture(w, h, 2, 1)
        val soft = boxBlur(sharp, w, h, 2)
        val s = Clarity.sharpness(sharp, w, h)
        val b = Clarity.sharpness(soft, w, h)
        assertTrue("sharp ${s.value} vs blurred ${b.value}", s.value > 3 * b.value)
        // Half the contrast (darker exposure / flatter tone curve) keeps the score close.
        val dim = FloatArray(sharp.size) { sharp[it] * 0.5f + 30f }
        val d = Clarity.sharpness(dim, w, h)
        assertEquals(1.0, d.value / s.value, 0.1)
        assertFalse(s.flat)
        assertTrue(Clarity.sharpness(FloatArray(w * h) { 128f }, w, h).flat)
    }

    @Test
    fun resizeAveragesAreas() {
        val src = floatArrayOf(
            0f, 2f, 10f, 10f,
            4f, 6f, 10f, 10f,
            1f, 1f, 3f, 5f,
            1f, 1f, 7f, 9f,
        )
        val out = Clarity.resize(src, 4, 4, 2, 2)
        assertEquals(listOf(3f, 10f, 1f, 6f), out.toList())
        assertEquals(1000 to 750, Clarity.fit(4000, 3000, 1000))
        assertEquals(400 to 300, Clarity.fit(400, 300, 1000))
    }

    @Test
    fun alignFindsTheShiftEvenWithNoise() {
        val sw = 400
        val sh = 320
        val scene = texture(sw, sh, 5, 3)
        val w = 320
        val h = 240
        val ref = shifted(scene, sw, w, h, 40, 40)
        val rnd = Random(5)
        for ((ox, oy) in listOf(47 to 35, 40 to 40, 20 to 62, 61 to 19)) {
            val frame = shifted(scene, sw, w, h, ox, oy).map { it + (rnd.nextFloat() - 0.5f) * 20f }.toFloatArray()
            val s = Clarity.align(ref, frame, w, h, 24)
            // frame(x - (ox - 40), ...) == ref(x, ...)
            assertEquals("dx for $ox,$oy", 40 - ox, s.dx)
            assertEquals("dy for $ox,$oy", 40 - oy, s.dy)
            assertTrue(s.residual < 10.0)
        }
    }

    @Test
    fun stackingAlignedNoisyFramesReducesNoise() {
        val sw = 260
        val w = 200
        val h = 150
        val scene = texture(sw, 210, 4, 9)
        val clean = shifted(scene, sw, w, h, 30, 30)
        val rnd = Random(11)
        val offsets = listOf(30 to 30, 33 to 28, 27 to 31, 31 to 34)
        val frames = offsets.map { (ox, oy) ->
            shifted(scene, sw, w, h, ox, oy).map { it + rnd.nextGaussian() * 12f }.toFloatArray()
        }
        val acc = Clarity.Accumulator(w, h)
        val refLuma = frames[0]
        for (f in frames) acc.add(gray(f), Clarity.align(refLuma, f, w, h, 16))
        assertEquals(4, acc.frames)
        val out = Clarity.luma(acc.result())
        fun noise(img: FloatArray): Double {
            var s = 0.0
            var n = 0
            for (y in 8 until h - 8) for (x in 8 until w - 8) {
                val d = img[y * w + x] - clean[y * w + x]
                s += d * d
                n++
            }
            return sqrt(s / n)
        }
        val single = noise(Clarity.luma(gray(frames[0])))
        val stacked = noise(out)
        assertTrue("single $single stacked $stacked", stacked < single * 0.62)
    }

    @Test
    fun movedFramesAreFoundAndCanBeTakenBack() {
        // Static frames: equal noise residuals (values from the POCO F1, ISO 1800).
        assertEquals(listOf(false, false, false), Clarity.movedFrames(listOf(3.06, 3.07, 3.07), 55.0))
        // A hand in one frame: its residual jumps.
        assertEquals(listOf(false, true, false), Clarity.movedFrames(listOf(3.1, 11.0, 3.0), 55.0))
        // Everything moved a lot (continuous motion): the share-of-contrast rule still catches it.
        assertEquals(listOf(true, true), Clarity.movedFrames(listOf(20.0, 22.0), 55.0))
        // A flat scene cannot be judged.
        assertEquals(listOf(false), Clarity.movedFrames(listOf(9.0), 2.0))

        val w = 4
        val h = 2
        val a = IntArray(w * h) { 0xFF102030.toInt() }
        val b = IntArray(w * h) { 0xFFF0E0D0.toInt() }
        val acc = Clarity.Accumulator(w, h)
        acc.add(a, Clarity.Shift(0, 0))
        acc.add(b, Clarity.Shift(1, 0))
        acc.remove(b, Clarity.Shift(1, 0))
        assertEquals(1, acc.frames)
        assertEquals(a.toList(), acc.result().toList())
    }

    @Test
    fun uprightRectMapsToTheBuffer() {
        val r = NormRect(0.1f, 0.2f, 0.3f, 0.4f)
        val b90 = RoiMapper.uprightRectToBuffer(r, 90)
        assertEquals(0.2f, b90.x, 1e-5f)
        assertEquals(0.6f, b90.y, 1e-5f)
        assertEquals(0.4f, b90.w, 1e-5f)
        assertEquals(0.3f, b90.h, 1e-5f)
        val b0 = RoiMapper.uprightRectToBuffer(r, 0)
        assertEquals(r.x, b0.x, 1e-5f)
        assertEquals(r.y, b0.y, 1e-5f)
        assertEquals(r.w, b0.w, 1e-5f)
        assertEquals(r.h, b0.h, 1e-5f)
        val b180 = RoiMapper.uprightRectToBuffer(r, 180)
        assertEquals(0.6f, b180.x, 1e-5f)
        assertEquals(0.4f, b180.y, 1e-5f)
    }

    private fun Random.nextGaussian(): Float {
        // Box-Muller
        val u1 = nextDouble().coerceAtLeast(1e-9)
        val u2 = nextDouble()
        return (sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2 * Math.PI * u2)).toFloat()
    }
}
