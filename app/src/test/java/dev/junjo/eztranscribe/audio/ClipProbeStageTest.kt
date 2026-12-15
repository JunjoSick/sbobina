package dev.junjo.eztranscribe.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

class ClipProbeStageTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `staging copies full stream and captures header prefix`() {
        val payload = ByteArray(20_000) { i -> (i and 0xFF).toByte() }
        "OggS".toByteArray().copyInto(payload, destinationOffset = 0)
        "OpusHead".toByteArray().copyInto(payload, destinationOffset = 28)

        val dest = File(tempDir.root, "session-a/clip.bin")
        val outcome = ClipProbe.stageStream(ByteArrayInputStream(payload), dest)

        assertTrue(outcome is ClipProbe.StageOutcome.Staged)
        val staged = outcome as ClipProbe.StageOutcome.Staged
        assertEquals(payload.size.toLong(), staged.sizeBytes)
        assertEquals(ContainerSniffer.HEADER_BYTES, staged.header.size)
        assertEquals(AudioContainer.OGG_OPUS, ContainerSniffer.sniff(staged.header))
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test
    fun `empty stream reports empty error and leaves no file behind`() {
        val dest = File(tempDir.root, "session-a/empty.bin")
        val outcome = ClipProbe.stageStream(ByteArrayInputStream(ByteArray(0)), dest)

        assertEquals(ClipProbe.StageOutcome.SourceFailed("the file is empty"), outcome)
        assertFalse(dest.exists())
    }

    @Test
    fun `source read error removes partial cache file and preserves error`() {
        val failing = object : InputStream() {
            private var emitted = false
            override fun read(): Int = throw IOException("permission revoked")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!emitted) {
                    emitted = true
                    b[off] = 1
                    return 1
                }
                throw IOException("permission revoked")
            }
        }
        val dest = File(tempDir.root, "session-a/partial.bin")
        val outcome = ClipProbe.stageStream(failing, dest)

        assertEquals(ClipProbe.StageOutcome.SourceFailed("IOException: permission revoked"), outcome)
        assertFalse(dest.exists())
    }

    @Test
    fun `unwritable cache destination falls back with CacheFailed`() {
        val blocker = tempDir.newFile("not-a-directory")
        val dest = File(blocker, "clip.bin")
        val outcome = ClipProbe.stageStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), dest)

        assertEquals(ClipProbe.StageOutcome.CacheFailed, outcome)
    }

    @Test
    fun `pruneOtherSessions clears old sessions without touching current session`() {
        val sharedDir = tempDir.newFolder("shared")
        val oldDir = File(sharedDir, "old-session").apply { mkdirs() }
        val oldFile = File(oldDir, "note.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val strayFile = File(sharedDir, "stray.bin").apply { writeBytes(byteArrayOf(4)) }
        val currentDir = File(sharedDir, "current-session").apply { mkdirs() }
        val currentFile = File(currentDir, "live.bin").apply { writeBytes(byteArrayOf(5, 6)) }

        ClipProbe.pruneOtherSessions(sharedDir, keepSessionName = "current-session")

        assertFalse(oldDir.exists())
        assertFalse(oldFile.exists())
        assertFalse(strayFile.exists())
        assertTrue(currentDir.exists())
        assertTrue(currentFile.exists())
        assertArrayEquals(byteArrayOf(5, 6), currentFile.readBytes())
    }
}
