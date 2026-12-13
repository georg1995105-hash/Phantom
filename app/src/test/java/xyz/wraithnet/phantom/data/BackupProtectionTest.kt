package xyz.wraithnet.phantom.data

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class BackupProtectionTest {
    private val password = "пароль для переноса".toCharArray()

    @Test fun authenticatesPasswordCiphertextPositionAndArchive() {
        val first = BackupProtection(password)
        val second = BackupProtection(password)
        assertFalse(first.salt.contentEquals(second.salt))
        val bytes = "private".toByteArray()
        val sealed = first.seal(1, bytes)
        assertArrayEquals(bytes, first.open(1, sealed))
        assertThrows(BackupPasswordRequired::class.java) { second.open(1, sealed) }
        assertThrows(BackupPasswordRequired::class.java) { first.open(2, sealed) }
        sealed[0] = (sealed[0].toInt() xor 1).toByte()
        assertThrows(BackupPasswordRequired::class.java) { first.open(1, sealed) }
        assertThrows(IllegalArgumentException::class.java) { BackupProtection("short".toCharArray()) }
    }

    @Test fun noSilentDowngradeToOldFilesAndNoPlaintextRecords() {
        val cipher = BackupProtection(password)
        val zip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { output ->
                output.setLevel(0)
                output.putNextEntry(ZipEntry("manifest.p1"))
                output.write(cipher.salt)
                output.write(cipher.seal(0, """{"format":"phantom-backup-archive","version":1,"backupVersion":2,"count":1,"settings":{}}""".toByteArray()))
                output.closeEntry()
                output.putNextEntry(ZipEntry("subscriptions/0.p1"))
                output.write(cipher.seal(1, """{"id":"a","title":"A","source":"https://example.org/private","servers":[{"id":"b","name":"B","scheme":"vless","raw":"test"}]}""".toByteArray()))
                output.closeEntry()
            }
        }.toByteArray()
        assertFalse(zip.toString(Charsets.ISO_8859_1).contains("example.org/private"))
        val candidates = listOf(
            TvBackupFiles.Candidate("new.zip", 2) { zip.inputStream() },
            TvBackupFiles.Candidate("older.json", 1) {
                """{"format":"phantom-backup","version":1,"settings":{},"subscriptions":[]}""".byteInputStream()
            },
        )
        val prompt = assertThrows(BackupPasswordRequired::class.java) { TvBackupFiles.newest(candidates) }
        assertFalse(prompt.retry)
        assertTrue(prompt.hasOlder)
        assertEquals(candidates.first(), prompt.candidate)
        val broken = TvBackupFiles.Candidate("truncated.zip", 3) { zip.copyOf(48).inputStream() }
        var triedAnother = false
        val untouched = TvBackupFiles.Candidate("other.zip", 1) { triedAnother = true; zip.inputStream() }
        assertThrows(Exception::class.java) { TvBackupFiles.newest(listOf(broken, untouched), password) }
        assertFalse(triedAnother)
        assertTrue(assertThrows(BackupPasswordRequired::class.java) {
            TvBackupFiles.newest(candidates, "wrong passphrase".toCharArray())
        }.retry)
        val newest = TvBackupFiles.newest(candidates, password)
        assertEquals(1, newest.snapshot.count)
        assertTrue(newest.hasOlder)
        val older = TvBackupFiles.newest(candidates, after = newest.source)
        assertEquals("older.json", older.source)
        assertFalse(older.hasOlder)
    }
}
