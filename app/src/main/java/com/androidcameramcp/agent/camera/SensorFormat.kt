package com.androidcameramcp.agent.camera

import android.hardware.camera2.CameraMetadata
import java.util.Locale
import kotlin.math.roundToLong

/** Names and labels for Camera2 sensor values. Pure Kotlin so it can be unit-tested. */
object SensorFormat {

    /** Human-readable shutter time: "1/1000 s", "1/30 s", "0.5 s", "2 s". */
    fun shutterLabel(exposureTimeNs: Long): String {
        if (exposureTimeNs <= 0) return "?"
        if (exposureTimeNs >= 400_000_000L) {
            val s = exposureTimeNs / 1e9
            return if (s >= 10 || s == s.roundToLong().toDouble()) "${s.roundToLong()} s" else String.format(Locale.US, "%.1f s", s)
        }
        return "1/${(1e9 / exposureTimeNs).roundToLong()} s"
    }

    fun antibandingName(mode: Int): String? = when (mode) {
        CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF -> "off"
        CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ -> "50hz"
        CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ -> "60hz"
        CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO -> "auto"
        else -> null
    }

    fun antibandingMode(name: String): Int? = when (name.trim().lowercase()) {
        "off" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF
        "50hz", "50" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
        "60hz", "60" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
        "auto" -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
        else -> null
    }

    fun aeStateName(state: Int): String = when (state) {
        CameraMetadata.CONTROL_AE_STATE_INACTIVE -> "inactive"
        CameraMetadata.CONTROL_AE_STATE_SEARCHING -> "searching"
        CameraMetadata.CONTROL_AE_STATE_CONVERGED -> "converged"
        CameraMetadata.CONTROL_AE_STATE_LOCKED -> "locked"
        CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED -> "flash_required"
        CameraMetadata.CONTROL_AE_STATE_PRECAPTURE -> "precapture"
        else -> "state_$state"
    }

    fun afStateName(state: Int): String = when (state) {
        CameraMetadata.CONTROL_AF_STATE_INACTIVE -> "inactive"
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN -> "passive_scan"
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "passive_focused"
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "passive_unfocused"
        CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN -> "active_scan"
        CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> "focused_locked"
        CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "not_focused_locked"
        else -> "state_$state"
    }
}
