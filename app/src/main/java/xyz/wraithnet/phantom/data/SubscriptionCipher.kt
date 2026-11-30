package xyz.wraithnet.phantom.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** App-private subscription snapshots; existing keys are never reset or deleted. */
internal class SubscriptionCipher(private val context: Context) {
    private val keyLockFile = java.io.File(context.applicationContext.noBackupFilesDir, "subscription-key-create.lock")
    // This selector is read by both app and :vpn. SharedPreferences caches are
    // process-local, so key selection uses an atomic file instead.
    private val selectedKey = android.util.AtomicFile(java.io.File(context.noBackupFilesDir, "subscription-key-id"))
    private val cached = mutableMapOf<String, SecretKey>()

    companion object {
        private val keyCreationLock = Any()
        private const val LEGACY_ALIAS = "phantom-subscriptions-v1"
        private const val LEGACY_PREFIX = "encrypted:v1:"
        private const val PREFIX = "encrypted:v2:"
        private val idPattern = Regex("[a-f0-9]{32}")
        fun isEncrypted(value: String) = value.startsWith(LEGACY_PREFIX) || value.startsWith(PREFIX)
    }

    private fun alias(id: String?): String = if (id == null) LEGACY_ALIAS else {
        require(idPattern.matches(id)) { "Неизвестный ключ защищённых подписок" }
        "phantom-subscriptions-v2-$id"
    }

    private fun selectedId(): String? = try {
        selectedKey.openRead().use { input ->
            require(input.available() <= 64) { "Повреждён указатель ключа подписок" }
            input.readBytes().toString(Charsets.UTF_8).also {
                require(idPattern.matches(it)) { "Повреждён указатель ключа подписок" }
            }
        }
    } catch (_: java.io.FileNotFoundException) {
        check(!selectedKey.baseFile.exists()) { "Ключ защищённых подписок временно недоступен" }
        null
    }

    private fun hasProtectedState(): Boolean {
        val store = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        if (listOf("subscriptions", "subscriptions_previous").any {
                (store.all[it] as? String)?.startsWith("encrypted:") == true
            }) return true
        if (context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
                .contains("vpn_last_profile_ref")) return true
        return java.io.File(context.noBackupFilesDir, "vpn-profiles").listFiles().orEmpty()
            .any { it.isFile && Regex("[a-f0-9]{64}").matches(it.name) }
    }

    private fun key(id: String?, create: Boolean, explicitRecovery: Boolean = false): SecretKey =
        synchronized(keyCreationLock) {
            val name = alias(id)
            cached[name] ?: run {
                fun existing(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    .getKey(name, null) as? SecretKey
                existing() ?: run {
                    check(create) { "Ключ защищённых подписок недоступен. Данные сохранены." }
                    // Serialize first-key creation across app, worker and VPN processes.
                    java.io.RandomAccessFile(keyLockFile, "rw").use { file ->
                        file.channel.lock().use {
                            existing() ?: run {
                                check(explicitRecovery || (!hasProtectedState() &&
                                    !selectedKey.baseFile.exists())) {
                                    "Ключ защищённых подписок недоступен. Повторите чтение или восстановите внешнюю копию."
                                }
                                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                                    init(KeyGenParameterSpec.Builder(name,
                                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                                }.generateKey()
                            }
                        }
                    }
                }
            }.also { cached[name] = it }
        }

    private fun encryptWith(plain: String, id: String?, explicitRecovery: Boolean = false): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(id, create = true, explicitRecovery = explicitRecovery))
        cipher.updateAAD(alias(id).toByteArray(Charsets.UTF_8))
        val prefix = if (id == null) LEGACY_PREFIX else "$PREFIX$id:"
        return prefix + Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    fun encrypt(plain: String): String = encryptWith(plain, selectedId())

    /** Explicit external recovery creates a separate key and retains every old alias. */
    fun encryptForRecovery(plain: String): String {
        val id = UUID.randomUUID().toString().replace("-", "")
        val protected = encryptWith(plain, id, explicitRecovery = true)
        check(decrypt(protected) == plain) { "Не удалось проверить ключ восстановления" }
        val output = selectedKey.startWrite()
        try {
            output.write(id.toByteArray(Charsets.UTF_8))
            output.fd.sync()
            selectedKey.finishWrite(output)
            check(selectedId() == id) { "Не удалось сохранить ключ восстановления" }
        } catch (failure: Exception) {
            selectedKey.failWrite(output)
            throw failure
        }
        return protected
    }

    fun decrypt(value: String): String {
        if (!isEncrypted(value)) {
            require(!value.startsWith("encrypted:")) { "Неизвестный формат защищённых подписок" }
            return value // Validated legacy data is migrated by SubscriptionStore.
        }
        val id: String?
        val payload: String
        if (value.startsWith(LEGACY_PREFIX)) {
            id = null
            payload = value.removePrefix(LEGACY_PREFIX)
        } else {
            val parts = value.removePrefix(PREFIX).split(':', limit = 2)
            require(parts.size == 2 && idPattern.matches(parts[0])) { "Повреждена запись ключа подписок" }
            id = parts[0]
            payload = parts[1]
        }
        val blob = Base64.decode(payload, Base64.NO_WRAP)
        require(blob.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(id, create = false), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        cipher.updateAAD(alias(id).toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)
    }
}
