package com.androidcameramcp.agent.vision

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/** Grid placement of [count] equally sized tiles in one contact-sheet image. */
data class ContactSheetLayout(
    val count: Int,
    val cols: Int,
    val rows: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val gap: Int,
) {
    val width: Int get() = cols * tileWidth + (cols + 1) * gap
    val height: Int get() = rows * tileHeight + (rows + 1) * gap

    /** Top-left pixel of tile [index] (row-major). */
    fun origin(index: Int): Pair<Int, Int> {
        val c = index % cols
        val r = index / cols
        return gap + c * (tileWidth + gap) to gap + r * (tileHeight + gap)
    }

    companion object {
        /**
         * Chooses columns so the sheet is roughly as wide as tall for frames of
         * [frameAspect] (width / height), and sizes tiles so the sheet's long
         * edge is at most [maxDimension].
         */
        fun compute(count: Int, frameAspect: Float, maxDimension: Int, gap: Int = 4): ContactSheetLayout {
            require(count >= 1) { "count must be >= 1" }
            val aspect = frameAspect.coerceIn(0.2f, 5f)
            var cols = max(1, ceil(sqrt(count / aspect.toDouble())).toInt()).coerceAtMost(count)
            var rows = ceil(count.toDouble() / cols).toInt()
            // Drop a column if the last row would be empty.
            while (cols > 1 && (rows) * (cols - 1) >= count) {
                cols--
                rows = ceil(count.toDouble() / cols).toInt()
            }
            val usableW = (maxDimension - (cols + 1) * gap).toFloat() / cols
            val usableH = (maxDimension - (rows + 1) * gap).toFloat() / rows
            var tileW = usableW
            var tileH = tileW / aspect
            if (tileH > usableH) {
                tileH = usableH
                tileW = tileH * aspect
            }
            return ContactSheetLayout(count, cols, rows, max(16, tileW.toInt()), max(16, tileH.toInt()), gap)
        }
    }
}
