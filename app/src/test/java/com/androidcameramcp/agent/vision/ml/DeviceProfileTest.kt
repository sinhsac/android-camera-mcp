package com.androidcameramcp.agent.vision.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {

    private fun profile(ram: Long, gpu: String, gles: Int = 32) =
        DeviceProfile(sdk = 35, totalRamMb = ram, soc = "x", gpuRenderer = gpu, glesVersion = gles,
            openCl = true, playServices = false, cpuCores = 8)

    @Test
    fun snapdragon845And855AreHigh() {
        assertEquals(Tier.HIGH, profile(7_600, "Adreno (TM) 630").tier) // POCO F1
        assertEquals(Tier.HIGH, profile(5_800, "Adreno (TM) 640").tier) // LG G8X
    }

    @Test
    fun weakerPhonesFallBack() {
        assertEquals(Tier.STANDARD, profile(3_800, "Adreno (TM) 506").tier)
        assertEquals(Tier.STANDARD, profile(7_600, "Adreno (TM) 512").tier)
        assertEquals(Tier.BASIC, profile(2_900, "Adreno (TM) 630").tier)
        assertEquals(Tier.BASIC, profile(7_600, "Adreno (TM) 630", gles = 30).tier)
    }

    @Test
    fun gpuNames() {
        assertTrue(DeviceProfile.strongGpu("Mali-G76 MC4"))
        assertTrue(DeviceProfile.strongGpu("Mali-G710 MC10"))
        assertFalse(DeviceProfile.strongGpu("Mali-G52 MC2"))
        assertTrue(DeviceProfile.strongGpu("Samsung Xclipse 920"))
        assertFalse(DeviceProfile.strongGpu("PowerVR Rogue GE8320"))
    }

    @Test
    fun parsesGlesVersion() {
        assertEquals(32, DeviceProfile.parseGles("OpenGL ES 3.2 V@415.0 (GIT@663be55, I724753c5e3, 1573037262) (Date:11/06/19)"))
        assertEquals(20, DeviceProfile.parseGles("OpenGL ES 2.0"))
        assertEquals(0, DeviceProfile.parseGles("garbage"))
    }

    @Test
    fun catalogIsConsistent() {
        val ids = ModelCatalog.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (m in ModelCatalog.ALL) {
            assertTrue(m.url.startsWith("https://storage.googleapis.com/mediapipe-models/"))
            assertTrue("pinned version, not latest: ${m.url}", "/latest/" !in m.url)
            assertTrue(m.url.endsWith("/" + m.fileName))
            assertEquals(64, m.sha256.length)
            assertTrue(m.sizeBytes > 100_000)
        }
        assertNotNull(ModelCatalog.byId(" Gestures "))
        assertEquals(listOf("faces"), ModelCatalog.recommended(Tier.BASIC).map { it.id })
        assertEquals(4, ModelCatalog.recommended(Tier.HIGH).size)
    }
}
