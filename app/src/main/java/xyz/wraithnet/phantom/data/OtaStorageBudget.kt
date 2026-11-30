package xyz.wraithnet.phantom.data

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Estimates simultaneous files, not just download bytes. Android still makes the final allocation. */
internal object OtaStorageBudget {
    const val SAFETY_RESERVE = 32L * 1024 * 1024

    class InsufficientSpace(val required: Long, val available: Long) : IOException(
        "Недостаточно места для обновления. Нужно ещё примерно " +
            "${((required - available).coerceAtLeast(0L) + 1048575L) / 1048576L} МБ. " +
            "Освободите место и повторите — скачанные данные сохранятся."
    )

    fun requiredBytes(targetBytes: Long, remainingDownload: Long,
        reconstruct: Boolean, nativeBytes: Long, dexBytes: Long): Long {
        require(targetBytes > 0 && remainingDownload >= 0 && nativeBytes >= 0 && dexBytes >= 0)
        // The target APK coexists with the PackageInstaller stage. Delta also
        // keeps its small patch while reconstructing; old installed bytes are
        // already excluded from usableSpace and must not be counted twice.
        return Math.addExact(remainingDownload, Math.addExact(
            if (reconstruct) Math.multiplyExact(targetBytes, 2L) else targetBytes,
            Math.addExact(nativeBytes, Math.addExact(Math.multiplyExact(dexBytes, 2L), SAFETY_RESERVE))))
    }

    fun requireAvailable(directory: File, required: Long) {
        val available = directory.usableSpace
        if (available < required) throw InsufficientSpace(required, available)
    }

    /** Only the ABI Android can select is extracted; never sum all four ABIs as RAM/disk use. */
    fun extractedBytes(apk: File, supportedAbis: List<String>): Pair<Long, Long> =
        ZipFile(apk).use { zip ->
            val entries = zip.entries().asSequence().toList()
            val selected = supportedAbis.firstOrNull { abi ->
                entries.any { it.name.startsWith("lib/$abi/") && it.name.endsWith(".so") }
            }
            val native = entries.filter {
                selected != null && it.name.startsWith("lib/$selected/") && it.name.endsWith(".so")
            }.sumOf { it.size.coerceAtLeast(0L) }
            val dex = entries.filter { Regex("classes(?:[0-9]+)?\\.dex").matches(it.name) }
                .sumOf { it.size.coerceAtLeast(0L) }
            native to dex
        }

    /** Call under the download lock; preserve active/resumable and pending-install files. */
    fun prune(directory: File, protectedNames: Set<String>) {
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in protectedNames &&
                (file.name.startsWith("phantom-") || file.name.startsWith("delta-")) &&
                listOf(".apk", ".part", ".apkdelta", ".rebuild").any(file.name::endsWith)) {
                file.delete()
            }
        }
    }
}
