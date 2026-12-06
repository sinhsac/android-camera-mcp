package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SignalAnalyzerTest {

    private data class Series(val t: LongArray, val y: FloatArray, val cb: FloatArray, val cr: FloatArray)

    /** Samples at [fps] for [seconds]; [level] gives luma at time (s); noise is uniform ±[noise]. */
    private fun sample(
        fps: Double,
        seconds: Double,
        noise: Float = 4f,
        onCb: Float = 128f,
        onCr: Float = 128f,
        level: (Double) -> Float,
    ): Series {
        val n = (fps * seconds).toInt()
        val rnd = Random(42)
        val t = LongArray(n) { (it * 1e9 / fps).toLong() + 1_000_000_000L }
        val y = FloatArray(n)
        val cb = FloatArray(n)
        val cr = FloatArray(n)
        for (i in 0 until n) {
            val base = level(i / fps)
            y[i] = (base + (rnd.nextFloat() * 2 - 1) * noise).coerceIn(0f, 255f)
            val on = base > 120
            cb[i] = if (on) onCb else 128f
            cr[i] = if (on) onCr else 128f
        }
        return Series(t, y, cb, cr)
    }

    private fun square(freq: Double, duty: Double, phase: Double = 0.13): (Double) -> Float = { s ->
        val p = ((s * freq + phase) % 1.0)
        if (p < duty) 200f else 30f
    }

    private fun analyze(s: Series) = SignalAnalyzer.analyze(s.t, s.y, s.cb, s.cr)

    @Test
    fun measuresBlinkFrequencyAndDuty() {
        for ((freq, duty) in listOf(0.5 to 0.5, 1.0 to 0.5, 2.2 to 0.3, 2.5 to 0.5, 5.0 to 0.5, 3.0 to 0.1, 1.0 to 0.9)) {
            val r = analyze(sample(30.0, 6.0, level = square(freq, duty)))
            assertEquals("state at $freq Hz", "blinking", r.state)
            assertEquals("frequency at $freq Hz", freq, r.frequencyHz!!, freq * 0.05)
            assertEquals("duty at $freq Hz / $duty", duty, r.duty!!, 0.07)
            assertTrue(r.edgesMs.isNotEmpty())
            assertTrue(r.patternMs.isNotEmpty())
        }
    }

    @Test
    fun reportsColourOfTheOnState() {
        // Pure green in BT.601 YCbCr: Cb≈54, Cr≈34.
        val r = analyze(sample(30.0, 4.0, onCb = 54f, onCr = 34f, level = square(1.0, 0.5)))
        assertEquals("green", r.color)
    }

    @Test
    fun steadyBrightAndDark() {
        val bright = analyze(sample(30.0, 3.0) { 210f })
        assertEquals("steady", bright.state)
        assertEquals(true, bright.lit)
        assertNull(bright.frequencyHz)
        val dark = analyze(sample(30.0, 3.0) { 25f })
        assertEquals("steady", dark.state)
        assertEquals(false, dark.lit)
    }

    @Test
    fun noiseAloneIsSteady() {
        val r = analyze(sample(30.0, 3.0, noise = 8f) { 110f })
        assertEquals("steady", r.state)
    }

    @Test
    fun singleTransitionIsTurnedOnOrOff() {
        val on = analyze(sample(30.0, 4.0) { s -> if (s < 2.0) 30f else 200f })
        assertEquals("turned_on", on.state)
        assertEquals(1, on.edgesMs.size)
        assertEquals(2000.0, on.edgesMs[0].toDouble(), 50.0)
        assertEquals(false, on.initialOn)
        val off = analyze(sample(30.0, 4.0) { s -> if (s < 1.0) 200f else 30f })
        assertEquals("turned_off", off.state)
    }

    @Test
    fun saturationIsFlagged() {
        val r = analyze(sample(30.0, 3.0, noise = 0f) { 255f })
        assertTrue(r.saturated)
        assertTrue(r.warnings.any { it.contains("saturates") })
    }

    @Test
    fun fastBlinkWarnsAboutAliasing() {
        // 6 Hz sampled at 12 fps: exactly on, off, on, off... at the Nyquist limit.
        val r = analyze(sample(12.0, 4.0, noise = 0f, level = square(6.0, 0.5)))
        assertEquals(6.0, r.frequencyHz!!, 0.3)
        assertTrue(r.warnings.joinToString(), r.warnings.any { it.contains("aliased") })
    }

    @Test
    fun blinkCodeShowsUpInPattern() {
        // Three 150 ms flashes 150 ms apart, then 1.5 s dark, repeated.
        val code: (Double) -> Float = { s ->
            val p = s % 2.4
            if (p < 0.9 && (p % 0.3) < 0.15) 200f else 30f
        }
        val r = analyze(sample(30.0, 7.2, level = code))
        assertEquals("blinking", r.state)
        assertTrue(r.warnings.any { it.contains("irregular") })
        val onDurations = r.patternMs.filterIndexed { i, _ -> (i % 2 == 0) == (r.initialOn == true) }
        assertTrue(onDurations.isNotEmpty())
    }

    @Test
    fun tooFewSamples() {
        val r = SignalAnalyzer.analyze(longArrayOf(0, 1), floatArrayOf(1f, 2f), floatArrayOf(128f, 128f), floatArrayOf(128f, 128f))
        assertEquals("no_data", r.state)
        assertFalse(r.saturated)
    }
}
