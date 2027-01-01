package dev.lacia.app.peripheral

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The archive exists so an over-suppressed recording can be recovered, and it is
 * bounded so that promise cannot fill the phone. Both halves are tested: what it
 * keeps, and what it drops when the cap is reached.
 */
class RawArchiveTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun archive(): RawArchive = RawArchive(File(folder.root, "raw"))

    private fun source(bytes: Int): File =
        folder.newFile("src-${System.nanoTime()}.wav").apply { writeBytes(ByteArray(bytes)) }

    @Test
    fun keepsTheRawCopyUnderTheDeviceName() {
        val archive = archive()
        val raw = source(64)
        assertTrue(archive.keep(raw, "44:BD:8D:78:19:92", 8))
        val kept = archive.file("44:BD:8D:78:19:92", 8)
        assertTrue(kept.isFile)
        assertEquals("r00000008.wav", kept.name)
        assertEquals("44_BD_8D_78_19_92", kept.parentFile?.name)
        assertEquals(64L, kept.length())
    }

    @Test
    fun deletingOneRecordingLeavesTheRest() {
        val archive = archive()
        archive.keep(source(64), "AA:BB", 1)
        archive.keep(source(64), "AA:BB", 2)
        archive.delete("AA:BB", 2)
        assertFalse(archive.file("AA:BB", 2).exists())
        assertTrue(archive.file("AA:BB", 1).isFile)
    }

    @Test
    fun oldestCopiesGoFirstWhenTheCapIsReached() {
        val archive = archive()
        val address = "AA:BB"
        for (id in 1L..4L) {
            val raw = source(100)
            archive.keep(raw, address, id)
            // Distinct mtimes so "oldest" is unambiguous.
            archive.file(address, id).setLastModified(1_700_000_000_000L + id * 1_000L)
        }
        // 4 x 100 bytes against a 250-byte cap: two oldest go, the newest two stay.
        val deleted = archive.prune(capBytes = 250)
        assertEquals(2, deleted)
        assertFalse(archive.file(address, 1).exists())
        assertFalse(archive.file(address, 2).exists())
        assertTrue(archive.file(address, 3).isFile)
        assertTrue(archive.file(address, 4).isFile)
        assertTrue(archive.sizeBytes() <= 250)
    }
}
