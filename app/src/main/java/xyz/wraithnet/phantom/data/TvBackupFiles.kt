package xyz.wraithnet.phantom.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** New backups always live outside app-owned storage and survive uninstall. */
object TvBackupFiles {
    private const val PREFIX = "phantom-backup-"
    private const val DIR = "Phantom"
    private fun isBackup(name: String) = name.startsWith(PREFIX) &&
        (name.endsWith(".zip") || name.endsWith(".json"))

    @Suppress("DEPRECATION")
    private fun publicDirectory(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR)

    /** Returns the independent destination only after all bytes are written. */
    fun export(context: Context): String {
        val filename = PREFIX + System.currentTimeMillis() + ".zip"
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DIR + "/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Хранилище загрузок недоступно. Сохраните копию через выбор файла.")
            try {
                resolver.openOutputStream(uri, "w")?.use { PhantomBackup.write(context, it) }
                    ?: error("Не удалось записать копию")
                check(resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null) > 0) { "Не удалось завершить запись" }
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
            return "Загрузки/$DIR/$filename"
        }
        check(context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            "Разрешите сохранение в Загрузки или выберите файл для резервной копии"
        }
        val directory = publicDirectory()
        check(directory.isDirectory || directory.mkdirs()) { "Папка Загрузки недоступна. Выберите другой файл." }
        val temporary = File(directory, "$filename.partial")
        val destination = File(directory, filename)
        try {
            temporary.outputStream().use { output ->
                PhantomBackup.write(context, output)
                output.fd.sync()
            }
            check(temporary.renameTo(destination)) { "Не удалось завершить запись резервной копии" }
        } finally { temporary.delete() }
        return destination.absolutePath
    }

    /** Convenience for existing TV backups; SAF selection also supports reinstall/USB archives. */
    fun importNewest(context: Context): PhantomBackup.Snapshot {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?", arrayOf("$PREFIX%"),
                MediaStore.MediaColumns.DATE_ADDED + " DESC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    if (!isBackup(name)) continue
                    val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                    resolver.openInputStream(uri)?.use { return PhantomBackup.read(it) }
                }
            }
        } else if (context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            publicDirectory().listFiles()?.filter { it.isFile && isBackup(it.name) }
                ?.maxByOrNull { it.lastModified() }?.inputStream()?.use { return PhantomBackup.read(it) }
        }
        // Legacy app-private copies remain readable for migration; never create another one.
        val legacy = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir, DIR)
            .listFiles()?.filter { it.isFile && isBackup(it.name) }?.maxByOrNull { it.lastModified() }
        legacy?.inputStream()?.use { return PhantomBackup.read(it) }
        error("Копия не найдена. Нажмите «Выбрать файл» и откройте архив из Загрузок или с USB.")
    }
}
