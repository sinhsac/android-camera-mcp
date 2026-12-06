package com.androidcameramcp.agent.vision

import java.util.Locale
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** What one region did during a probe. Times are ms from the first sample. */
data class SignalResult(
    /** blinking | steady | turned_on | turned_off | changing | no_data */
    val state: String,
    val samples: Int,
    val durationMs: Long,
    val meanLuma: Double,
    val minLuma: Double,
    val maxLuma: Double,
    val contrast: Double,
    /** Heuristic for a steady region: true = bright like a lit light, false = dark, null = unclear or not steady. */
    val lit: Boolean?,
    val frequencyHz: Double?,
    val periodMs: Double?,
    val periodJitterMs: Double?,
    /** Fraction of the time spent in the bright state (0..1), when it changed state. */
    val duty: Double?,
    val initialOn: Boolean?,
    /** Times (ms) of every on/off transition, capped. */
    val edgesMs: List<Long>,
    /** Alternating durations (ms) of each state, starting with [initialOn], capped. */
    val patternMs: List<Long>,
    /** Colour while bright (or overall when steady). */
    val color: String?,
    val saturated: Boolean,
    val warnings: List<String>,
)

/**
 * Turns per-frame brightness samples of one region into on/off, blink
 * frequency, duty cycle and colour. Pure Kotlin for JVM unit tests.
 */
object SignalAnalyzer {

    /** Brightness spread (0..255 levels) below which a region counts as steady. */
    const val DEFAULT_MIN_CONTRAST = 20.0
    private const val MAX_LIST = 40

    fun analyze(
        tNs: LongArray,
        luma: FloatArray,
        cb: FloatArray,
        cr: FloatArray,
        n: Int = tNs.size,
        minContrast: Double = DEFAULT_MIN_CONTRAST,
        fps: Double? = null,
    ): SignalResult {
        if (n < 3) {
            return SignalResult(
                "no_data", n, 0, 0.0, 0.0, 0.0, 0.0, null, null, null, null, null, null,
                emptyList(), emptyList(), null, false, listOf("too few frames ($n)"),
            )
        }
        val t0 = tNs[0]
        val tMs = DoubleArray(n) { (tNs[it] - t0) / 1e6 }
        val durationMs = tMs[n - 1].roundToLong()
        val sorted = luma.copyOf(n).also { it.sort() }
        val lo = percentile(sorted, 0.05)
        val hi = percentile(sorted, 0.95)
        val contrast = hi - lo
        val mean = (0 until n).sumOf { luma[it].toDouble() } / n
        val saturated = (0 until n).count { luma[it] >= 250f } > n / 2
        val warnings = mutableListOf<String>()
        if (saturated) {
            warnings += "region saturates (white); lower exposure (e.g. camera_set_exposure iso=100 exposure_time_ms=1..4) for reliable colour and blink detection"
        }

        if (contrast < minContrast) {
            val lit = when {
                mean >= 160 -> true
                mean <= 60 -> false
                else -> null
            }
            return SignalResult(
                "steady", n, durationMs, mean, sorted[0].toDouble(), sorted[n - 1].toDouble(), contrast, lit,
                null, null, null, null, null, emptyList(), emptyList(),
                colorOf(luma, cb, cr, n) { true }, saturated, warnings,
            )
        }

        // Two-level state with hysteresis so sensor noise near the threshold
        // does not create false edges.
        val threshold = (lo + hi) / 2
        val hysteresis = contrast * 0.15
        val on = BooleanArray(n)
        var state = luma[0] > threshold
        for (i in 0 until n) {
            val v = luma[i]
            if (state && v < threshold - hysteresis) state = false
            else if (!state && v > threshold + hysteresis) state = true
            on[i] = state
        }
        val edges = mutableListOf<Double>()
        val rising = mutableListOf<Double>()
        for (i in 1 until n) {
            if (on[i] != on[i - 1]) {
                edges += tMs[i]
                if (on[i]) rising += tMs[i]
            }
        }
        var onTime = 0.0
        for (i in 0 until n - 1) if (on[i]) onTime += tMs[i + 1] - tMs[i]
        val total = tMs[n - 1]
        val duty = if (total > 0) onTime / total else null

        val pattern = mutableListOf<Long>()
        var last = 0.0
        for (e in edges) {
            pattern += (e - last).roundToLong()
            last = e
        }
        pattern += (total - last).roundToLong()

        val color = colorOf(luma, cb, cr, n) { on[it] }
        val initialOn = on[0]

        if (edges.isEmpty()) {
            return SignalResult(
                "changing", n, durationMs, mean, sorted[0].toDouble(), sorted[n - 1].toDouble(), contrast, null,
                null, null, null, null, initialOn, emptyList(), emptyList(), color, saturated,
                warnings + "brightness drifted without clear on/off steps",
            )
        }
        if (edges.size == 1) {
            return SignalResult(
                if (on[n - 1]) "turned_on" else "turned_off", n, durationMs, mean,
                sorted[0].toDouble(), sorted[n - 1].toDouble(), contrast, null, null, null, null, duty,
                initialOn, edges.map { it.roundToLong() }, pattern, color, saturated, warnings,
            )
        }

        var frequency: Double? = null
        var period: Double? = null
        var jitter: Double? = null
        if (rising.size >= 2) {
            // Average over all cycles: single periods are quantized to the
            // frame interval, the span between first and last rise is not.
            val periods = rising.zipWithNext { a, b -> b - a }
            period = (rising.last() - rising.first()) / (rising.size - 1)
            frequency = 1000.0 / period
            val m = periods.average()
            jitter = sqrt(periods.sumOf { (it - m) * (it - m) } / periods.size)
        } else {
            // Two edges but only one rising one: half a cycle; estimate from both.
            val gaps = edges.zipWithNext { a, b -> b - a }
            if (gaps.isNotEmpty()) {
                period = 2 * median(gaps)
                frequency = 1000.0 / period
            }
        }
        val measuredFps = if (total > 0) (n - 1) * 1000.0 / total else null
        val rate = fps ?: measuredFps
        if (frequency != null && rate != null && frequency > rate / 2.5) {
            warnings += String.format(Locale.US, "blink rate is close to the frame rate (%.1f fps); the frequency may be aliased", rate)
        }
        if (jitter != null && period != null && jitter > period * 0.25) {
            warnings += "irregular timing: see pattern_ms (blink code or bursts?)"
        }
        return SignalResult(
            "blinking", n, durationMs, mean, sorted[0].toDouble(), sorted[n - 1].toDouble(), contrast, null,
            frequency, period, jitter, duty, initialOn,
            edges.take(MAX_LIST).map { it.roundToLong() }, pattern.take(MAX_LIST), color, saturated, warnings,
        )
    }

    private inline fun colorOf(luma: FloatArray, cb: FloatArray, cr: FloatArray, n: Int, use: (Int) -> Boolean): String? {
        var sy = 0.0
        var su = 0.0
        var sv = 0.0
        var c = 0
        for (i in 0 until n) {
            if (!use(i)) continue
            sy += luma[i]
            su += cb[i]
            sv += cr[i]
            c++
        }
        if (c == 0) return null
        return ColorClassifier.classify(sy / c, su / c, sv / c)
    }

    private fun percentile(sorted: FloatArray, p: Double): Double {
        val idx = (p * (sorted.size - 1)).coerceIn(0.0, (sorted.size - 1).toDouble())
        val lo = idx.toInt()
        val hi = minOf(lo + 1, sorted.size - 1)
        val f = idx - lo
        return sorted[lo] * (1 - f) + sorted[hi] * f
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }
}
