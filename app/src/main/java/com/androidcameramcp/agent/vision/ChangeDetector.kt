package com.androidcameramcp.agent.vision

import kotlin.math.abs

/** Why [ChangeDetector] fired. */
enum class ChangeReason { CHANGED, STABLE }

data class ChangeEvent(
    val reason: ChangeReason,
    val tMs: Long,
    /** Fraction of grid cells that differ (from the baseline in CHANGE mode, from the previous frame in STABLE mode). */
    val changedFraction: Double,
    /** Bounding box of changed cells in the grid's own 0..1 coordinates, or null. */
    val box: NormRect?,
    /** Most of the frame changed at once: the camera itself probably moved. */
    val cameraMoving: Boolean,
)

/**
 * Detects "something changed" or "everything is still" on a grid of mean
 * luma values (see [LumaSampler.uprightGrid]). Each grid is normalized by its
 * own mean first, so auto-exposure drift does not count as change.
 * Pure Kotlin for JVM unit tests.
 */
class ChangeDetector(
    private val cols: Int,
    private val rows: Int,
    private val stableMode: Boolean,
    /** Fraction of cells that must differ (change) or may differ (stable). */
    private val threshold: Double,
    /** Luma difference (0..255) for one cell to count as changed. */
    private val cellDelta: Float = 14f,
    /** STABLE mode: how long the scene must stay still. */
    private val stableMs: Long = 1000,
    /** CHANGE mode: consecutive frames over the threshold before firing. */
    private val confirmFrames: Int = 2,
    private val movingFraction: Double = 0.6,
) {
    private var baseline: FloatArray? = null
    private var previous: FloatArray? = null
    private var hits = 0
    private var stillSinceMs: Long? = null
    private var firstMs: Long? = null

    var maxFraction = 0.0
        private set
    var lastFraction = 0.0
        private set
    var frames = 0
        private set

    /** Feed one grid; returns an event when the condition is met, else null. */
    fun offer(grid: FloatArray, tMs: Long): ChangeEvent? {
        require(grid.size == cols * rows) { "grid size ${grid.size} != ${cols * rows}" }
        val g = normalized(grid)
        frames++
        if (firstMs == null) firstMs = tMs
        if (stableMode) {
            val prev = previous
            previous = g
            if (prev == null) {
                stillSinceMs = tMs
                return null
            }
            val (frac, box) = diff(prev, g)
            lastFraction = frac
            if (frac > maxFraction) maxFraction = frac
            if (frac > threshold) {
                stillSinceMs = tMs
                return null
            }
            val since = stillSinceMs ?: tMs
            if (tMs - since >= stableMs) {
                return ChangeEvent(ChangeReason.STABLE, tMs, frac, box, false)
            }
            return null
        }
        val base = baseline
        if (base == null) {
            baseline = g
            return null
        }
        val (frac, box) = diff(base, g)
        lastFraction = frac
        if (frac > maxFraction) maxFraction = frac
        hits = if (frac >= threshold) hits + 1 else 0
        if (hits >= confirmFrames) {
            return ChangeEvent(ChangeReason.CHANGED, tMs, frac, box, frac >= movingFraction)
        }
        return null
    }

    private fun normalized(grid: FloatArray): FloatArray {
        val mean = grid.average().toFloat()
        return FloatArray(grid.size) { grid[it] - mean }
    }

    private fun diff(a: FloatArray, b: FloatArray): Pair<Double, NormRect?> {
        var count = 0
        var minC = cols
        var minR = rows
        var maxC = -1
        var maxR = -1
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val i = r * cols + c
                if (abs(a[i] - b[i]) > cellDelta) {
                    count++
                    if (c < minC) minC = c
                    if (c > maxC) maxC = c
                    if (r < minR) minR = r
                    if (r > maxR) maxR = r
                }
            }
        }
        val box = if (count == 0) {
            null
        } else {
            NormRect(
                minC.toFloat() / cols,
                minR.toFloat() / rows,
                (maxC - minC + 1).toFloat() / cols,
                (maxR - minR + 1).toFloat() / rows,
            )
        }
        return count.toDouble() / (cols * rows) to box
    }
}
