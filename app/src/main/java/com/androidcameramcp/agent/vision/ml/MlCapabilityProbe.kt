package com.androidcameramcp.agent.vision.ml

import android.app.ActivityManager
import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import com.androidcameramcp.agent.log.TraceLog
import java.io.File

/** Reads what the phone offers for on-device models (RAM, SoC, GPU, OpenCL, Play Services). Cached. */
object MlCapabilityProbe {
    private const val TAG = "MlProbe"
    @Volatile private var cached: DeviceProfile? = null

    fun profile(context: Context): DeviceProfile = cached ?: synchronized(this) {
        cached ?: probe(context.applicationContext).also {
            cached = it
            TraceLog.i(TAG, "Device ${it.soc}, ${it.totalRamMb} MB, GPU ${it.gpuRenderer}, GLES ${it.glesVersion}, tier ${it.tier.label}")
        }
    }

    private fun probe(context: Context): DeviceProfile {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
        } else {
            Build.HARDWARE
        }
        val (renderer, version) = glInfo()
        val openCl = listOf(
            "/vendor/lib64/libOpenCL.so",
            "/system/vendor/lib64/libOpenCL.so",
            "/system/lib64/libOpenCL.so",
        ).any { File(it).exists() }
        val gms = try {
            context.packageManager.getPackageInfo("com.google.android.gms", 0)
            true
        } catch (_: Exception) {
            false
        }
        return DeviceProfile(
            sdk = Build.VERSION.SDK_INT,
            totalRamMb = mem.totalMem / (1024 * 1024),
            soc = soc,
            gpuRenderer = renderer,
            glesVersion = DeviceProfile.parseGles(version),
            openCl = openCl,
            playServices = gms,
            cpuCores = Runtime.getRuntime().availableProcessors(),
        )
    }

    /** GL_RENDERER / GL_VERSION from a throw-away off-screen GLES context. */
    private fun glInfo(): Pair<String, String> {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return "unknown" to ""
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return "unknown" to ""
        try {
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            var es = 3
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
                attribs[1] = EGL14.EGL_OPENGL_ES2_BIT
                es = 2
                if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
                    return "unknown" to ""
                }
            }
            val ctx = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, es, EGL14.EGL_NONE), 0,
            )
            val surface = EGL14.eglCreatePbufferSurface(
                display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
            )
            try {
                EGL14.eglMakeCurrent(display, surface, surface, ctx)
                return (GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown") to (GLES20.glGetString(GLES20.GL_VERSION) ?: "")
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, ctx)
            }
        } catch (t: Throwable) {
            TraceLog.w(TAG, "GL probe failed", t)
            return "unknown" to ""
        } finally {
            EGL14.eglTerminate(display)
        }
    }
}
