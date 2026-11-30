package xyz.wraithnet.phantom.data

import android.content.Context
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** One independently readable JSON record per entry; no extraction to filesystem. */
internal object PhantomBackupArchive {
    private const val FORMAT = "phantom-backup-archive"
    private const val MANIFEST = "manifest.json"
    private const val MAX_ARCHIVE_BYTES = 128L * 1024 * 1024
    private const val MAX_RECORDS = 20_000

    internal class Budget(records: Int) {
        private var bytes = 0L
        init { require(records in 0..MAX_RECORDS) { "Слишком большая коллекция для одного архива" } }
        fun add(entryBytes: Long) {
            require(entryBytes in 0..PhantomBackup.MAX_SIZE.toLong() &&
                entryBytes <= MAX_ARCHIVE_BYTES - bytes) {
                "Архив превышает безопасный размер восстановления"
            }
            bytes += entryBytes
        }
    }

    private fun manifest(count: Int, settings: JSONObject, device: String?) =
        JSONObject().put("format", FORMAT).put("version", 1)
            .put("backupVersion", 2).put("count", count).put("settings", settings)
            .apply { device?.let { put("deviceId", it) } }

    /** A merge must remain exportable before replacing any confirmed local data. */
    internal fun requireExportable(records: JSONArray, settings: JSONObject, device: String?) {
        val budget = Budget(records.length())
        budget.add(Utf8Size.of(manifest(records.length(), settings, device).toString()))
        for (index in 0 until records.length()) {
            budget.add(Utf8Size.of(records.getJSONObject(index).toString()))
        }
    }

    fun write(context: Context, output: OutputStream) {
        val store = SubscriptionStore(context)
        val (records, device) = store.backupRecords()
        val settings = PhantomBackup.captureSettings(context)
        PhantomBackup.verifySettings(settings)
        // Legacy records beyond the normal collection quota are exported as
        // separate entries; exports no longer have the old 200/5000 ceiling.
        val manifest = manifest(records.size, settings, device)
        val budget = Budget(records.size)
        val borrowed = object : OutputStream() {
            override fun write(value: Int) = output.write(value)
            override fun write(bytes: ByteArray, offset: Int, length: Int) = output.write(bytes, offset, length)
            override fun flush() = output.flush()
            override fun close() = output.flush() // the caller owns fsync/close
        }
        ZipOutputStream(borrowed).use { zip ->
            fun entry(name: String, text: String) {
                val bytes = text.toByteArray(Charsets.UTF_8)
                budget.add(bytes.size.toLong())
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            entry(MANIFEST, manifest.toString())
            records.forEachIndexed { index, record ->
                val json = store.backupJson(record)
                PhantomBackup.verifySubscriptions(JSONArray().put(json))
                entry("subscriptions/$index.json", json.toString())
            }
        }
    }

    fun read(input: InputStream): PhantomBackup.Snapshot {
        val buffered = BufferedInputStream(input)
        buffered.mark(4)
        val signature = ByteArray(4)
        var read = 0
        while (read < signature.size) {
            val count = buffered.read(signature, read, signature.size - read)
            if (count < 0) break
            if (count == 0) {
                val byte = buffered.read()
                if (byte < 0) break
                signature[read++] = byte.toByte()
            } else read += count
        }
        buffered.reset()
        if (read != 4 || !signature.contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04))) {
            return PhantomBackup.parse(PhantomHttp.readUtf8Limited(buffered, PhantomBackup.MAX_SIZE))
        }
        return ZipInputStream(buffered).use { zip ->
            var total = 0L
            fun readEntry(expected: String, limit: Int): String {
                val entry = zip.nextEntry ?: error("В архиве не хватает данных")
                require(!entry.isDirectory && entry.name == expected) { "Неверная структура архива" }
                require(entry.size <= limit) { "Запись архива слишком большая" }
                val remaining = (MAX_ARCHIVE_BYTES - total).coerceAtMost(limit.toLong()).toInt()
                require(remaining > 0) { "Архив слишком большой" }
                val text = PhantomHttp.readUtf8Limited(zip, remaining)
                total += Utf8Size.of(text)
                JsonInputBudget.validate(text, maxChars = limit, maxStringChars = limit,
                    maxValues = 4_000_000)
                zip.closeEntry()
                return text
            }
            val manifest = JSONObject(readEntry(MANIFEST, PhantomBackup.MAX_SIZE))
            require(manifest.optString("format") == FORMAT && manifest.optInt("version") == 1 &&
                manifest.optInt("backupVersion") == 2) { "Несовместимая версия архива" }
            val count = manifest.getInt("count")
            require(count in 0..MAX_RECORDS) { "Недопустимое число подписок в архиве" }
            val settings = manifest.getJSONObject("settings")
            PhantomBackup.verifySettings(settings)
            val device = manifest.optString("deviceId").takeIf(String::isNotBlank)
            require(device == null || device.length <= 128) { "Недопустимый ID устройства" }
            val records = JSONArray()
            repeat(count) { index ->
                val record = JSONObject(readEntry("subscriptions/$index.json", PhantomBackup.MAX_SIZE))
                PhantomBackup.verifySubscriptions(JSONArray().put(record))
                records.put(record)
            }
            require(zip.nextEntry == null) { "В архиве есть неожиданные данные" }
            PhantomBackup.Snapshot(records, settings, device, 2)
        }
    }
}
