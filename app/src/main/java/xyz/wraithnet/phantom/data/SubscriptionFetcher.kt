package xyz.wraithnet.phantom.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import android.os.Build
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import xyz.wraithnet.phantom.BuildConfig

data class DownloadedSubscription(
    val body: String,
    val title: String? = null,
    val updateIntervalSeconds: Long? = null,
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expiresAt: Long? = null,
    val announcement: String? = null,
    val supportUrl: String? = null,
    val webPageUrl: String? = null,
    val accountTitle: String? = null,
)

object SubscriptionFetcher {
    private const val PHANTOM_SUBSCRIPTIONS_HOST = "sub2.wraithnet.xyz"
    internal const val PHANTOM_ORIGIN = "https://$PHANTOM_SUBSCRIPTIONS_HOST"
    private val shortId = Regex("[A-Za-z0-9_-]{1,64}")

    private fun firstPartyPath(url: HttpUrl): Boolean =
        url.isHttps && url.host == PHANTOM_SUBSCRIPTIONS_HOST && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() &&
            shortId.matches(url.pathSegments.first()) &&
            (url.pathSegments.dropLastWhile(String::isEmpty).let {
                it.size == 1 || it.size == 2 && it[1] == "json"
            })

    internal fun usesProviderJson(url: String): Boolean =
        url.toHttpUrlOrNull()?.let(::firstPartyPath) == true

    internal fun requestUrl(source: String): String {
        val url = source.toHttpUrl()
        if (!firstPartyPath(url)) return source
        // Remnawave's explicit format route delivers the provider's Xray
        // templates and keeps Phantom's own User-Agent and device identity.
        return url.newBuilder().encodedPath("/${url.pathSegments.first()}/json").build().toString()
    }

    internal suspend fun download(
        context: Context,
        url: String,
        hwid: String,
        previous: Subscription? = null,
        vpnRoute: ActiveVpnSubscriptionProxy.Route? = null,
        manual: Boolean = false,
        summary: SubscriptionParser.ImportSummary? = null,
    ): DownloadedSubscription {
        val headers = mapOf(
            "User-Agent" to "Phantom/${BuildConfig.VERSION_NAME}",
            "x-hwid" to hwid,
            "x-device-os" to "Android",
            "x-device-model" to Build.MODEL,
            "x-ver-os" to (Build.VERSION.RELEASE ?: "unknown"),
            "Accept" to "application/json, text/plain;q=0.9, */*;q=0.1",
        )
        withContext(Dispatchers.IO) { SubscriptionRefresh.requireCurrent(context, vpnRoute) }
        val primary = PhantomHttp.get(context, requestUrl(url), headers,
            callTimeoutMs = if (manual) 15_000L else 60_000L, vpnRoute = vpnRoute, manual = manual
        ) { response -> readSubscription(response, url, previous) }
        val source = url.toHttpUrl()
        val saved = previous?.takeIf { it.source == url }
        val links = withContext(Dispatchers.Default) { SubscriptionParser.parseFeed(primary.body, null, saved != null, summary).servers }
        val names = links.map { it.name }
        val savedJson = saved?.servers?.any { it.scheme == "xray" } == true
        val duplicates = names.toSet().size != names.size
        val canNegotiate = !usesProviderJson(url) && source.isHttps &&
            source.pathSegments.lastOrNull { it.isNotBlank() } !in listOf(null, "json") &&
            links.none { it.scheme == "xray" } && (!duplicates || savedJson)
        val candidate = source.newBuilder().encodedPath(source.encodedPath.trimEnd('/') + "/json").build()
        val full = if (!canNegotiate) null else try {
            withContext(Dispatchers.IO) { SubscriptionRefresh.requireCurrent(context, vpnRoute) }
            PhantomHttp.get(context, candidate.toString(), headers, callTimeoutMs = 4_000L,
                vpnRoute = vpnRoute, manual = true, allowRedirects = false) { response ->
                val body = response.body?.byteStream()?.use {
                    PhantomHttp.readUtf8Limited(it, JsonInputBudget.PROFILE_BYTES)
                } ?: return@get null
                ProviderSubscriptionFormat.matchingJson(body, names, saved) {
                    VpnProfilePreflight.validateSubscription(it, saved)
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: java.io.IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (full == null) withContext(Dispatchers.Default) {
            require(!canNegotiate || !duplicates || !savedJson) {
                "Не удалось подтвердить JSON-профили с одинаковыми именами. Сохранённая подписка оставлена без изменений."
            }
            ProviderSubscriptionFormat.requirePreserved(saved, links)
            VpnProfilePreflight.validateSubscription(links, saved)
        }
        withContext(Dispatchers.IO) { SubscriptionRefresh.requireCurrent(context, vpnRoute) }
        return if (full != null) primary.copy(body = full) else primary
    }

    internal fun matchingProviderJson(body: String, names: List<String>, previous: Subscription? = null): String? =
        ProviderSubscriptionFormat.matchingJson(body, names, previous)

    internal fun readSubscription(response: okhttp3.Response, url: String,
        previous: Subscription?): DownloadedSubscription {
        val bytes = response.body?.byteStream() ?: error("Пустой ответ сервера подписки")
        val body = bytes.use { PhantomHttp.readUtf8Limited(it, JsonInputBudget.PROFILE_BYTES) }
        require(body.isNotBlank()) { "Сервер вернул пустую подписку" }
        JsonInputBudget.validate(body)
        if (usesProviderJson(url)) {
            // An error page or a list of share links must not replace the
            // saved JSON subscription and silently discard routing.
            val parsed = runCatching { JSONArray(body.trimStart().removePrefix("\uFEFF")) }.getOrNull()
            require(parsed != null && parsed.length() > 0 && (0 until parsed.length()).all {
                (parsed.optJSONObject(it)?.optJSONArray("outbounds")?.length() ?: 0) > 0
            }) { "Сервер не вернул профили Xray JSON" }
        }
        val normalized = body.trim().removePrefix("\uFEFF").trimStart()
        val decoded = if (normalized.startsWith('[') || normalized.startsWith('{')) normalized
            else SubscriptionParser.decodeIfBase64(normalized)
        val inline = SubscriptionHeaders.inline(decoded)
        fun field(name: String): String? = response.header(name) ?: inline[name]
        val usage = field("subscription-userinfo")
        return DownloadedSubscription(
            body = decoded,
            title = SubscriptionHeaders.decodeTitle(field("profile-title")),
            updateIntervalSeconds = SubscriptionRefreshTiming.providerIntervalSeconds(
                field("profile-update-interval")),
            uploadBytes = SubscriptionHeaders.userInfo(usage, "upload"),
            downloadBytes = SubscriptionHeaders.userInfo(usage, "download"),
            totalBytes = SubscriptionHeaders.userInfo(usage, "total"),
            expiresAt = SubscriptionHeaders.userInfo(usage, "expire") ?: previous?.expiresAt,
            announcement = if (field("announce") == null) previous?.announcement
                else SubscriptionHeaders.decodeAnnouncement(field("announce")),
            supportUrl = if (response.header("support-url") == null) previous?.supportUrl
                else SubscriptionHeaders.safeHttpUrl(response.header("support-url")),
            webPageUrl = if (response.header("profile-web-page-url") == null) previous?.webPageUrl
                else SubscriptionHeaders.safeHttpUrl(response.header("profile-web-page-url")),
            accountTitle = if (usesProviderJson(url))
                SubscriptionHeaders.decodeAccountTitle(response.header("x-phantom-profile-name"))
                    ?: previous?.accountTitle
                else null,
        )
    }
}
