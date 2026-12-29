package xyz.wraithnet.phantom.data

import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageInstaller
import xyz.wraithnet.phantom.service.PhantomUpdateInstallReceiver
import xyz.wraithnet.phantom.service.VpnRuntimeBridge
import xyz.wraithnet.phantom.service.PhantomVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import android.os.SystemClock
import android.util.AtomicFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

data class PhantomRelease(
    val version: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val notes: String,
    val isBeta: Boolean = false,
    val delta: PhantomDeltaAsset? = null,
    val isPersonal: Boolean = false,
    val personalCode: Long? = null,
)

data class PhantomDeltaAsset(
    val fromVersion: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
)

enum class UpdateChannel { STABLE, BETA }

/** Verified self-updates from the project's published GitHub Releases. */
object PhantomUpdates {
    internal val packageChannel: UpdateChannel
        get() = if (PersonalOta.standalone) UpdateChannel.BETA else UpdateChannel.STABLE

    internal fun channelAllows(release: PhantomRelease, channel: UpdateChannel = packageChannel): Boolean =
        when (channel) {
            UpdateChannel.STABLE -> !release.isBeta && !release.isPersonal && !release.version.contains("-beta.")
            UpdateChannel.BETA -> release.isBeta && release.isPersonal && release.personalCode != null &&
                release.downloadUrl == PersonalOta.apk(release.sha256)
        }

    private const val RELEASES_API = "https://api.github.com/repos/georg1995105-hash/Phantom/releases"
    // Published with every stable GitHub Release. This is a tiny, public CDN
    // asset, not the rate-limited GitHub REST API. The installer still verifies
    // the downloaded APK against the pinned official signing certificate.
    internal const val STABLE_METADATA_URL =
        "https://github.com/georg1995105-hash/Phantom/releases/latest/download/phantom-ota-metadata.json"
    // Manual recovery only. Automatic downloads still verify the exact GitHub
    // asset, its SHA-256, package, version and pinned signing certificate.
    internal const val STABLE_MIRROR_URL =
        "https://phantom.veor.pro/download/phantom-universal-release.apk"
    private val supportedAbis = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    fun hasOfficialSigningCertificate(context: Context): Boolean? =
        when (OtaSignatures.status(OtaSignatures.installed(context)?.signers.orEmpty())) {
            OtaSignatures.Status.OFFICIAL_KEY -> true
            OtaSignatures.Status.OTHER_KEY -> false
            OtaSignatures.Status.UNKNOWN -> null
        }

    // One official installer, independent of Android CPU architecture and
    // device type. The APK includes ARM64, ARM32, x86 and x86_64.
    internal const val UNIVERSAL_APK = "phantom-universal-release.apk"
    internal fun assetCandidates(abis: List<String>): List<String> =
        if (abis.any { it in supportedAbis }) listOf(UNIVERSAL_APK) else emptyList()

    internal fun assetFor(abis: List<String>): String? = assetCandidates(abis).firstOrNull()

