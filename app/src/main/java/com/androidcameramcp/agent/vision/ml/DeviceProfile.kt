package com.androidcameramcp.agent.vision.ml

/**
 * What the phone offers for on-device inference. Collected once by
 * [MlCapabilityProbe]; the tier rule here is pure so it can be unit-tested.
 */
data class DeviceProfile(
    val sdk: Int,
    val totalRamMb: Long,
    val soc: String,
    val gpuRenderer: String,
    /** OpenGL ES major*10 + minor, e.g. 32 for 3.2; 0 if unknown. */
    val glesVersion: Int,
    val openCl: Boolean,
    val playServices: Boolean,
    val cpuCores: Int,
) {
    /**
     * - HIGH: ≥ 5.5 GB RAM, GLES ≥ 3.1 and a recent mobile GPU (Adreno 6xx+, Mali-G7x+, Xclipse, Immortalis)
     *   — e.g. Snapdragon 845 / 855 phones.
     * - STANDARD: ≥ 3.5 GB RAM and GLES ≥ 3.1 (GPU delegate usable).
     * - BASIC: everything else (classical probes, OCR and barcodes only).
     */
    val tier: Tier
        get() = when {
            totalRamMb >= 5_500 && glesVersion >= 31 && strongGpu(gpuRenderer) -> Tier.HIGH
            totalRamMb >= 3_500 && glesVersion >= 31 -> Tier.STANDARD
            else -> Tier.BASIC
        }

    companion object {
        private val adreno = Regex("""Adreno\D*(\d{3})""", RegexOption.IGNORE_CASE)
        private val mali = Regex("""Mali-G(\d{2,3})""", RegexOption.IGNORE_CASE)

        fun strongGpu(renderer: String): Boolean {
            adreno.find(renderer)?.let { return it.groupValues[1].toInt() >= 600 }
            mali.find(renderer)?.let { m ->
                val n = m.groupValues[1].toInt()
                // Mali-G71/G72/G76/G77/G78 and G7xx/G6xx (G610, G710, G715, ...).
                return n in 71..79 || n >= 600
            }
            val r = renderer.lowercase()
            return "xclipse" in r || "immortalis" in r || "powervr b" in r
        }

        /** Parses "OpenGL ES 3.2 V@..." -> 32. */
        fun parseGles(version: String): Int {
            val m = Regex("""OpenGL ES (\d+)\.(\d+)""").find(version) ?: return 0
            return m.groupValues[1].toInt() * 10 + m.groupValues[2].toInt()
        }
    }
}
