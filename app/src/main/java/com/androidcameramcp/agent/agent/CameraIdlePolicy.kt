package com.androidcameramcp.agent.agent

/**
 * When to close the camera after the last camera command, to save battery
 * and heat. The camera opens again on the next command.
 *
 * A stream or a tracked target reads live frames between commands, so it
 * keeps the camera open, but only up to [FRAME_USER_MAX_IDLE_MS] without a
 * command: a forgotten target must not run the camera all day.
 */
object CameraIdlePolicy {
    const val DEFAULT_IDLE_CLOSE_S = 60
    const val FRAME_USER_MAX_IDLE_MS = 10 * 60_000L

    sealed interface Decision {
        /** Close the camera now. */
        data object Close : Decision

        /** Stop the stream / target, then close the camera. */
        data object StopFrameUsersAndClose : Decision

        /** Look again after [ms]. */
        data class CheckAgainIn(val ms: Long) : Decision

        /** Closing is turned off. */
        data object Never : Decision
    }

    /**
     * @param nowMs and [lastUseMs] on the same clock (elapsedRealtime).
     * @param timeoutMs idle time before closing; 0 or less = never close.
     * @param frameUsersActive a stream or tracked target is reading frames.
     */
    fun decide(
        nowMs: Long,
        lastUseMs: Long,
        timeoutMs: Long,
        frameUsersActive: Boolean,
        frameUserMaxIdleMs: Long = FRAME_USER_MAX_IDLE_MS,
    ): Decision {
        if (timeoutMs <= 0) return Decision.Never
        val idle = (nowMs - lastUseMs).coerceAtLeast(0)
        if (!frameUsersActive) {
            return if (idle >= timeoutMs) Decision.Close else Decision.CheckAgainIn(timeoutMs - idle)
        }
        val limit = maxOf(timeoutMs, frameUserMaxIdleMs)
        if (idle >= limit) return Decision.StopFrameUsersAndClose
        // A stream can end by itself, so look again within one timeout.
        return Decision.CheckAgainIn(minOf(timeoutMs, limit - idle))
    }
}
