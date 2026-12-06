package com.androidcameramcp.agent.camera

/**
 * How long the camera has been in a transitional state (opening or closing)
 * without settling. The clock is passed in so this can be unit-tested.
 */
class TransitionClock(private val now: () -> Long) {
    @Volatile private var since = NOT_TRANSITIONAL

    /** Record a camera state change; the timer starts at the first transitional state. */
    fun note(transitional: Boolean) {
        if (!transitional) {
            since = NOT_TRANSITIONAL
        } else if (since == NOT_TRANSITIONAL) {
            since = now()
        }
    }

    fun reset() {
        since = NOT_TRANSITIONAL
    }

    /** Milliseconds spent opening/closing so far; 0 when the camera is settled. */
    fun stuckForMs(): Long {
        val s = since
        return if (s == NOT_TRANSITIONAL) 0L else (now() - s).coerceAtLeast(1L)
    }

    private companion object {
        const val NOT_TRANSITIONAL = -1L
    }
}
