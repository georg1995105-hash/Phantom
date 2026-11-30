package xyz.wraithnet.phantom.service

import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Independent test codec for the published Shadowsocks SIP004/SIP007 format.
 * Production encryption/decryption stays entirely in the pinned native cores. */
internal object AeadBridgeFixture {
    private fun key(password: String, salt: ByteArray): ByteArray {
        val master = MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(salt, "HmacSHA1"))
        val prk = mac.doFinal(master)
        mac.init(SecretKeySpec(prk, "HmacSHA1"))
        return mac.doFinal("ss-subkey".toByteArray() + byteArrayOf(1)).copyOf(16)
    }

    private fun crypt(mode: Int, key: ByteArray, nonce: Int, value: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128,
                ByteArray(12).also { it[0] = nonce.toByte() }))
            doFinal(value)
        }

    private fun salt() = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private fun address(port: Int, host: ByteArray) = byteArrayOf(1) + host +
        byteArrayOf((port ushr 8).toByte(), port.toByte())

    fun tcp(password: String, port: Int, host: ByteArray = byteArrayOf(127, 0, 0, 1), payload: ByteArray): ByteArray {
        val salt = salt()
        val key = key(password, salt)
        val body = address(port, host) + payload
        require(body.size < 0x4000)
        return salt + crypt(Cipher.ENCRYPT_MODE, key, 0,
            byteArrayOf((body.size ushr 8).toByte(), body.size.toByte())) +
            crypt(Cipher.ENCRYPT_MODE, key, 1, body)
    }

    fun udp(password: String, port: Int, payload: ByteArray): ByteArray {
        val salt = salt()
        return salt + crypt(Cipher.ENCRYPT_MODE, key(password, salt), 0,
            address(port, byteArrayOf(127, 0, 0, 1)) + payload)
    }

    fun readTcp(input: InputStream, password: String): ByteArray {
        val key = key(password, read(input, 16))
        val size = crypt(Cipher.DECRYPT_MODE, key, 0, read(input, 18))
        val count = ((size[0].toInt() and 255) shl 8) or (size[1].toInt() and 255)
        require(count in 1 until 0x4000)
        return crypt(Cipher.DECRYPT_MODE, key, 1, read(input, count + 16))
    }

    fun readUdp(frame: ByteArray, password: String): ByteArray = crypt(Cipher.DECRYPT_MODE,
        key(password, frame.copyOf(16)), 0, frame.copyOfRange(16, frame.size))

    private fun read(input: InputStream, count: Int): ByteArray {
        val value = ByteArray(count)
        var at = 0
        while (at < count) {
            val read = input.read(value, at, count - at)
            check(read > 0) { "AEAD stream closed" }
            at += read
        }
        return value
    }
}