    /** Select only a complete signed release asset with a verifiable digest. */
    internal fun chooseAsset(assets: JSONArray, candidates: List<String>): org.json.JSONObject? {
        for (name in candidates) {
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                if (asset.optString("name") != name ||
                    asset.optString("state") != "uploaded") continue
                val url = asset.optString("browser_download_url")
                val hash = asset.optString("digest").removePrefix("sha256:")
                if (!url.startsWith(PREFIX) || !hash.matches(Regex("[a-fA-F0-9]{64}"))) continue
                val size = asset.optLong("size", 0L)
                if (size <= 0L || size > 250L * 1024 * 1024) continue
                return asset
            }
        }
        return null
    }
    private const val PREFIX = "https://github.com/georg1995105-hash/Phantom/releases/download/"

    // Stable never offers a prerelease; beta opts into stable PLUS numbered beta tags.
    // Unknown prerelease styles are rejected rather than accidentally installed.
    internal fun eligibleForStable(draft: Boolean, prerelease: Boolean): Boolean =
        !draft && !prerelease

    internal fun eligibleForChannel(draft: Boolean, prerelease: Boolean,
        version: String, channel: UpdateChannel): Boolean {
        if (draft || parts(version) == null) return false
        val isBetaTag = version.contains("-beta.")
        return if (prerelease) isBetaTag && channel == UpdateChannel.BETA
            else !isBetaTag
    }

    // Accept a partial GitHub CDN response only when it exactly continues
    // the verified asset length. Never append unrelated HTTP 200 content.
    internal fun validContentRange(header: String?, offset: Long, size: Long): Boolean {
        val match = Regex("""bytes (\d+)-(\d+)/(\d+)""")
            .matchEntire(header.orEmpty()) ?: return false
        val (first, last, total) = match.destructured
        val start = first.toLongOrNull() ?: return false
        val end = last.toLongOrNull() ?: return false
        return start == offset && end >= start && total.toLongOrNull() == size &&
            end < size
    }

    private val downloadMutex = Mutex()
    private val installMutex = Mutex()
    private val metadataMutex = Mutex()
    private val cacheOwnershipLock = Any()
    private val installingCacheNames = mutableMapOf<String, Int>()

    private class InvalidUpdateArtifact(message: String) : IllegalArgumentException(message)
    private fun requireArtifact(valid: Boolean, message: () -> String) {
        if (!valid) throw InvalidUpdateArtifact(message())
    }

    internal fun automaticInstallSafe(status: String, available: Boolean, blocking: Boolean = false,
        lastShown: Long = 0L, now: Long = System.currentTimeMillis()): Boolean =
        available && !blocking && status == PhantomVpnService.STATUS_DISCONNECTED &&
            UpdatePromptPolicy.shouldShow(now, lastShown)

    internal fun automaticInstallAllowed(context: Context): Boolean {
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val snapshot = VpnRuntimeBridge.snapshot(context)
        // The UI can show an offer during download or while Android stages the APK.
        // Re-read the same prompt limit at every check, including the final commit gate.
        return prefs.getBoolean("auto_apk_updates", true) &&
            automaticInstallSafe(snapshot.status, snapshot.available, snapshot.blocking,
                prefs.getLong(UpdatePromptPolicy.LAST_SHOWN, 0L))
    }

    private class AutomaticInstallDeferred : Exception()

    internal fun retryDeltaAfter(error: Exception): Boolean = when {
        isStorageFailure(error) || isLocalFileFailure(error) -> false
        error is PhantomHttp.HttpStatusException -> error.status == 408 || error.status == 429 || error.status in 500..599
        else -> error is IOException
    }

    private fun isStorageFailure(error: Throwable): Boolean = generateSequence(error) { it.cause }
        .any { it is OtaStorageBudget.InsufficientSpace ||
            (it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC) ||
            it.message.orEmpty().contains("ENOSPC") ||
            it.message.orEmpty().contains("No space left on device", ignoreCase = true) }

    private fun isLocalFileFailure(error: Throwable): Boolean = generateSequence(error) { it.cause }
        .any { it is FileSystemException || it is java.io.FileNotFoundException ||
            it is java.io.SyncFailedException || (it is android.system.ErrnoException &&
            it.errno in setOf(android.system.OsConstants.EACCES, android.system.OsConstants.EROFS,
                android.system.OsConstants.EIO, android.system.OsConstants.EDQUOT,
                android.system.OsConstants.EMFILE, android.system.OsConstants.ENFILE)) }

    private fun storageError(context: Context, error: Exception, required: Long): Exception =
        if (isStorageFailure(error)) OtaStorageBudget.InsufficientSpace(required,
            context.cacheDir.usableSpace) else error

    private fun protectedCacheNames(context: Context, release: PhantomRelease): Set<String> = buildSet {
        addAll(installingCacheNames.keys)
        add(cacheName(release))
        addAll(recoveryNames(release))
        add(fullPartName(release))
        release.delta?.let {
            add("delta-${release.version}-${it.sha256.take(16)}.apkdelta")
            add("delta-${release.version}-${it.sha256.take(16)}.apkdelta.part")
        }
        for (key in listOf("permission_request", "installer_record")) {
            runCatching {
                val record = JSONObject(installPrefs(context).getString(key, null) ?: return@runCatching)
                val pending = PhantomRelease(record.getString("version"), "", record.getString("sha256"),
                    record.getLong("size"), "")
                // ACTION_VIEW on Android 8–11 has no installation callback.
                // Keep a cancelled attempt for retry, not an already installed APK.
                if (isNewer(pending.version, xyz.wraithnet.phantom.BuildConfig.VERSION_NAME)) {
                    add(cacheName(pending))
                }
            }
        }
    }

    private fun storageRequired(context: Context, release: PhantomRelease,
        remainingDownload: Long, reconstruct: Boolean, apk: File? = null): Long {
        val (native, dex) = OtaStorageBudget.extractedBytes(
            apk ?: File(context.applicationInfo.sourceDir), Build.SUPPORTED_ABIS.toList())
        // Until the new APK is verified, account conservatively for growth from
        // the current archive. Recompute exact ABI sizes before installation.
        val baseLength = File(context.applicationInfo.sourceDir).length().coerceAtLeast(1)
        val factor = if (apk != null) 1L else ((release.sizeBytes + baseLength - 1) / baseLength).coerceAtLeast(1)
        return OtaStorageBudget.requiredBytes(release.sizeBytes, remainingDownload,
            reconstruct, native * factor, dex * factor)
    }

    internal fun transientUpdateFailure(error: Exception): Boolean = when (error) {
        is PhantomHttp.HttpStatusException -> error.status == 408 || error.status == 429 || error.status in 500..599
        is IOException -> !isStorageFailure(error) && !isLocalFileFailure(error)
        else -> false
    }

    internal fun cacheName(release: PhantomRelease): String {
        require(parts(release.version) != null && release.version.matches(Regex("[0-9.]+(?:-beta\\.[0-9]+)?")))
        require(release.sha256.matches(Regex("[a-f0-9]{64}")))
        return "phantom-${release.version}-${release.sha256}.apk"
    }

    internal fun checkingName(release: PhantomRelease) = cacheName(release).removeSuffix(".apk") + ".checking.apk"

    private fun reconstructedName(release: PhantomRelease) =
        "delta-rebuilt-${release.version}-${release.sha256.take(16)}.apk"

    private fun fullPartName(release: PhantomRelease) =
        "phantom-${release.version}-${release.sha256.take(12)}.part"

    internal fun recoveryNames(release: PhantomRelease) = listOf(
        checkingName(release), reconstructedName(release), reconstructedName(release) + ".rebuild")

    private fun cachedApk(context: Context, release: PhantomRelease): File =
        File(File(context.cacheDir, "updates").apply { mkdirs() }, cacheName(release))

    private suspend fun verifyReleaseFile(context: Context, file: File, release: PhantomRelease) {
        requireArtifact(file.isFile && file.length() == release.sizeBytes) { "APK отсутствует или неполный" }
        val digest = MessageDigest.getInstance("SHA-256")
        val job = currentCoroutineContext()
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                job.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        requireArtifact(digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } == release.sha256) {
            "Контрольная сумма APK не совпадает"
        }
        verifyApk(context, file, release)
    }

    private class DeltaNetworkFailure(cause: Exception) : IOException("Загрузка изменений прервана. Нажмите «Обновить», чтобы продолжить.", cause)

    /** SemVer ordering: 0.3.25-beta.2 > beta.1, but 0.3.25 > any 0.3.25-beta.N.
     * Older stable releases never become downgrade suggestions after a beta install.
     */
    fun isNewer(remote: String, installed: String): Boolean {
        val a = parts(remote) ?: return false
        val b = parts(installed) ?: return false
        for (i in a.indices) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return false
    }

    private fun parts(value: String): List<Int>? {
        val match = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-beta\.(\d+))?$""")
            .matchEntire(value.trim()) ?: return null
        val core = (1..3).map { match.groupValues[it].toIntOrNull() ?: return null }
        val beta = match.groupValues[4]
        if (beta.isEmpty()) return core + listOf(1, 0)
        val betaNumber = beta.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return core + listOf(0, betaNumber)
    }

    /** Pure selection for consistent foreground, manual and background OTA behavior. */
    internal fun findAvailableRelease(
        releases: JSONArray,
        installed: String,
        channel: UpdateChannel,
        candidates: List<String>
    ): PhantomRelease? {
        var best: PhantomRelease? = null
        for (i in 0 until releases.length()) {
            val item = releases.optJSONObject(i) ?: continue
            val tag = item.optString("tag_name")
            val version = tag.removePrefix("v")
            val prerelease = item.optBoolean("prerelease")
            if (!eligibleForChannel(item.optBoolean("draft"), prerelease, version, channel) ||
                !isNewer(version, installed)) continue
            if (best != null && !isNewer(version, best.version)) continue
            val assets = item.optJSONArray("assets") ?: continue
            val asset = chooseAsset(assets, candidates) ?: continue
            // An asset from a different tag must never masquerade as this release.
            if (!asset.optString("browser_download_url")
                    .startsWith("$PREFIX$tag/")) continue
            val delta = chooseAsset(
                assets, listOf("phantom-delta-from-v$installed.apkdelta")
            )?.takeIf {
                it.optString("browser_download_url").startsWith("$PREFIX$tag/") &&
                    it.optLong("size") in 92L..(asset.optLong("size") * 8L / 10L)
            }?.let {
                PhantomDeltaAsset(
                    fromVersion = installed,
                    downloadUrl = it.getString("browser_download_url"),
                    sha256 = it.getString("digest").removePrefix("sha256:")
                        .lowercase(Locale.ROOT),
                    sizeBytes = it.getLong("size")
                )
            }
            best = PhantomRelease(
                version = version,
                downloadUrl = asset.getString("browser_download_url"),
                sha256 = asset.getString("digest").removePrefix("sha256:")
                    .lowercase(Locale.ROOT),
                sizeBytes = asset.getLong("size"),
                notes = item.optString("body").take(1500),
                isBeta = prerelease,
                delta = delta
            )
        }
        return best
    }

    /** Keep only fields used to choose/verify an update; omit uploader/history payloads. */
    internal fun compactMetadata(releases: JSONArray): JSONArray = JSONArray().apply {
        for (index in 0 until releases.length()) {
            val item = releases.getJSONObject(index)
            require(item.opt("draft") is Boolean && item.opt("prerelease") is Boolean &&
                item.optString("tag_name").isNotBlank()) { "Неполные сведения о выпуске" }
            val assets = item.getJSONArray("assets")
            val kept = JSONArray()
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.getJSONObject(assetIndex)
                val name = asset.optString("name")
                if (name != UNIVERSAL_APK && !name.endsWith(".apkdelta")) continue
                kept.put(JSONObject().put("name", name).put("state", asset.optString("state"))
                    .put("browser_download_url", asset.optString("browser_download_url"))
                    .put("digest", asset.optString("digest")).put("size", asset.optLong("size")))
            }
            put(JSONObject().put("tag_name", item.getString("tag_name"))
                .put("draft", item.getBoolean("draft")).put("prerelease", item.getBoolean("prerelease"))
                .put("body", item.optString("body").take(1500)).put("assets", kept))
        }
    }

    private fun parseMetadata(raw: String): JSONArray {
        JsonInputBudget.validate(raw, maxChars = 2 * 1024 * 1024,
            maxStringChars = 2 * 1024 * 1024)
        return compactMetadata(JSONArray().put(JSONObject(raw)))
    }

    /** A broken upload is not evidence that the installed app is current.
     * Only the latest stable object is expected on either stable endpoint.
     * The beta endpoint also lists historical and unrelated prereleases. */
    internal fun checkedRelease(
        releases: JSONArray, installed: String, channel: UpdateChannel, candidates: List<String>
    ): PhantomRelease? {
        if (parts(installed) == null) throw IOException("Не удалось определить установленную версию Phantom.")
        if (candidates.isEmpty()) throw IOException("Для этого устройства нет совместимого APK.")
        var latest: String? = null
        for (index in 0 until releases.length()) {
            val item = releases.getJSONObject(index)
            val version = item.getString("tag_name").removePrefix("v")
            if (!eligibleForChannel(item.getBoolean("draft"), item.getBoolean("prerelease"),
                    version, channel)) continue
            if (latest == null || isNewer(version, latest)) latest = version
        }
        if (latest == null || (channel == UpdateChannel.STABLE && releases.length() != 1)) {
            throw IOException("Сервис обновлений не вернул сведения о подходящем выпуске.")
        }
        if (!isNewer(latest, installed)) return null
        return findAvailableRelease(releases, installed, channel, candidates)
            ?.takeIf { it.version == latest }
            ?: throw IncompleteRelease(latest)
    }

    private class IncompleteRelease(val version: String) :
        IOException("Доступна версия $version, но сведения об APK неполные. Повторите проверку позже.")

    /** Display a precise reason rather than falsely blaming the user's network. */
    internal fun checkErrorMessage(error: Throwable): String {
        val status = generateSequence(error) { it.cause }
            .filterIsInstance<PhantomHttp.HttpStatusException>().firstOrNull()?.status
        return when {
            status == 403 || status == 429 ->
                "GitHub временно ограничил проверку обновлений (HTTP $status). Повторите позже."
            status != null && status in 500..599 ->
                "Сервис обновлений GitHub временно недоступен (HTTP $status)."
            status == null -> if (error is IOException) error.message
                ?: "Не удалось получить сведения об обновлении. Проверьте сеть."
                else "Не удалось обработать сведения об обновлении. Повторите позже."
            else -> "Проверка обновлений: ошибка сервера HTTP $status."
        }
    }

    internal fun isRateLimited(error: Throwable): Boolean = generateSequence(error) { it.cause }
        .filterIsInstance<PhantomHttp.HttpStatusException>()
        .any { it.status == 403 || it.status == 429 }

    suspend fun check(context: Context):
        PhantomRelease? = withContext(Dispatchers.IO) {
        if (PersonalOta.standalone) {
            if (!PersonalOta.enrolled(context)) throw IOException(
                "Для обновлений откройте «О приложении» и нажмите «Личная бета».")
            return@withContext PersonalOta.checkForUpdate(context, xyz.wraithnet.phantom.BuildConfig.VERSION_NAME)
        }
        val channel = UpdateChannel.STABLE
        metadataMutex.lock()
        try {
            val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            val candidates = assetCandidates(Build.SUPPORTED_ABIS.toList())
            var incomplete: IncompleteRelease? = null
            // Avoid API limits for stable users. Older releases do not contain
            // this asset yet, so a 404 (or transport failure) falls back to
            // the established GitHub API and verified ETag cache below.
            try {
                return@withContext PhantomHttp.get(context, STABLE_METADATA_URL,
                    manual = true, callTimeoutMs = 15_000L) { response ->
                    val raw = response.body?.byteStream()?.use {
                        PhantomHttp.readUtf8Limited(it, 2 * 1024 * 1024)
                    } ?: error("GitHub не вернул сведения о выпуске")
                    checkedRelease(parseMetadata(raw), installed, channel, candidates)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: IncompleteRelease) {
                incomplete = error
            } catch (_: Exception) {
                // Transport or malformed manifest: retry against the release API.
            }
            val url = "$RELEASES_API/latest"
            val cache = AtomicFile(File(context.cacheDir, "ota-metadata-${channel.name.lowercase()}.json"))
            val previous = runCatching {
                val storedText = cache.openRead().use { PhantomHttp.readUtf8Limited(it, 2 * 1024 * 1024) }
                JsonInputBudget.validate(storedText, maxChars = 2 * 1024 * 1024,
                    maxStringChars = 2 * 1024 * 1024)
                val stored = JSONObject(storedText)
                require(stored.getString("url") == url)
                // Never send an ETag for a body we cannot use after a 304.
                checkedRelease(parseMetadata(stored.getString("body")), installed, channel, candidates)
                stored
            }.getOrNull()
            PhantomHttp.get(context, url, headers = buildMap {
                put("Accept", "application/vnd.github+json")
                put("User-Agent", "PhantomVPN-Android")
                previous?.optString("etag")?.takeIf { it.isNotBlank() && it.length <= 512 &&
                    it.none { char -> char.code < 32 || char.code == 127 } }
                    ?.let { put("If-None-Match", it) }
            }, acceptedStatusCodes = setOf(304)) { response ->
                val raw = if (response.code == 304) previous?.getString("body")
                    ?: error("Нет сохранённых данных обновления")
                else response.body?.byteStream()?.use { PhantomHttp.readUtf8Limited(it, 2 * 1024 * 1024) }
                    ?: error("GitHub не вернул данные обновлений")
                val releases = parseMetadata(raw)
                val selected = checkedRelease(releases, installed, channel, candidates)
                incomplete?.let { error ->
                    // A stale REST response must not hide a newer incomplete upload.
                    if (selected == null || isNewer(error.version, selected.version)) throw error
                }
                if (response.code != 304) {
                    val compact = releases.getJSONObject(0).toString()
                    val record = JSONObject().put("url", url).put("body", compact)
                        .put("etag", response.header("ETag").orEmpty()).toString()
                    var output: FileOutputStream? = null
                    try {
                        output = cache.startWrite()
                        output.write(record.toByteArray(Charsets.UTF_8))
                        cache.finishWrite(output)
                    } catch (_: IOException) { if (output != null) cache.failWrite(output) }
                }
                selected
            }
        } finally { metadataMutex.unlock() }
    }

    suspend fun download(
        context: Context,
        release: PhantomRelease,
        onProgress: (Int) -> Unit,
        onSpeed: ((Long) -> Unit)? = null,
        onStatus: ((String) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        require(channelAllows(release)) { "Обновление предназначено для другого приложения" }
        downloadVerified(context, release, onProgress, onSpeed, onStatus)
    }

    /** Only proven corruption permits discarding a cached update and falling back to the network. */
    internal suspend fun verifiedCacheHit(
        context: Context, cached: File, release: PhantomRelease,
        onProgress: (Int) -> Unit, onStatus: ((String) -> Unit)?
    ): File? {
        if (cached.isFile) {
            try {
                val started = SystemClock.elapsedRealtime()
                onStatus?.invoke("Проверяем ранее скачанный APK")
                verifyReleaseFile(context, cached, release)
                VpnEventLog.record(context, "update", "APK из кэша: получено 0 байт; " +
                    "проверка ${SystemClock.elapsedRealtime() - started} мс")
                onProgress(100)
                return cached
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: InvalidUpdateArtifact) {
                if (cached.exists() && !cached.delete())
                    throw FileSystemException(cached, reason = "Не удалось убрать повреждённый APK")
            }
        }
        return null
    }

    private suspend fun downloadVerified(
        context: Context, release: PhantomRelease, onProgress: (Int) -> Unit,
        onSpeed: ((Long) -> Unit)?, onStatus: ((String) -> Unit)?
    ): File {
        downloadMutex.lock()
        try {
            check(hasOfficialSigningCertificate(context) == true) {
                "Не удалось подтвердить подпись установленного приложения. Повторите проверку."
            }
            val cached = cachedApk(context, release)
            val directory = cached.parentFile!!
            synchronized(cacheOwnershipLock) {
                OtaStorageBudget.prune(directory, protectedCacheNames(context, release))
            }
            verifiedCacheHit(context, cached, release, onProgress, onStatus)?.let { return it }
            // Retry complete bytes before any network request, even if a newer
            // metadata response no longer advertises a delta for this base.
            val patch = release.delta
            val checking = File(directory, checkingName(release))
            val temp = File(directory, fullPartName(release))
            val candidates = recoveryNames(release).map { File(directory, it) } +
                listOfNotNull(temp.takeIf { it.isFile && it.length() == release.sizeBytes })
            for (saved in candidates) {
                if (!saved.isFile) continue
                if (saved != checking && !saved.renameTo(checking))
                    throw FileSystemException(saved, checking, "Не удалось подготовить APK")
                try {
                    onStatus?.invoke("Проверяем ранее скачанный APK")
                    verifyReleaseFile(context, checking, release)
                    PhantomDelta.publishVerifiedFile(checking, cached)
                    patch?.let {
                        val name = "delta-${release.version}-${it.sha256.take(16)}.apkdelta"
                        File(directory, name).delete()
                        File(directory, "$name.part").delete()
                    }
                    onProgress(100)
                    return cached
                } catch (_: InvalidUpdateArtifact) {
                    if (!checking.delete()) throw FileSystemException(checking, reason = "Не удалось убрать повреждённый APK")
                }
            }
            if (patch != null) {
                try {
                    onStatus?.invoke("Загружаем только изменения")
                    return downloadAndApplyDelta(context, release, patch,
                        onProgress, onSpeed, onStatus)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (network: DeltaNetworkFailure) {
                    // A temporary outage is not a bad patch. Keep the partial
                    // download and resume it, without silently transferring 170 MB.
                    throw network
                } catch (error: Exception) {
                    if (isStorageFailure(error)) throw storageError(context, error,
                        storageRequired(context, release, 0L, true))
                    if (isLocalFileFailure(error)) throw error
                    if (error !is IllegalArgumentException && error !is IOException) throw error
                    // Never install an unverified patch or require the user to
                    // manually recover; download the signed full APK instead.
                    VpnEventLog.record(context, "update",
                        "Delta пропущена: ${error.javaClass.simpleName}; полный APK")
                    onStatus?.invoke("Полная загрузка — патч не подошёл")
                    onProgress(0)
                }
            }
            val personalHeaders = if (release.isPersonal)
                PersonalOta.downloadHeaders(context, release) else emptyMap()
            require((release.isPersonal || release.downloadUrl.startsWith(PREFIX)) &&
                release.sha256.matches(Regex("[a-f0-9]{64}"))) {
                "Источник обновления не прошёл проверку"
            }
            val size = release.sizeBytes
            require(size in 1025L..(250L * 1024 * 1024)) {
                "Размер APK в данных релиза недостоверен"
            }
            val target = cached
            // Hash-qualified cache avoids mixing different version or asset content.
            if (temp.length() > size && !temp.delete())
                throw FileSystemException(temp, reason = "Не удалось убрать повреждённую загрузку")
            val required = storageRequired(context, release, (size - temp.length()).coerceAtLeast(0), false)
            OtaStorageBudget.requireAvailable(directory, required)
            val startedAt = SystemClock.elapsedRealtime()
            var attempts = 0
            var lastProgress = -1
            var transferred = 0L
            var lastSpeedUpdate = 0L
            val job = currentCoroutineContext()
            try {
                onProgress((100L * temp.length() / size).toInt().coerceIn(0, 100))
                for (attempt in 0 until 4) {
                    job.ensureActive()
                    val offset = temp.length()
                    if (offset == size) break
                    try {
                        PhantomHttp.get(
                            context = context,
                            url = release.downloadUrl,
                            headers = OtaDownloadResponse.headers(offset) + personalHeaders,
                            allowRedirects = !release.isPersonal,
                            callTimeoutMs = 0L,
                        ) { response ->
                            OtaDownloadResponse.write(response, temp, offset, size,
                                ensureActive = { job.ensureActive() }) { received, total ->
                                transferred += received
                                val progress = (100L * total / size).toInt()
                                if (progress != lastProgress) {
                                    onProgress(progress)
                                    lastProgress = progress
                                }
                                val elapsed = SystemClock.elapsedRealtime() - startedAt
                                if (elapsed > 1000L && elapsed - lastSpeedUpdate >= 1000L) {
                                    onSpeed?.invoke(1000L * transferred / elapsed)
                                    lastSpeedUpdate = elapsed
                                }
                            }
                        }
                        // A clean EOF before the declared length can happen
                        // through a temporarily truncated network response.
                        if (temp.length() == size) break
                        attempts++
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (error: IOException) {
                        if (isStorageFailure(error)) throw storageError(context, error, required)
                        if (isLocalFileFailure(error)) throw error
                        if (error is PhantomHttp.HttpStatusException && error.status == 416 && offset > 0L) {
                            if (!temp.delete()) throw FileSystemException(temp,
                                reason = "Не удалось начать загрузку заново")
                        }
                        attempts++
                        if (attempt == 3) throw error
                    }
                    if (attempt < 3) delay(600L * (attempt + 1))
                }
                if (temp.length() != size) throw IOException(
                    "Загрузка прервана: сохранено " + temp.length() + " из " + size + " байт")
                val downloadedAt = SystemClock.elapsedRealtime()
                onStatus?.invoke("Проверяем APK и официальную подпись")
                // Hash the complete file, including the recovered prefix;
                // a partial/CDN corruption can never reach PackageInstaller.
                val actual = MessageDigest.getInstance("SHA-256")
                temp.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        job.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        actual.update(buffer, 0, read)
                    }
                }
                val hash = actual.digest().joinToString("") {
                    (it.toInt() and 0xff).toString(16).padStart(2, '0')
                }
                requireArtifact(hash == release.sha256) {
                    "Контрольная сумма APK не совпадает"
                }
                // Some Android package parsers require an .apk suffix for signing info.
                // Keep unverified bytes separate from the installable cache entry.
                if (!temp.renameTo(checking)) throw FileSystemException(temp, checking, "Не удалось подготовить APK")
                verifyApk(context, checking, release)
                PhantomDelta.publishVerifiedFile(checking, target)
                onProgress(100)
                VpnEventLog.record(context, "update",
                    "APK: получено $transferred байт; загрузка ${downloadedAt - startedAt} мс; " +
                        "проверка ${SystemClock.elapsedRealtime() - downloadedAt} мс; повторы: $attempts")
                return target
            } catch (error: Exception) {
                // On a transport error keep the hash-qualified partial asset
                // so the next attempt may resume safely using HTTP Range.
                if (error is InvalidUpdateArtifact) {
                    checking.delete()
                    temp.delete()
                }
                VpnEventLog.record(context, "update",
                    "Ошибка; скачано ${temp.length() / 1048576} из ${size / 1048576} МиБ; " +
                        "тип: ${error.javaClass.simpleName}")
                throw error
            }
        } finally {
            downloadMutex.unlock()
        }
    }

    /** Download the small verified patch and reconstruct the signed release APK
     * from the currently installed base.apk. Any mismatch falls back to the
     * existing full download, with no user intervention.
     */
    private suspend fun downloadAndApplyDelta(
        context: Context,
        release: PhantomRelease,
        delta: PhantomDeltaAsset,
        onProgress: (Int) -> Unit,
        onSpeed: ((Long) -> Unit)?,
        onStatus: ((String) -> Unit)?
    ): File {
        require(delta.fromVersion == context.packageManager
            .getPackageInfo(context.packageName, 0).versionName) {
            "Этот патч предназначен для другой версии"
        }
        require(delta.downloadUrl.startsWith(PREFIX) &&
            delta.sha256.matches(Regex("[a-f0-9]{64}")) &&
            delta.sizeBytes in 92L until release.sizeBytes * 8L / 10L) {
            "Неверные сведения пакета изменений"
        }
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val patchFile = File(directory,
            "delta-${release.version}-${delta.sha256.take(16)}.apkdelta")
        val patchPart = File(directory, patchFile.name + ".part")
        val reconstructed = File(directory, reconstructedName(release))
        val target = cachedApk(context, release)
        val job = currentCoroutineContext()
        val operationStarted = SystemClock.elapsedRealtime()
        var transferredBytes = 0L

        fun verifiedPatch(file: File): Boolean = file.length() == delta.sizeBytes &&
            PhantomDelta.sha256(file).joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            } == delta.sha256

        // A complete part can survive process death just before rename.
        if (!patchFile.isFile && verifiedPatch(patchPart)) {
            PhantomDelta.publishVerifiedFile(patchPart, patchFile)
        }
        val required = storageRequired(context, release,
            if (verifiedPatch(patchFile)) 0L else (delta.sizeBytes - patchPart.length()).coerceAtLeast(0), true)
        OtaStorageBudget.requireAvailable(directory, required)
        if (!verifiedPatch(patchFile)) {
            patchFile.delete()
            var lastError: Exception? = null
            for (attempt in 0 until 3) {
                job.ensureActive()
                if (patchPart.length() >= delta.sizeBytes) patchPart.delete()
                val offset = patchPart.length()
                try {
                    val started = SystemClock.elapsedRealtime()
                    var transferred = 0L
                    var lastProgress = -1
                    var lastSpeedUpdate = 0L
                    PhantomHttp.get(context, delta.downloadUrl,
                        headers = OtaDownloadResponse.headers(offset), callTimeoutMs = 0L) { response ->
                        OtaDownloadResponse.write(response, patchPart, offset, delta.sizeBytes,
                            ensureActive = { job.ensureActive() }) { read, received ->
                            transferred += read
                            transferredBytes += read
                            val progress = (received * 65 / delta.sizeBytes).toInt().coerceIn(0, 65)
                            if (progress != lastProgress) {
                                onProgress(progress)
                                lastProgress = progress
                            }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (elapsed > 1000 && elapsed - lastSpeedUpdate >= 1000) {
                                onSpeed?.invoke(transferred * 1000L / elapsed)
                                lastSpeedUpdate = elapsed
                            }
                        }
                    }
                    if (patchPart.length() != delta.sizeBytes) throw IOException("Пакет изменений скачан не полностью")
                    require(verifiedPatch(patchPart)) {
                        "SHA-256 пакета изменений не совпадает"
                    }
                    PhantomDelta.publishVerifiedFile(patchPart, patchFile)
                    lastError = null
                    break
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    if (isStorageFailure(error)) throw storageError(context, error, required)
                    if (isLocalFileFailure(error)) throw error
                    lastError = error
                    if (error is PhantomHttp.HttpStatusException && error.status == 416 && offset > 0L) {
                        if (!patchPart.delete()) throw FileSystemException(patchPart,
                            reason = "Не удалось начать загрузку патча заново")
                        if (attempt < 2) continue
                    }
                    if (error !is IOException || patchPart.length() >= delta.sizeBytes) patchPart.delete()
                    if (!retryDeltaAfter(error)) break
                    if (attempt < 2) delay((attempt + 1) * 650L)
                }
            }
            if (lastError != null) {
                if (retryDeltaAfter(lastError)) throw DeltaNetworkFailure(lastError)
                throw lastError
            }
        }

        val downloadedAt = SystemClock.elapsedRealtime()
        var reconstructedAt = downloadedAt
        var verifiedReconstruction = false
        try {
            withContext(Dispatchers.IO) {
                onStatus?.invoke("Восстанавливаем APK из изменений")
                PhantomDelta.reconstruct(
                    installedApk = File(context.applicationInfo.sourceDir),
                    patchFile = patchFile,
                    targetFile = reconstructed,
                    expectedTargetSha256 = release.sha256,
                    expectedTargetLength = release.sizeBytes,
                    onProgress = onProgress,
                    ensureActive = { job.ensureActive() }
                )
                reconstructedAt = SystemClock.elapsedRealtime()
                verifiedReconstruction = true // PhantomDelta checked the complete SHA and synced the file.
                onStatus?.invoke("Проверяем APK и официальную подпись")
                verifyApk(context, reconstructed, release)
                PhantomDelta.publishVerifiedFile(reconstructed, target)
            }
            onProgress(100)
            VpnEventLog.record(context, "update",
                "Delta OTA: получено $transferredBytes байт; загрузка ${downloadedAt - operationStarted} мс; " +
                    "восстановление ${reconstructedAt - downloadedAt} мс; " +
                    "проверка ${SystemClock.elapsedRealtime() - reconstructedAt} мс; SHA-256 и подпись верны")
            patchFile.delete()
            return target
        } catch (error: InvalidUpdateArtifact) {
            reconstructed.delete()
            throw error
        } finally {
            if (!verifiedReconstruction) reconstructed.delete()
            patchPart.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(context: Context, file: File, release: PhantomRelease) {
        val pm = context.packageManager
        val candidate = OtaSignatures.archive(pm, file)
            ?: error("Android не смог прочитать APK. Повторите проверку, файл сохранён.")
        val installed = OtaSignatures.installed(context)
            ?: error("Android не смог прочитать данные приложения. Повторите проверку.")
        val archive = candidate.info
        val current = installed.info
        requireArtifact(archive.packageName == context.packageName) {
            "Идентификатор приложения в APK не совпадает"
        }
        requireArtifact(archive.versionName == release.version) {
            "Версия APK не совпадает с опубликованным обновлением"
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode
            else archive.versionCode.toLong()
        val installedCode = if (Build.VERSION.SDK_INT >= 28) current.longVersionCode
            else current.versionCode.toLong()
        requireArtifact(!release.isPersonal || archiveCode == release.personalCode) {
            "Код версии APK не совпадает с личным обновлением"
        }
        requireArtifact(archiveCode > installedCode) {
            "Скачанная версия не новее установленной"
        }
        check(installed.signers.isNotEmpty() && candidate.signers.isNotEmpty()) {
            "Android не вернул сертификат. Повторите проверку. Удалять приложение не нужно."
        }
        check(OtaSignatures.status(installed.signers) == OtaSignatures.Status.OFFICIAL_KEY) {
            "Подпись установленного приложения отличается от официальной."
        }
        requireArtifact(candidate.signers == installed.signers) {
            "Подпись скачанного APK не прошла проверку. Установка отменена. Скачайте обновление заново."
        }
    }

    private fun installPrefs(context: Context) =
        context.getSharedPreferences("phantom_ota_install", Context.MODE_PRIVATE)

    internal val installerRecordLock = Any()

    private fun installerRecord(context: Context): JSONObject? = runCatching {
        installPrefs(context).getString("installer_record", null)?.let(::JSONObject)
    }.getOrNull()

    internal fun recordedInstallerSession(context: Context): Int? =
        installerRecord(context)?.optInt("sessionId", -1)?.takeIf { it >= 0 }

    private fun recordMatchesRelease(record: JSONObject?, release: PhantomRelease): Boolean =
        record != null && record.optString("version") == release.version &&
            record.optString("sha256").equals(release.sha256, ignoreCase = true)

    internal fun matchesInstallerSession(record: JSONObject?, sessionId: Int, release: PhantomRelease): Boolean =
        sessionId >= 0 && record?.optInt("sessionId", -1) == sessionId && recordMatchesRelease(record, release)

    internal fun acceptsInstallerResult(recordSessionId: Int?, platformSessionId: Int?, requestedSessionId: Int?): Boolean {
        if (recordSessionId == null) return requestedSessionId == null
        if (requestedSessionId != null && requestedSessionId != recordSessionId) return false
        return (platformSessionId ?: requestedSessionId) == recordSessionId
    }

    internal fun pendingInstallMatches(current: String?, expected: String?): Boolean =
        expected == null || current == expected

    private fun pendingInstallMatches(context: Context, expected: String?): Boolean =
        pendingInstallMatches(installPrefs(context).getString("permission_request", null), expected)

    fun clearPendingInstall(context: Context) = clearPendingInstall(context, expected = null)

    private fun clearPendingInstall(context: Context, expected: String?) {
        synchronized(installerRecordLock) {
            if (pendingInstallMatches(context, expected)) {
                installPrefs(context).edit().remove("permission_request").apply()
            }
        }
    }

    internal fun supersedesPending(current: String, release: PhantomRelease): Boolean = runCatching {
        val record = JSONObject(current)
        recordMatchesRelease(record, release) || isNewer(release.version, record.getString("version"))
    }.getOrDefault(false)

    private fun handOffInstall(context: Context, release: PhantomRelease, expected: String?,
        open: () -> Boolean): Boolean = synchronized(installerRecordLock) {
        val current = installPrefs(context).getString("permission_request", null)
        if (!pendingInstallMatches(current, expected) || !open()) return@synchronized false
        if (current != null && (expected != null || supersedesPending(current, release))) {
            clearPendingInstall(context, current)
        }
        true
    }

    private fun savePendingInstall(context: Context, release: PhantomRelease) {
        val record = JSONObject().put("version", release.version)
            .put("sha256", release.sha256).put("size", release.sizeBytes)
            .put("beta", release.isBeta).put("personal", release.isPersonal)
            .put("personalCode", release.personalCode)
            .put("requestId", java.util.UUID.randomUUID().toString()).toString()
        synchronized(installerRecordLock) {
            check(installPrefs(context).edit().putString("permission_request", record).commit()) {
                "Не удалось сохранить состояние установки"
            }
        }
    }

    private fun recordInstallerStart(context: Context, release: PhantomRelease, sessionId: Int? = null) {
        xyz.wraithnet.phantom.service.UpdateRecovery.stage(context, release.version)
        val record = JSONObject().put("version", release.version).put("sha256", release.sha256)
            .put("size", release.sizeBytes).apply { sessionId?.let { put("sessionId", it) } }.toString()
        synchronized(installerRecordLock) {
            check(installPrefs(context).edit().putString("installer_record", record)
                .putLong("installer_started", System.currentTimeMillis()).commit()) {
                "Не удалось сохранить состояние установки"
            }
        }
    }

    /** Resume only a previously verified, explicitly requested update. */
    suspend fun resumePendingInstall(context: Context): Boolean = withContext(Dispatchers.IO) {
        val raw = installPrefs(context).getString("permission_request", null) ?: return@withContext false
        if (!context.packageManager.canRequestPackageInstalls()) return@withContext false
        val release = try {
            val record = JSONObject(raw)
            val version = record.getString("version")
            val hash = record.getString("sha256")
            val personal = record.optBoolean("personal")
            val url = if (personal) PersonalOta.apk(hash) else "$PREFIX" + "v$version/$UNIVERSAL_APK"
            PhantomRelease(version, url, hash, record.getLong("size"), "", record.getBoolean("beta"),
                isPersonal = personal, personalCode = if (personal) record.getLong("personalCode") else null)
                .also { cacheName(it) }
        } catch (_: Exception) {
            clearPendingInstall(context, expected = raw)
            return@withContext false
        }
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        if (!isNewer(release.version, installed) || !channelAllows(release)) {
            clearPendingInstall(context, expected = raw)
            return@withContext false
        }
        val file = cachedApk(context, release)
        if (!file.isFile) {
            clearPendingInstall(context, expected = raw)
            return@withContext false
        }
        openInstaller(context, file, release,
            allowPermissionPrompt = true, requireIdleVpn = false, pendingRequest = raw)
    }

    /** Never treat an orphaned committed Android session as an installation success. */
    internal fun shouldRestageOrphanedInstallSession(
        recoveredConfirmation: Boolean,
        installerActive: Boolean,
        appInForeground: Boolean,
        promptAllowed: Boolean,
    ): Boolean = !recoveredConfirmation && !installerActive && appInForeground && promptAllowed

    /** Use the platform self-update API, falling back to its normal installer.
     * The OS decides whether confirmation is required; never bypass it.
     */
    suspend fun openInstaller(context: Context, apk: File, release: PhantomRelease,
        allowPermissionPrompt: Boolean = true, requireIdleVpn: Boolean = false): Boolean =
        openInstaller(context, apk, release, allowPermissionPrompt, requireIdleVpn, pendingRequest = null)

    private suspend fun openInstaller(context: Context, apk: File, release: PhantomRelease,
        allowPermissionPrompt: Boolean, requireIdleVpn: Boolean,
        pendingRequest: String?): Boolean = withContext(Dispatchers.IO) {
        // Pin before waiting for another installer. A concurrent download may
        // prune old cache entries, but must not delete this verified candidate.
        synchronized(cacheOwnershipLock) {
            installingCacheNames[apk.name] = (installingCacheNames[apk.name] ?: 0) + 1
        }
        var locked = false
        try {
            installMutex.lock()
            locked = true
            if (!pendingInstallMatches(context, pendingRequest)) return@withContext false
            require(channelAllows(release)) { "Канал обновлений изменён" }
            verifyReleaseFile(context, apk, release)
            if (requireIdleVpn && !automaticInstallAllowed(context)) return@withContext false
            if (!context.packageManager.canRequestPackageInstalls()) {
                if (allowPermissionPrompt) {
                    if (pendingRequest == null) savePendingInstall(context, release)
                    withContext(Dispatchers.Main) {
                        if (PhantomUpdateInstallReceiver.isForeground &&
                            pendingInstallMatches(context, pendingRequest)) context.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + context.packageName))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
                return@withContext false
            }
            OtaStorageBudget.requireAvailable(context.cacheDir,
                storageRequired(context, release, 0L, false, apk))
            if (Build.VERSION.SDK_INT >= 31) {
                val installer = context.packageManager.packageInstaller
                var sessionId = -1
                try {
                    // Do not stage a second copy while Android is processing one.
                    val committed = installer.mySessions.filter {
                        it.appPackageName == context.packageName && it.isCommitted
                    }
                    val record = installerRecord(context)
                    val matching = committed.firstOrNull { matchesInstallerSession(record, it.sessionId, release) }
                    val existing = matching ?: committed.firstOrNull { it.isActive } ?: committed.firstOrNull()
                    if (existing != null) {
                        // A delayed permission callback cannot displace another
                        // release which Android is still processing.
                        if (pendingRequest != null && matching == null) return@withContext false
                        val recovered = if (matching != null && allowPermissionPrompt &&
                            PhantomUpdateInstallReceiver.isForeground) {
                            withContext(Dispatchers.Main) {
                                handOffInstall(context, release, pendingRequest) {
                                    if (!PhantomUpdateInstallReceiver.isForeground) return@handOffInstall false
                                    PhantomUpdateInstallReceiver.openSessionConfirmation(context, matching.sessionId) ||
                                        runCatching {
                                            val intent = matching.createDetailsIntent()
                                                ?: return@runCatching false
                                            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            true
                                        }.getOrDefault(false)
                                }
                            }
                        } else false
                        if (recovered) return@withContext true
                        if (!pendingInstallMatches(context, pendingRequest)) return@withContext false
                        val foreground = PhantomUpdateInstallReceiver.isForeground
                        if (!allowPermissionPrompt || !foreground) {
                            // No Activity is available in the background. Do not
                            // claim installation has succeeded or stage a rival APK.
                            if (allowPermissionPrompt && pendingRequest == null) savePendingInstall(context, release)
                            return@withContext false
                        }
                        // A committed but inactive session with no recoverable
                        // confirmation (e.g. after process death) blocks all retries.
                        // Abandon it before staging a fresh session from the already
                        // verified APK. Never bypass the Android confirmation.
                        val canRestage = committed.size == 1 && shouldRestageOrphanedInstallSession(
                            recovered, existing.isActive, foreground, allowPermissionPrompt)
                        val abandoned = canRestage && runCatching {
                            installer.abandonSession(existing.sessionId)
                            true
                        }.getOrDefault(false)
                        if (!abandoned) {
                            PhantomUpdateInstallReceiver.installError.value =
                                "Android уже обрабатывает установку. Завершите её и повторите обновление."
                            return@withContext false
                        }
                        VpnEventLog.record(context, "update",
                            "Потерянное подтверждение Android: установка будет создана заново")
                    }
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                        setAppPackageName(context.packageName)
                        setSize(apk.length())
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                    sessionId = installer.createSession(params)
                    val job = currentCoroutineContext()
                    installer.openSession(sessionId).use { session ->
                        session.openWrite("base.apk", 0, apk.length()).use { output ->
                            apk.inputStream().use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    job.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                            }
                            session.fsync(output)
                        }
                        job.ensureActive()
                        require(channelAllows(release)) { "Канал обновлений изменён" }
                        if (requireIdleVpn && !automaticInstallAllowed(context)) throw AutomaticInstallDeferred()
                        val submitted = handOffInstall(context, release, pendingRequest) {
                            recordInstallerStart(context, release, sessionId)
                            val callback = Intent(context, PhantomUpdateInstallReceiver::class.java)
                                .setAction(PhantomUpdateInstallReceiver.ACTION_RESULT)
                                .putExtra(PhantomUpdateInstallReceiver.EXTRA_REQUESTED_SESSION_ID, sessionId)
                            val pending = PendingIntent.getBroadcast(context, sessionId, callback,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                            session.commit(pending.intentSender)
                            true
                        }
                        if (!submitted) {
                            runCatching { installer.abandonSession(sessionId) }
                            return@withContext false
                        }
                    }
                    return@withContext true
                } catch (_: AutomaticInstallDeferred) {
                    if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
                    return@withContext false
                } catch (cancel: CancellationException) {
                    if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
                    throw cancel
                } catch (error: Exception) {
                    if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
                    if (isStorageFailure(error)) throw storageError(context, error,
                        storageRequired(context, release, 0L, false, apk))
                    val noCommittedSession = runCatching {
                        installer.mySessions.none { it.appPackageName == context.packageName && it.isCommitted }
                    }.getOrDefault(false)
                    if (!noCommittedSession) return@withContext false
                }
            }
            if (requireIdleVpn) return@withContext false
            currentCoroutineContext().ensureActive()
            require(channelAllows(release)) { "Канал обновлений изменён" }
            if (!pendingInstallMatches(context, pendingRequest)) return@withContext false
            if (!PhantomUpdateInstallReceiver.isForeground) {
                if (allowPermissionPrompt && pendingRequest == null) savePendingInstall(context, release)
                return@withContext false
            }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", apk)
            withContext(Dispatchers.Main) {
                handOffInstall(context, release, pendingRequest) {
                    if (!PhantomUpdateInstallReceiver.isForeground) return@handOffInstall false
                    recordInstallerStart(context, release)
                    context.startActivity(Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    true
                }
            }
        } finally {
            if (locked) installMutex.unlock()
            synchronized(cacheOwnershipLock) {
                val remaining = (installingCacheNames[apk.name] ?: 1) - 1
                if (remaining == 0) installingCacheNames.remove(apk.name)
                else installingCacheNames[apk.name] = remaining
            }
        }
    }
}
