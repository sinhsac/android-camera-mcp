package com.androidcameramcp.agent.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class TransitionClockTest {
    private var t = 1_000L
    private val clock = TransitionClock { t }

    @Test
    fun settledCameraIsNotStuck() {
        assertEquals(0L, clock.stuckForMs())
        clock.note(transitional = false)
        t += 60_000
        assertEquals(0L, clock.stuckForMs())
    }

    @Test
    fun timeCountsFromTheFirstTransitionalState() {
        clock.note(transitional = true) // OPENING
        t += 3_000
        clock.note(transitional = true) // CLOSING, REOPENING: still the same episode
        t += 6_000
        assertEquals(9_000L, clock.stuckForMs())
        clock.note(transitional = false) // OPEN
        assertEquals(0L, clock.stuckForMs())
    }

    @Test
    fun aJustStartedTransitionCountsAsNonZero() {
        clock.note(transitional = true)
        assertEquals(1L, clock.stuckForMs())
        clock.reset()
        assertEquals(0L, clock.stuckForMs())
    }
}
