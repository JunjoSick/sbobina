package dev.junjo.eztranscribe.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun cohere2ModelsAreRegisteredInAll() {
        assertTrue(Models.COHERE2_NANO_Q8 in Models.ALL)
        assertTrue(Models.COHERE2_2B_Q8 in Models.ALL)
        assertTrue("2B model must exceed 2 GiB", Models.COHERE2_2B_Q8.bytes > Int.MAX_VALUE.toLong())
    }
}
