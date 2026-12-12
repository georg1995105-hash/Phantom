package xyz.wraithnet.phantom.data

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class TvBackupFilesTest {
    private val zip = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { output ->
            fun entry(name: String, text: String) {
                output.putNextEntry(ZipEntry(name))
                output.write(text.toByteArray())
                output.closeEntry()
            }
            entry("manifest.json", """{"format":"phantom-backup-archive","version":1,"backupVersion":2,"count":1,"settings":{}}""")
            entry("subscriptions/0.json", """{"id":"a","title":"A","source":"","servers":[{"id":"b","name":"B","scheme":"vless","raw":"test"}]}""")
        }
    }.toByteArray()

    private val settingsOnly = """{"format":"phantom-backup","version":1,"settings":{},"subscriptions":[]}"""

    @Test fun verificationReadsActualBytesIncludingZipEnd() {
        val hash = MessageDigest.getInstance("SHA-256").digest(zip)
        assertEquals(1, TvBackupFiles.verify(zip.inputStream(), hash))
        for (invalid in listOf(zip.copyOf(zip.size - 1), zip + 0.toByte(), zip.copyOf(8))) {
            assertThrows(Exception::class.java) { TvBackupFiles.verify(invalid.inputStream(), hash) }
        }
        val invalid = "invalid".toByteArray()
        assertThrows(Exception::class.java) {
            TvBackupFiles.verify(invalid.inputStream(), MessageDigest.getInstance("SHA-256").digest(invalid))
        }
    }

    @Test fun olderIntactCopyIsOfferedBeforeEmptyOrUnreadableFiles() {
        val result = TvBackupFiles.newest(listOf(
            TvBackupFiles.Candidate("settings.json", 3) { settingsOnly.byteInputStream() },
            TvBackupFiles.Candidate("older.zip", 1) { zip.inputStream() },
            TvBackupFiles.Candidate("denied.zip", 5) { throw SecurityException() },
            TvBackupFiles.Candidate("recent.zip", 2) { zip.inputStream() },
            TvBackupFiles.Candidate("bad.zip", 4) { "bad".byteInputStream() },
        ))
        assertTrue(result.skipped)
        assertEquals("recent.zip", result.source)
        assertEquals(1, result.snapshot.count)
        assertEquals(1, result.snapshot.serverCount)
    }

    @Test fun settingsOnlyLegacyCopyStillAvailableAndCancelIsNotSwallowed() {
        val settings = TvBackupFiles.Candidate("settings.json", 1) { settingsOnly.byteInputStream() }
        val result = TvBackupFiles.newest(listOf(settings))
        assertEquals(0, result.snapshot.count)
        assertFalse(result.skipped)
        assertThrows(CancellationException::class.java) {
            TvBackupFiles.newest(listOf(settings, TvBackupFiles.Candidate("cancel", 2) { throw CancellationException() }))
        }
        assertThrows(IllegalStateException::class.java) {
            TvBackupFiles.newest(listOf(TvBackupFiles.Candidate("missing.zip", 1) { null }))
        }
    }

    @Test fun providerRenameAndDifferentDirectoryAreDisplayedAsPublished() {
        assertEquals("Загрузки/Phantom/phantom-backup (1).zip",
            TvBackupFiles.path("Download/Phantom/", "phantom-backup (1).zip"))
        assertEquals("Documents/copy.zip", TvBackupFiles.path("Documents/", "copy.zip"))
        assertEquals("copy.zip", TvBackupFiles.path(null, "copy.zip"))
    }
}
