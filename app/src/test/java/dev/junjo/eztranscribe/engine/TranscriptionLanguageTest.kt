package dev.junjo.eztranscribe.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionLanguageTest {

    @Test
    fun parsesExactAndRegionalCodes() {
        assertEquals(TranscriptionLanguage.AUTO, TranscriptionLanguage.fromCode("auto"))
        assertEquals(TranscriptionLanguage.ITALIAN, TranscriptionLanguage.fromCode("it"))
        assertEquals(TranscriptionLanguage.ITALIAN, TranscriptionLanguage.fromCode("it-IT"))
        assertEquals(TranscriptionLanguage.ENGLISH, TranscriptionLanguage.fromCode("EN_us"))
        assertEquals(TranscriptionLanguage.CHINESE, TranscriptionLanguage.fromCode("  zh-CN \n"))
        assertEquals(TranscriptionLanguage.ARABIC, TranscriptionLanguage.fromCode("ar"))
    }

    @Test
    fun rejectsUnknownOrBlankCodes() {
        assertNull(TranscriptionLanguage.fromCode(null))
        assertNull(TranscriptionLanguage.fromCode(""))
        assertNull(TranscriptionLanguage.fromCode("   "))
        assertNull(TranscriptionLanguage.fromCode("xx"))
    }

    @Test
    fun coversAllFourteenCohereLanguagesPlusAuto() {
        val codes = TranscriptionLanguage.entries.map { it.code }.toSet()
        assertEquals(15, TranscriptionLanguage.entries.size)
        assertEquals(15, codes.size)
        assertTrue(TranscriptionLanguage.AUTO.isAuto)
        assertFalse(TranscriptionLanguage.ITALIAN.isAuto)
        assertEquals(TranscriptionLanguage.ITALIAN, TranscriptionLanguage.DEFAULT)
    }
}
