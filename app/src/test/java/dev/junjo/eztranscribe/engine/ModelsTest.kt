package dev.junjo.eztranscribe.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ModelsTest {

    private val sha256Pattern = Regex("^[0-9a-f]{64}$")

    @Test
    fun allModelsHaveValidMetadataAndUniqueFilenames() {
        val names = Models.ALL.map { it.fileName }
        assertEquals(names.size, names.toSet().size)
        for (model in Models.ALL) {
            assertTrue("${model.fileName} must have positive size", model.bytes > 0L)
            assertTrue("${model.fileName} must use HTTPS", model.url.startsWith("https://"))
            assertTrue("${model.fileName} SHA-256 must be 64 lowercase hex chars", sha256Pattern.matches(model.sha256))
        }
    }

    @Test
    fun cohere2ModelsAreTheOnlyActiveModels() {
        assertEquals(listOf(Models.COHERE2_NANO_Q8, Models.COHERE2_2B_Q8), Models.ALL)
        assertEquals(Models.COHERE2_2B_Q8, Models.other(Models.COHERE2_NANO_Q8))
        assertEquals(Models.COHERE2_NANO_Q8, Models.other(Models.COHERE2_2B_Q8))
        assertTrue("2B model must exceed 2 GiB", Models.COHERE2_2B_Q8.bytes > Int.MAX_VALUE.toLong())
    }

    @Test
    fun removeUnusedDeletesLegacyWhisperAndInactiveModel() {
        val dir = Files.createTempDirectory("sbobina-models").toFile()
        try {
            val store = ModelStore(dir)
            val legacyWhisper = File(dir, "ggml-large-v3-turbo-q8_0.bin").apply { writeBytes(ByteArray(128)) }
            val legacyVad = File(dir, "ggml-silero-v6.2.0.bin").apply { writeBytes(ByteArray(64)) }
            val nano = File(dir, Models.COHERE2_NANO_Q8.fileName).apply { writeBytes(ByteArray(32)) }
            val nanoVerified = File(dir, Models.COHERE2_NANO_Q8.fileName + ".verified").apply { writeText("ok") }
            val big = File(dir, Models.COHERE2_2B_Q8.fileName).apply { writeBytes(ByteArray(256)) }
            val bigPart = File(dir, Models.COHERE2_2B_Q8.fileName + ".part").apply { writeBytes(ByteArray(16)) }

            val freedLegacy = store.removeUnused(Models.ALL)
            assertEquals(192L, freedLegacy)
            assertFalse(legacyWhisper.exists())
            assertFalse(legacyVad.exists())
            assertTrue(nano.exists())
            assertTrue(big.exists())

            val freedSwap = store.delete(Models.COHERE2_2B_Q8)
            assertEquals(272L, freedSwap)
            assertFalse(big.exists())
            assertFalse(bigPart.exists())
            assertTrue(nano.exists())
            assertTrue(nanoVerified.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
