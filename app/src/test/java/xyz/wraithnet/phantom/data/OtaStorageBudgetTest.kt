package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OtaStorageBudgetTest {
    @Test fun fullResumeCountsOnlyRemainingDownloadAndInstallStage() {
        assertEquals(150L + 100L + 20L + OtaStorageBudget.SAFETY_RESERVE,
            OtaStorageBudget.requiredBytes(100, 50, false, 100, 10))
    }

    @Test fun deltaCountsReconstructionAndInstallationTogether() {
        assertEquals(205L + 100L + 20L + OtaStorageBudget.SAFETY_RESERVE,
            OtaStorageBudget.requiredBytes(100, 5, true, 100, 10))
    }

    @Test fun cleanupPreservesPendingAndActiveFilesWithoutTouchingOtherData() {
        val directory = Files.createTempDirectory("ota-budget").toFile()
        try {
            listOf("phantom-old.apk", "delta-old.apkdelta", "phantom-active.part",
                "phantom-pending.apk", "user-backup.json").forEach { directory.resolve(it).writeText("x") }
            OtaStorageBudget.prune(directory, setOf("phantom-active.part", "phantom-pending.apk"))
            assertEquals(setOf("phantom-active.part", "phantom-pending.apk", "user-backup.json"),
                directory.listFiles()!!.map { it.name }.toSet())
        } finally { directory.deleteRecursively() }
    }

    @Test fun extractedBudgetUsesFirstSupportedAbiAndAllDex() {
        val apk = Files.createTempFile("ota-native", ".apk").toFile()
        try {
            ZipOutputStream(apk.outputStream()).use { out ->
                mapOf("lib/arm64-v8a/libbox.so" to 20, "lib/armeabi-v7a/libbox.so" to 30,
                    "classes.dex" to 10, "classes2.dex" to 5).forEach { (name, count) ->
                    out.putNextEntry(ZipEntry(name)); out.write(ByteArray(count)); out.closeEntry()
                }
            }
            assertEquals(20L to 15L, OtaStorageBudget.extractedBytes(apk, listOf("arm64-v8a", "armeabi-v7a")))
        } finally { apk.delete() }
    }
}
