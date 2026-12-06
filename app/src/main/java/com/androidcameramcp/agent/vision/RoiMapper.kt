package com.androidcameramcp.agent.vision

/** A point in normalized image coordinates (0..1, origin top-left). */
data class NormPoint(val x: Float, val y: Float)

/**
 * Maps normalized coordinates between the upright image the AI sees and the
 * camera buffer, which is in sensor orientation.
 *
 * `rotationDegrees` is the clockwise rotation that makes the buffer upright,
 * i.e. `ImageInfo.rotationDegrees` or `CameraInfo.getSensorRotationDegrees(targetRotation)`.
 * Pure Kotlin so it can be unit-tested on the JVM.
 */
object RoiMapper {

    /** Upright point (what the AI sees) -> point in the unrotated camera buffer. */
    fun uprightToBuffer(p: NormPoint, rotationDegrees: Int): NormPoint {
        val x = p.x.coerceIn(0f, 1f)
        val y = p.y.coerceIn(0f, 1f)
        return when (normalize(rotationDegrees)) {
            90 -> NormPoint(y, 1f - x)
            180 -> NormPoint(1f - x, 1f - y)
            270 -> NormPoint(1f - y, x)
            else -> NormPoint(x, y)
        }
    }

    /** Point in the unrotated camera buffer -> upright point. Inverse of [uprightToBuffer]. */
    fun bufferToUpright(p: NormPoint, rotationDegrees: Int): NormPoint {
        val x = p.x.coerceIn(0f, 1f)
        val y = p.y.coerceIn(0f, 1f)
        return when (normalize(rotationDegrees)) {
            90 -> NormPoint(1f - y, x)
            180 -> NormPoint(1f - x, 1f - y)
            270 -> NormPoint(y, 1f - x)
            else -> NormPoint(x, y)
        }
    }

    /** Upright rectangle -> the same rectangle in the unrotated camera buffer (both normalized 0..1). */
    fun uprightRectToBuffer(r: NormRect, rotationDegrees: Int): NormRect {
        val a = uprightToBuffer(NormPoint(r.x, r.y), rotationDegrees)
        val b = uprightToBuffer(NormPoint(r.x + r.w, r.y + r.h), rotationDegrees)
        val x0 = minOf(a.x, b.x)
        val y0 = minOf(a.y, b.y)
        return NormRect(x0, y0, maxOf(a.x, b.x) - x0, maxOf(a.y, b.y) - y0)
    }

    private fun normalize(degrees: Int): Int {
        val d = ((degrees % 360) + 360) % 360
        return (d + 45) / 90 * 90 % 360
    }
}
