package xyz.wraithnet.phantom.data

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal class BackupPasswordRequired(
    val retry: Boolean = false,
    val candidate: TvBackupFiles.Candidate? = null,
    val hasOlder: Boolean = false,
) :
    IllegalArgumentException(if (retry) "Неверный пароль или копия повреждена" else "Введите пароль резервной копии")

/**
 * Format p1. Each export uses a new random salt and therefore a new key. The manifest
 * authenticates the exact record count. A record's position is its unique nonce under
 * this key. Verify each tag before decoding UTF-8 or parsing any JSON.
 */
internal class BackupProtection(password: CharArray, val salt: ByteArray = ByteArray(SALT).also {
    SecureRandom().nextBytes(it)
}) {
    companion object {
        const val SALT = 16
        const val TAG = 16
        const val MIN_LENGTH = 10
        const val MAX_LENGTH = 128
    }

    private val key: SecretKeySpec

    init {
        require(salt.size == SALT && password.size in MIN_LENGTH..MAX_LENGTH && password.any { !it.isWhitespace() })
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try { key = SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
        } finally { spec.clearPassword() }
    }

    private fun cipher(mode: Int, index: Int): Cipher {
        require(index >= 0)
        val nonce = ByteBuffer.allocate(12).putLong(0L).putInt(index).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG * 8, nonce))
            updateAAD("phantom-backup-p1".toByteArray())
        }
    }

    fun seal(index: Int, bytes: ByteArray): ByteArray = cipher(Cipher.ENCRYPT_MODE, index).doFinal(bytes)

    fun open(index: Int, bytes: ByteArray): ByteArray = try {
        require(bytes.size >= TAG) { "Архив повреждён" }
        cipher(Cipher.DECRYPT_MODE, index).doFinal(bytes)
    } catch (_: BadPaddingException) {
        throw BackupPasswordRequired(retry = true)
    }
}
