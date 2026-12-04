package com.androidcameramcp.agent.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SensorFormatTest {

    @Test
    fun shortShutterTimesAreFractions() {
        assertEquals("1/1000 s", SensorFormat.shutterLabel(1_000_000L))
        assertEquals("1/30 s", SensorFormat.shutterLabel(33_333_333L))
        assertEquals("1/120 s", SensorFormat.shutterLabel(8_333_333L))
    }

    @Test
    fun longShutterTimesAreSeconds() {
        assertEquals("0.5 s", SensorFormat.shutterLabel(500_000_000L))
        assertEquals("2 s", SensorFormat.shutterLabel(2_000_000_000L))
        assertEquals("?", SensorFormat.shutterLabel(0L))
    }

    @Test
    fun antibandingNamesRoundTrip() {
        for (name in listOf("off", "50hz", "60hz", "auto")) {
            val mode = SensorFormat.antibandingMode(name)!!
            assertEquals(name, SensorFormat.antibandingName(mode))
        }
        assertEquals(SensorFormat.antibandingMode("50hz"), SensorFormat.antibandingMode(" 50HZ "))
        assertNull(SensorFormat.antibandingMode("100hz"))
    }
}
