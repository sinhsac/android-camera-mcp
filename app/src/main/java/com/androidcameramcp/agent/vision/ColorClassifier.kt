package com.androidcameramcp.agent.vision

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Names the colour of a region from its mean Y / Cb / Cr (BT.601, 0..255).
 * Hue anchors are the Cb/Cr angles of the pure colours. Meant for LEDs and
 * indicator lights, so the vocabulary is small on purpose.
 */
object ColorClassifier {

    private val anchors = listOf(
        "magenta" to 52.0,
        "red" to 109.0,
        "orange" to 149.0,
        "yellow" to 171.0,
        "green" to 232.0,
        "cyan" to 289.0,
        "blue" to 351.0,
    )

    /** Chroma below this counts as a neutral colour (white / gray / dark). */
    const val NEUTRAL_CHROMA = 10.0

    fun classify(y: Double, cb: Double, cr: Double): String {
        val u = cb - 128.0
        val v = cr - 128.0
        if (hypot(u, v) < NEUTRAL_CHROMA) {
            return when {
                y >= 170 -> "white"
                y <= 50 -> "dark"
                else -> "gray"
            }
        }
        var angle = Math.toDegrees(atan2(v, u))
        if (angle < 0) angle += 360.0
        return anchors.minByOrNull { (_, a) -> angularDistance(angle, a) }!!.first
    }

    fun chroma(cb: Double, cr: Double): Double = hypot(cb - 128.0, cr - 128.0)

    private fun angularDistance(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180) 360 - d else d
    }
}
