package xyz.wraithnet.phantom.data

import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import okhttp3.Response

/** Byte transport only. The caller still verifies the final SHA/package/version/certificate. */
internal object OtaDownloadResponse {
    fun headers(offset: Long): Map<String, String> = buildMap {
        require(offset >= 0)
        put("User-Agent", "PhantomVPN-Android")
        put("Accept-Encoding", "identity")
        if (offset > 0) put("Range", "bytes=$offset-")
    }

    fun write(response: Response, target: File, offset: Long, expectedSize: Long,
        ensureActive: () -> Unit, onChunk: (bytes: Int, totalWritten: Long) -> Unit): Long {
        require(expectedSize > 0 && offset in 0 until expectedSize)
        require(target.length() == offset) { "Сохранённая часть загрузки изменилась" }
        val partial = response.code == 206
        require(response.code == 200 || (partial && offset > 0 &&
            PhantomUpdates.validContentRange(response.header("Content-Range"), offset, expectedSize))) {
            "CDN вернул неверный диапазон загрузки"
        }
        val expectedBodyBytes = if (partial) {
            val range = response.header("Content-Range")!!.substringAfter(' ').substringBefore('/')
            range.substringAfter('-').toLong() - offset + 1
        } else expectedSize
        val body = response.body ?: error("Сервер вернул пустой файл обновления")
        require(body.contentLength() < 0 || body.contentLength() == expectedBodyBytes) {
            "Длина ответа не совпадает с диапазоном загрузки"
        }
        ensureActive()
        var count = if (partial) offset else 0L
        var received = 0L
        // A server ignoring Range returns 200: replace, never append that body.
        FileOutputStream(target, partial).use { output ->
            body.byteStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (size == 0) continue
                    received += size
                    count += size
                    require(count <= expectedSize && received <= expectedBodyBytes) {
                        "Размер ответа превышает ожидаемый"
                    }
                    output.write(buffer, 0, size)
                    onChunk(size, count)
                }
            }
            output.fd.sync()
        }
        if (received != expectedBodyBytes) throw EOFException("Загрузка прервана; сохранённая часть будет продолжена")
        return received
    }
}
