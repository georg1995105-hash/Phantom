package xyz.wraithnet.phantom.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

object TvBackupFiles {
    private const val PREFIX = "phantom-backup"
    private const val DIR = "Phantom"
    private const val VERIFY_ERROR = "Не удалось проверить сохранённый ZIP. Не удаляйте приложение. Сохраните новую копию в другом месте."
    private val pattern = Regex("""phantom-backup(?:[- (].*)?\.(zip|json)""", RegexOption.IGNORE_CASE)

    internal data class Preview(val source: String, val snapshot: PhantomBackup.Snapshot,
        val skipped: Boolean = false, val hasOlder: Boolean = false)
    internal data class Candidate(val source: String, val modified: Long, val open: () -> InputStream?)

    @Suppress("DEPRECATION")
    private fun publicDirectory() =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR)

    fun filename() = "$PREFIX-${System.currentTimeMillis()}.zip"

    private fun write(context: Context, output: OutputStream, password: CharArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = DigestOutputStream(output, digest).buffered()
        PhantomBackup.write(context, stream, password)
        stream.flush()
        return digest.digest()
    }

    /** Parse the actual closed file. ZipInputStream may stop before the central directory. */
    internal fun verify(input: InputStream, expected: ByteArray, password: CharArray? = null): Int {
        val stream = DigestInputStream(input, MessageDigest.getInstance("SHA-256"))
        val snapshot = PhantomBackup.read(object : FilterInputStream(stream) {
            override fun close() = Unit
        }, password)
        val buffer = ByteArray(8192)
        while (stream.read(buffer) != -1) { /* include unread ZIP footer in digest */ }
        check(MessageDigest.isEqual(stream.messageDigest.digest(), expected)) { VERIFY_ERROR }
        return snapshot.count
    }

    private fun verifyUri(context: Context, uri: Uri, hash: ByteArray, password: CharArray): Int = try {
        context.contentResolver.openInputStream(uri)?.use { verify(it, hash, password) } ?: error(VERIFY_ERROR)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        error(VERIFY_ERROR)
    }

    private fun documentName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null
        }
    }.getOrNull() ?: "Выбранный файл"

    fun exportDocument(context: Context, uri: Uri, password: CharArray): String {
        require(uri.scheme == "content") { "Выберите файл через системный диалог" }
        val hash = context.contentResolver.openOutputStream(uri, "wt")?.use { write(context, it, password) }
            ?: error("Не удалось записать копию")
        val count = verifyUri(context, uri, hash, password)
        return "${documentName(context, uri)} · проверено подписок: $count"
    }

    internal fun importDocument(context: Context, uri: Uri, password: CharArray? = null): Preview {
        require(uri.scheme == "content") { "Выберите файл через системный диалог" }
        val snapshot = context.contentResolver.openInputStream(uri)?.use { PhantomBackup.read(it, password) }
            ?: error("Не удалось открыть файл")
        return Preview(documentName(context, uri), snapshot)
    }

    /** A provider can rename the document on collision. Report its published name, never the requested one. */
    fun export(context: Context, password: CharArray): String {
        val name = filename()
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DIR/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Загрузки недоступны. Выберите другую папку.")
            val hash = try {
                val digest = resolver.openOutputStream(uri, "w")?.use { write(context, it, password) }
                    ?: error("Не удалось записать копию")
                check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) == 1) { "Не удалось завершить запись" }
                digest
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
            val count = verifyUri(context, uri, hash, password)
            val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.IS_PENDING)
            val location = resolver.query(uri, columns, null, null, null)?.use {
                check(it.moveToFirst() && it.getInt(2) == 0) { VERIFY_ERROR }
                path(it.getString(0), it.getString(1))
            } ?: error(VERIFY_ERROR)
            return "$location · проверено подписок: $count"
        }
        check(context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            "Разрешите сохранение в Загрузки или выберите файл для резервной копии"
        }
        val directory = publicDirectory()
        check(directory.isDirectory || directory.mkdirs()) { "Папка Загрузки недоступна. Выберите другой файл." }
        val temporary = File.createTempFile("backup-", ".partial", directory)
        val destination = File(directory, name)
        try {
            val hash = temporary.outputStream().use { output ->
                write(context, output, password).also { output.fd.sync() }
            }
            Files.move(temporary.toPath(), destination.toPath())
            val count = destination.inputStream().use { verify(it, hash, password) }
            return "Загрузки/$DIR/$name · проверено подписок: $count"
        } finally { temporary.delete() }
    }

    internal fun path(relative: String?, name: String): String {
        val folder = relative.orEmpty().trim('/')
        return when {
            folder.isBlank() -> name
            folder == "Download" -> "Загрузки/$name"
            folder.startsWith("Download/") -> "Загрузки/${folder.removePrefix("Download/")}/$name"
            else -> "$folder/$name"
        }
    }

    /** A broken, inaccessible or settings-only export must not hide a usable older backup. */
    internal fun newest(candidates: List<Candidate>, password: CharArray? = null, after: String? = null): Preview {
        var empty: Preview? = null
        val files = candidates.sortedByDescending { it.modified }.distinctBy { it.source }
        val start = if (after == null) 0 else files.indexOfFirst { it.source == after }.also {
            require(it >= 0) { "Список архивов изменился" }
        } + 1
        for (index in start until files.size) {
            val item = files[index]
            val snapshot = try {
                val input = item.open()
                if (input == null && password == null) continue
                requireNotNull(input).use { PhantomBackup.read(it, password) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (required: BackupPasswordRequired) {
                // A password failure must never silently select an older archive.
                throw BackupPasswordRequired(required.retry, item, index < files.lastIndex)
            } catch (failure: Exception) {
                if (password != null) throw failure
                continue
            }
            val preview = Preview(item.source, snapshot, skipped = index > start, hasOlder = index < files.lastIndex)
            // The supplied password is for this archive alone. Never try it against
            // other archives with different passwords, even for an empty export.
            if (snapshot.count > 0 || password != null) return preview
            if (empty == null) empty = preview
        }
        return empty ?: error("Доступных копий не найдено. Нажмите «Выбрать файл» и откройте ZIP в Загрузки/Phantom или на USB.")
    }

    internal fun findNewest(context: Context, password: CharArray? = null, after: String? = null): Preview {
        val candidates = mutableListOf<Candidate>()
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_MODIFIED)
            try {
                resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, columns,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
                    arrayOf("$PREFIX%"), "${MediaStore.MediaColumns._ID} DESC")?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: continue
                        if (!pattern.matches(name)) continue
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                        candidates += Candidate(path(cursor.getString(2), name), cursor.getLong(3) * 1000) {
                            resolver.openInputStream(uri)
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Some TV builds have a limited MediaStore. Still try readable local files below.
            }
        }
        fun collect(directory: File) {
            val files = try { directory.listFiles() } catch (_: SecurityException) { null }
            files?.filter { pattern.matches(it.name) && it.isFile && !Files.isSymbolicLink(it.toPath()) }?.forEach { file ->
                val source = if (directory == publicDirectory()) path("Download/$DIR", file.name)
                    else file.absolutePath
                candidates += Candidate(source, file.lastModified()) { file.inputStream() }
            }
        }
        if (Build.VERSION.SDK_INT >= 29 ||
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            collect(publicDirectory())
        }
        // Old app-private archives can be migrated before uninstall, but never written here.
        collect(File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir, DIR))
        return newest(candidates, password, after)
    }

    fun importNewest(context: Context): PhantomBackup.Snapshot = findNewest(context).snapshot
}
