package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EmbeddedRoutingAssetsTest {
    private fun apk(directory: File, name: String, marker: Int): File = File(directory, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for (asset in listOf("geoip.dat", "geosite.dat")) {
                zip.putNextEntry(ZipEntry("assets/$asset"))
                zip.write(ByteArray(4096) { marker.toByte() })
                zip.closeEntry()
            }
        }
    }

    @Test fun upgradeUsesNewEmbeddedBasesAndLeavesOldReaderIntact() {
        val temp = kotlin.io.path.createTempDirectory("routing-assets").toFile()
        try {
            val root = File(temp, "runtime")
            val first = EmbeddedRoutingAssets.prepare(apk(temp, "old.apk", 12), root, 74)
            File(first, "geoip.dat").inputStream().use { oldReader ->
                val second = EmbeddedRoutingAssets.prepare(apk(temp, "new.apk", 34), root, 75)
                assertNotEquals(first, second)
                assertEquals(34, File(second, "geoip.dat").readBytes().first().toInt())
                assertEquals(12, oldReader.read())
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun aCorruptLargeRuntimeFileIsReplacedEvenWhenItsLengthMatches() {
        val temp = kotlin.io.path.createTempDirectory("routing-assets-corrupt").toFile()
        try {
            val archive = apk(temp, "source.apk", 56)
            val root = File(temp, "runtime")
            val directory = EmbeddedRoutingAssets.prepare(archive, root, 75)
            val target = File(directory, "geoip.dat")
            target.writeBytes(ByteArray(4096) { 99 })
            EmbeddedRoutingAssets.prepare(archive, root, 75)
            assertArrayEquals(ByteArray(4096) { 56 }, target.readBytes())
            val changed = target.lastModified()
            Thread.sleep(10)
            EmbeddedRoutingAssets.prepare(archive, root, 75)
            assertEquals("A healthy runtime base must not be rewritten", changed, target.lastModified())
        } finally { temp.deleteRecursively() }
    }
}
