package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Test

class ColorClassifierTest {

    /** BT.601 full-range RGB -> YCbCr, as camera YUV frames use. */
    private fun classifyRgb(r: Int, g: Int, b: Int): String {
        val y = 0.299 * r + 0.587 * g + 0.114 * b
        val cb = 128 - 0.168736 * r - 0.331264 * g + 0.5 * b
        val cr = 128 + 0.5 * r - 0.418688 * g - 0.081312 * b
        return ColorClassifier.classify(y, cb, cr)
    }

    @Test
    fun primaryAndSecondaryColours() {
        assertEquals("red", classifyRgb(255, 0, 0))
        assertEquals("green", classifyRgb(0, 255, 0))
        assertEquals("blue", classifyRgb(0, 0, 255))
        assertEquals("yellow", classifyRgb(255, 255, 0))
        assertEquals("cyan", classifyRgb(0, 255, 255))
        assertEquals("magenta", classifyRgb(255, 0, 255))
        assertEquals("orange", classifyRgb(255, 140, 0))
    }

    @Test
    fun dimLedColoursStillClassify() {
        assertEquals("red", classifyRgb(140, 20, 20))
        assertEquals("green", classifyRgb(30, 150, 40))
        assertEquals("blue", classifyRgb(20, 40, 170))
    }

    @Test
    fun neutrals() {
        assertEquals("white", classifyRgb(250, 250, 250))
        assertEquals("gray", classifyRgb(120, 120, 120))
        assertEquals("dark", classifyRgb(10, 10, 12))
    }
}
