package xyz.wraithnet.phantom.service

import android.content.Context
import android.content.Intent
import android.os.Looper
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import xyz.wraithnet.phantom.data.SubscriptionCipher
import java.io.File
import java.io.FileOutputStream

/** Immutable, encrypted, same-UID snapshots. Binder carries only their SHA-256 identifiers. */
internal object VpnProfileSnapshotStore {
    private const val MAX_ENCRYPTED_BYTES = 48L * 1024 * 1024
    private val idPattern = Regex("[a-f0-9]{64}")

    private fun directory(context: Context) = File(context.noBackupFilesDir, "vpn-profiles").apply {
        check(isDirectory || mkdirs()) { "Не удалось открыть хранилище профиля VPN" }
    }

    fun save(context: Context, raw: String): String {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Профиль VPN сохраняется в рабочем потоке" }
        require(raw.isNotBlank()) { "Профиль VPN пуст" }
        val id = ActiveVpnSubscriptionProxy.digestForProfile(raw)
        val dir = directory(context)
        val target = File(dir, id)
        if (target.isFile && runCatching { read(context, id) == raw }.getOrDefault(false)) {
            // A reused old digest can be a freshly queued command. Protect it from pruning.
            check(target.setLastModified(System.currentTimeMillis())) { "Не удалось закрепить профиль VPN" }
            return id
        }
        val encrypted = SubscriptionCipher(context).encrypt(raw).toByteArray(Charsets.UTF_8)
        require(encrypted.size <= MAX_ENCRYPTED_BYTES) { "Профиль VPN слишком большой" }
        val temp = File.createTempFile("snapshot-", ".tmp", dir)
        try {
            FileOutputStream(temp).use { it.write(encrypted); it.fd.sync() }
            check(SubscriptionCipher(context).decrypt(temp.readText()) == raw) {
                "Не удалось проверить сохранённый профиль VPN"
            }
            // All writers of one digest have identical plaintext; a rename is atomic.
            check(temp.renameTo(target)) { "Не удалось сохранить профиль VPN" }
            val directoryFd = android.system.Os.open(dir.absolutePath,
                android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_DIRECTORY, 0)
            try { android.system.Os.fsync(directoryFd) } finally { android.system.Os.close(directoryFd) }
        } finally {
            temp.delete()
        }
        return id
    }

    fun read(context: Context, id: String): String {
        require(idPattern.matches(id)) { "Неверный идентификатор профиля VPN" }
        val target = File(directory(context), id)
        require(target.isFile && target.length() in 1..MAX_ENCRYPTED_BYTES) {
            "Сохранённый профиль VPN недоступен"
        }
        val encrypted = target.readText()
        require(SubscriptionCipher.isEncrypted(encrypted)) { "Профиль VPN не защищён" }
        val raw = SubscriptionCipher(context).decrypt(encrypted)
        require(ActiveVpnSubscriptionProxy.digestForProfile(raw) == id) { "Профиль VPN повреждён" }
        return raw
    }

    /** Called on IO; a later subscription refresh cannot change the selected snapshot. */
    fun startIntent(context: Context, raw: String): Intent =
        Intent(context, PhantomVpnService::class.java)
            .setAction(PhantomVpnService.ACTION_START)
            .putExtra(PhantomVpnService.EXTRA_PROFILE_REF, save(context, raw))

    /** Never removes recent commands or the last committed profile. */
    fun prune(context: Context, retained: String) {
        val cutoff = System.currentTimeMillis() - 2 * 24 * 60 * 60 * 1000L
        directory(context).listFiles().orEmpty().filter {
            it.name != retained && it.lastModified() < cutoff &&
                (idPattern.matches(it.name) || it.name.endsWith(".tmp"))
        }.forEach { it.delete() }
    }
}
