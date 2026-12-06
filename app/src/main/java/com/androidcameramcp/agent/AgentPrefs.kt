package com.androidcameramcp.agent

import android.content.Context
import android.content.SharedPreferences
import com.androidcameramcp.agent.agent.CameraIdlePolicy
import com.androidcameramcp.agent.service.CameraAgentService

/**
 * Shared preferences helper for gateway settings and AI operation history config.
 */
object AgentPrefs {
    private const val PREFS_NAME = "agent"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"
    private const val KEY_HISTORY_ENABLED = "history_enabled"
    private const val KEY_HISTORY_MAX_ENTRIES = "history_max_entries"
    private const val KEY_HISTORY_SAVE_PREVIEW = "history_save_preview_images"
    const val KEY_CAMERA_IDLE_CLOSE_S = "camera_idle_close_s"

    /** Choices offered in Settings for closing the idle camera, in seconds (0 = never). */
    val CAMERA_IDLE_CLOSE_CHOICES = listOf(30, 60, 300, 0)

    const val DEFAULT_HISTORY_MAX_ENTRIES = 200
    const val MIN_HISTORY_MAX_ENTRIES = 10
    const val MAX_HISTORY_MAX_ENTRIES = 2000

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getHost(context: Context): String =
        prefs(context).getString(KEY_HOST, null)?.trim().orEmpty()

    fun getPort(context: Context): Int {
        val p = prefs(context)
        return try {
            p.getInt(KEY_PORT, CameraAgentService.DEFAULT_PORT)
        } catch (_: ClassCastException) {
            p.getString(KEY_PORT, null)?.toIntOrNull() ?: CameraAgentService.DEFAULT_PORT
        }
    }

    fun setGateway(context: Context, host: String, port: Int) {
        prefs(context).edit()
            .putString(KEY_HOST, host.trim())
            .putInt(KEY_PORT, port)
            .apply()
    }

    fun isHistoryEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HISTORY_ENABLED, true)

    fun setHistoryEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HISTORY_ENABLED, enabled).apply()
    }

    fun getHistoryMaxEntries(context: Context): Int =
        prefs(context)
            .getInt(KEY_HISTORY_MAX_ENTRIES, DEFAULT_HISTORY_MAX_ENTRIES)
            .coerceIn(MIN_HISTORY_MAX_ENTRIES, MAX_HISTORY_MAX_ENTRIES)

    fun setHistoryMaxEntries(context: Context, maxEntries: Int): Int {
        val clamped = maxEntries.coerceIn(MIN_HISTORY_MAX_ENTRIES, MAX_HISTORY_MAX_ENTRIES)
        prefs(context).edit().putInt(KEY_HISTORY_MAX_ENTRIES, clamped).apply()
        return clamped
    }

    fun isSavePreviewImages(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HISTORY_SAVE_PREVIEW, true)

    fun setSavePreviewImages(context: Context, save: Boolean) {
        prefs(context).edit().putBoolean(KEY_HISTORY_SAVE_PREVIEW, save).apply()
    }

    /** Seconds without a camera command before the camera closes; 0 = keep it open. */
    fun getCameraIdleCloseSec(context: Context): Int =
        prefs(context).getInt(KEY_CAMERA_IDLE_CLOSE_S, CameraIdlePolicy.DEFAULT_IDLE_CLOSE_S).coerceAtLeast(0)

    fun setCameraIdleCloseSec(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_CAMERA_IDLE_CLOSE_S, seconds.coerceAtLeast(0)).apply()
    }
}
