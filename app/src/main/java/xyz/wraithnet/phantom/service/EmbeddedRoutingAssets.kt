package xyz.wraithnet.phantom.service

import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Each installed APK owns an immutable asset directory; no running native reader is overwritten. */
internal object EmbeddedRoutingAssets {
    fun prepare(apk: File, root: File, version: Int): File {
        val directory = File(root, version.toString())
        check(directory.isDirectory || directory.mkdirs()) { "Не удалось подготовить базы маршрутизации" }
        ZipFile(apk).use { zip ->
            for (name in listOf("geoip.dat", "geosite.dat")) {
                val entry = requireNotNull(zip.getEntry("assets/$name")) { "В APK отсутствует $name" }
                require(entry.size > 0 && entry.crc >= 0) { "Некорректная база $name в APK" }
                val target = File(directory, name)
                fun matches(file: File): Boolean {
                    if (!file.isFile || file.length() != entry.size) return false
                    val crc = CRC32()
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            crc.update(buffer, 0, count)
                        }
                    }
                    return crc.value == entry.crc
                }
                if (matches(target)) continue
                val temp = File.createTempFile(name, ".tmp", directory)
                try {
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(temp).use { output -> input.copyTo(output); output.fd.sync() }
                    }
                    check(matches(temp)) { "Ошибка копирования $name" }
                    check(temp.renameTo(target)) { "Не удалось подготовить $name" }
                } finally {
                    temp.delete()
                }
            }
        }
        return directory
    }
}
