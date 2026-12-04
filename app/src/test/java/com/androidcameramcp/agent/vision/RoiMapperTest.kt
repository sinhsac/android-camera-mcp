package com.androidcameramcp.agent.vision

import org.junit.Assert.assertEquals
import org.junit.Test

class RoiMapperTest {

    private fun assertPoint(expected: NormPoint, actual: NormPoint) {
        assertEquals("x", expected.x, actual.x, 1e-6f)
        assertEquals("y", expected.y, actual.y, 1e-6f)
    }

    @Test
    fun noRotationIsIdentity() {
        assertPoint(NormPoint(0.2f, 0.7f), RoiMapper.uprightToBuffer(NormPoint(0.2f, 0.7f), 0))
    }

    @Test
    fun rotation90MapsCorners() {
        // A buffer turned 90° clockwise: its top-left pixel ends up top-right.
        assertPoint(NormPoint(1f, 0f), RoiMapper.bufferToUpright(NormPoint(0f, 0f), 90))
        assertPoint(NormPoint(0f, 0f), RoiMapper.uprightToBuffer(NormPoint(1f, 0f), 90))
        // Upright top-left came from the buffer's bottom-left.
        assertPoint(NormPoint(0f, 1f), RoiMapper.uprightToBuffer(NormPoint(0f, 0f), 90))
    }

    @Test
    fun rotation180FlipsBothAxes() {
        assertPoint(NormPoint(0.75f, 0.9f), RoiMapper.uprightToBuffer(NormPoint(0.25f, 0.1f), 180))
    }

    @Test
    fun rotation270MapsCorners() {
        // A buffer turned 90° counter-clockwise: its top-left pixel ends up bottom-left.
        assertPoint(NormPoint(0f, 1f), RoiMapper.bufferToUpright(NormPoint(0f, 0f), 270))
        assertPoint(NormPoint(0f, 0f), RoiMapper.uprightToBuffer(NormPoint(0f, 1f), 270))
    }

    @Test
    fun roundTripForAllRotations() {
        val points = listOf(NormPoint(0.1f, 0.2f), NormPoint(0.5f, 0.5f), NormPoint(0.9f, 0.3f), NormPoint(0f, 1f))
        for (rotation in listOf(0, 90, 180, 270, -90, 450)) {
            for (p in points) {
                val back = RoiMapper.bufferToUpright(RoiMapper.uprightToBuffer(p, rotation), rotation)
                assertPoint(p, back)
            }
        }
    }

    @Test
    fun centreStaysCentre() {
        for (rotation in listOf(0, 90, 180, 270)) {
            assertPoint(NormPoint(0.5f, 0.5f), RoiMapper.uprightToBuffer(NormPoint(0.5f, 0.5f), rotation))
        }
    }

    @Test
    fun outOfRangeIsClamped() {
        assertPoint(NormPoint(1f, 0f), RoiMapper.uprightToBuffer(NormPoint(1.5f, -0.2f), 0))
    }
}
