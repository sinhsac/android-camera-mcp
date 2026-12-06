package com.androidcameramcp.agent.vision.ml

import android.content.Context
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Model files and the user's AI settings (enabled models, chosen backend,
 * benchmark results).
 *
 * Files live in the app's private `files/models/`. For phones without
 * internet a model can be side-loaded with
 * `adb push <file> /sdcard/Android/data/<package>/files/models/`; it is
 * imported (after the SHA-256 check) the first time it is needed.
 */
class ModelStore(private val context: Context) {
    private val tag = "ModelStore"
    private val dir = File(context.filesDir, "models").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("ml", Context.MODE_PRIVATE)

    val sideloadDir: File? get() = context.getExternalFilesDir("models")

    init {
        // Files no catalog entry uses any more (a model replaced by a newer
        // file name) or downloads cut off when the app last stopped.
        val known = ModelCatalog.ALL.map { it.fileName }.toSet()
        try {
            dir.listFiles()?.filter { it.isFile && it.name !in known }?.forEach { stale ->
                TraceLog.i(tag, "Removing unused model file ${stale.name} (${stale.length()} bytes)")
                stale.delete()
            }
        } catch (t: Throwable) {
            TraceLog.w(tag, "Could not clean the models folder", t)
        }
    }

    fun file(spec: ModelSpec) = File(dir, spec.fileName)

    /** ready | missing. A file is only "ready" after its SHA-256 matched once (recorded in prefs). */
    fun state(spec: ModelSpec): String {
        val f = file(spec)
        if (f.isFile && f.length() == spec.sizeBytes && prefs.getString("sha_${spec.id}", null) == spec.sha256) {
            return "ready"
        }
        return if (importSideloaded(spec)) "ready" else "missing"
    }

    fun isReady(spec: ModelSpec) = state(spec) == "ready"

    private fun importSideloaded(spec: ModelSpec): Boolean {
        val src = sideloadDir?.let { File(it, spec.fileName) } ?: return false
        if (!src.isFile || src.length() != spec.sizeBytes) return false
        if (sha256(src) != spec.sha256) {
            TraceLog.w(tag, "Side-loaded ${src.name} has the wrong SHA-256; ignored")
            return false
        }
        src.copyTo(file(spec), overwrite = true)
        prefs.edit().putString("sha_${spec.id}", spec.sha256).apply()
        TraceLog.i(tag, "Imported side-loaded model ${spec.id}")
        return true
    }

    /** Download over HTTPS, verify SHA-256 and size, then move into place. */
    suspend fun download(spec: ModelSpec): File = withContext(Dispatchers.IO) {
        val part = File(dir, spec.fileName + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = (URL(spec.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode} for ${spec.url}")
            var total = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        total += n
                        if (total > spec.sizeBytes) throw IllegalStateException("download larger than expected")
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (total != spec.sizeBytes || sha != spec.sha256) {
                throw IllegalStateException("checksum mismatch for ${spec.fileName} (got $total bytes, sha $sha)")
            }
            val target = file(spec)
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            prefs.edit().putString("sha_${spec.id}", spec.sha256).apply()
            TraceLog.i(tag, "Downloaded model ${spec.id} ($total bytes)")
            target
        } finally {
            conn.disconnect()
            if (part.exists()) part.delete()
        }
    }

    fun delete(spec: ModelSpec) {
        file(spec).delete()
        prefs.edit().remove("sha_${spec.id}").remove("enabled_${spec.id}").remove("bench_${spec.id}").apply()
    }

    fun isEnabled(spec: ModelSpec) = prefs.getBoolean("enabled_${spec.id}", false)

    fun setEnabled(spec: ModelSpec, enabled: Boolean) {
        prefs.edit().putBoolean("enabled_${spec.id}", enabled).apply()
    }

    /** Last benchmark: {"backend": "gpu", "p50_ms": 18.5, "results": {...}} or null. */
    fun benchmark(spec: ModelSpec): JSONObject? =
        prefs.getString("bench_${spec.id}", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun saveBenchmark(spec: ModelSpec, result: JSONObject) {
        prefs.edit().putString("bench_${spec.id}", result.toString()).apply()
    }

    var alwaysBlurFaces: Boolean
        get() = prefs.getBoolean("always_blur_faces", false)
        set(value) = prefs.edit().putBoolean("always_blur_faces", value).apply()

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
