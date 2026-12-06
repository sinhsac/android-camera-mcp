package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactSheetLayoutTest {

    @Test
    fun fitsWithinMaxDimension() {
        for (count in 1..24) {
            for (aspect in listOf(4f / 3f, 3f / 4f, 16f / 9f, 1f)) {
                val l = ContactSheetLayout.compute(count, aspect, 1600)
                assertTrue("count $count aspect $aspect: ${l.width}x${l.height}", l.width <= 1600 && l.height <= 1600)
                assertTrue(l.cols * l.rows >= count)
                assertTrue("no empty last row", (l.rows - 1) * l.cols < count)
                assertEquals(aspect.toDouble(), l.tileWidth.toDouble() / l.tileHeight, 0.05)
            }
        }
    }

    @Test
    fun eightLandscapeFramesMakeANearSquareSheet() {
        val l = ContactSheetLayout.compute(8, 4f / 3f, 1600)
        assertEquals(3, l.cols)
        assertEquals(3, l.rows)
        assertEquals(l.gap to l.gap, l.origin(0))
        assertEquals(l.gap + l.tileWidth + l.gap to l.gap, l.origin(1))
        assertEquals(l.gap to l.gap + l.tileHeight + l.gap, l.origin(3))
    }

    @Test
    fun twoFramesSideBySide() {
        val l = ContactSheetLayout.compute(2, 4f / 3f, 1600)
        assertEquals(2, l.cols)
        assertEquals(1, l.rows)
    }
}
