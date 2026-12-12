package xyz.wraithnet.phantom.data

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/** Compare actual current signers. A missing PackageManager result is not a different key. */
internal object OtaSignatures {
    internal const val OFFICIAL =
        "86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca"

    enum class Status { OFFICIAL_KEY, OTHER_KEY, UNKNOWN }

    fun status(signers: Set<String>): Status = when {
        signers.isEmpty() -> Status.UNKNOWN
        signers == setOf(OFFICIAL) -> Status.OFFICIAL_KEY
        else -> Status.OTHER_KEY
    }

    // Fall back only if no certificates were returned. A real foreign signer
    // must not be overridden by another API or signing-key history.
    internal fun <T> read(primary: () -> T?, retry: () -> T?, present: (T) -> Boolean): T? {
        val first = try { primary() } catch (_: Exception) { null }
        if (first != null && present(first)) return first
        return try { retry() ?: first } catch (_: Exception) { first }
    }

    data class Identity(val info: PackageInfo, val signers: Set<String>)

    @Suppress("DEPRECATION")
    private fun identity(query: (Int) -> PackageInfo?): Identity? {
        fun lookup(flags: Int): Identity? {
            val info = query(flags) ?: return null
            // On API 28+ signatures can be the oldest key in a rotation.
            // Never authorize an update using that history.
            val signatures = if (Build.VERSION.SDK_INT >= 28)
                info.signingInfo?.apkContentsSigners else info.signatures
            val hashes = signatures.orEmpty().map { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
            }.toSet()
            return Identity(info, hashes)
        }
        return if (Build.VERSION.SDK_INT >= 28) {
            read({ lookup(PackageManager.GET_SIGNING_CERTIFICATES) },
                { lookup(PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES) },
                { it.signers.isNotEmpty() })
        } else read({ lookup(PackageManager.GET_SIGNATURES) }, { null }, { true })
    }

    fun archive(pm: PackageManager, file: File): Identity? =
        identity { flags -> pm.getPackageArchiveInfo(file.absolutePath, flags) }

    fun installed(context: Context): Identity? {
        val pm = context.packageManager
        val pkg = context.packageName
        return read({ identity { flags -> pm.getPackageInfo(pkg, flags) } },
            { archive(pm, File(context.applicationInfo.sourceDir))?.takeIf { it.info.packageName == pkg } },
            { it.signers.isNotEmpty() })
    }
}
