package xyz.wraithnet.phantom.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import okhttp3.Credentials
import org.json.JSONObject

/** Personal builds use the release signature and immutable APK paths, never a public prerelease. */
internal object PersonalOta {
    val standalone = xyz.wraithnet.phantom.BuildConfig.APPLICATION_ID == "xyz.wraithnet.phantom.beta"
    private const val BASE = "https://phantom.veor.pro/personal-ota/beta/"
    private val digest = Regex("[a-f0-9]{64}")
    private val format = Regex("[a-f0-9]{32}")
    private fun store(ctx: Context) = AtomicFile(File(ctx.noBackupFilesDir, "personal-ota-v1"))
    fun valid(code: String) = format.matches(code)
    fun enrolled(ctx: Context) = standalone && store(ctx).baseFile.isFile

    /** Both packages used to save a mutable channel flag. Only Beta owns a credential now. */
    fun retireLegacyChannel(ctx: Context) {
        val prefs = ctx.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        if (prefs.contains("beta_apk_updates")) prefs.edit().remove("beta_apk_updates").apply()
        if (!standalone) store(ctx).delete()
    }

    @Synchronized private fun read(ctx: Context): String {
        val encrypted = store(ctx).openRead().bufferedReader().use { it.readText() }
        require(SubscriptionCipher.isEncrypted(encrypted))
        return SubscriptionCipher(ctx).decrypt(encrypted).also { require(valid(it)) }
    }

    @Synchronized private fun save(ctx: Context, code: String) {
        val cipher = SubscriptionCipher(ctx)
        val encrypted = cipher.encrypt(code)
        check(cipher.decrypt(encrypted) == code)
        val file = store(ctx)
        val out = file.startWrite()
        try {
            out.write(encrypted.toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        check(read(ctx) == code)
    }

    suspend fun activate(ctx: Context, code: String) {
        check(standalone)
        fetch(ctx, code)
        save(ctx, code)
    }

    fun apk(hash: String): String {
        require(digest.matches(hash))
        return "$BASE$hash.apk"
    }

    private fun headers(code: String): Map<String, String> {
        require(valid(code))
        return mapOf("Authorization" to Credentials.basic("owner", code), "Cache-Control" to "no-store")
    }

    fun downloadHeaders(ctx: Context, release: PhantomRelease): Map<String, String> {
        require(release.isPersonal && release.isBeta && release.downloadUrl == apk(release.sha256))
        check(standalone)
        return headers(read(ctx))
    }

    internal fun parse(raw: String): PhantomRelease {
        val item = JSONObject(raw)
        val version = item.getString("version")
        val hash = item.getString("sha256")
        val size = item.getLong("size")
        require(version.matches(Regex("""[0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9}""")))
        require(item.getLong("code") in 1L..Int.MAX_VALUE.toLong())
        require(size in 1025L until 250L * 1024 * 1024)
        return PhantomRelease(version, apk(hash), hash, size, item.getString("notes").take(8000),
            isBeta = true, isPersonal = true, personalCode = item.getLong("code"))
    }

    private suspend fun fetch(ctx: Context, code: String) =
        PhantomHttp.get(ctx, "${BASE}latest.json", headers(code), manual = true,
            allowRedirects = false, callTimeoutMs = 8000L) { response ->
            require(response.code == 200)
            parse(requireNotNull(response.body).byteStream().use { PhantomHttp.readUtf8Limited(it, 32768) })
        }

    suspend fun checkForUpdate(ctx: Context, installed: String): PhantomRelease? {
        check(standalone)
        val release = try {
            fetch(ctx, read(ctx))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw IOException("Не удалось проверить личную бету. Проверьте сеть и код доступа.")
        }
        return release.takeIf {
            requireNotNull(it.personalCode) > xyz.wraithnet.phantom.BuildConfig.VERSION_CODE &&
                PhantomUpdates.isNewer(it.version, installed)
        }
    }
}
