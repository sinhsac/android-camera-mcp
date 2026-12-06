package com.androidcameramcp.agent.agent

import com.androidcameramcp.agent.agent.CameraIdlePolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraIdlePolicyTest {

    private val minute = 60_000L

    @Test
    fun zeroTimeoutNeverCloses() {
        assertEquals(Decision.Never, CameraIdlePolicy.decide(10 * minute, 0, 0, frameUsersActive = false))
        assertEquals(Decision.Never, CameraIdlePolicy.decide(60 * minute, 0, -1, frameUsersActive = true))
    }

    @Test
    fun closesOnlyAfterTheTimeout() {
        assertEquals(Decision.CheckAgainIn(20_000), CameraIdlePolicy.decide(40_000, 0, minute, false))
        assertEquals(Decision.Close, CameraIdlePolicy.decide(60_000, 0, minute, false))
        assertEquals(Decision.Close, CameraIdlePolicy.decide(5 * minute, 0, minute, false))
    }

    @Test
    fun clockGoingBackwardsDoesNotClose() {
        assertEquals(Decision.CheckAgainIn(minute), CameraIdlePolicy.decide(0, 5_000, minute, false))
    }

    @Test
    fun frameUsersKeepTheCameraOpenAndAreCheckedEachTimeout() {
        // 2 min idle with a stream running: stay open, look again in one timeout.
        assertEquals(Decision.CheckAgainIn(minute), CameraIdlePolicy.decide(2 * minute, 0, minute, true))
        // Close to the limit: look again exactly at the limit.
        assertEquals(
            Decision.CheckAgainIn(30_000),
            CameraIdlePolicy.decide(10 * minute - 30_000, 0, minute, true),
        )
    }

    @Test
    fun forgottenFrameUsersAreStoppedAfterTheLimit() {
        assertEquals(
            Decision.StopFrameUsersAndClose,
            CameraIdlePolicy.decide(CameraIdlePolicy.FRAME_USER_MAX_IDLE_MS, 0, minute, true),
        )
    }

    @Test
    fun aTimeoutLongerThanTheFrameUserLimitWins() {
        assertEquals(Decision.CheckAgainIn(15 * minute), CameraIdlePolicy.decide(15 * minute, 0, 30 * minute, true))
        assertEquals(Decision.StopFrameUsersAndClose, CameraIdlePolicy.decide(30 * minute, 0, 30 * minute, true))
    }
}
