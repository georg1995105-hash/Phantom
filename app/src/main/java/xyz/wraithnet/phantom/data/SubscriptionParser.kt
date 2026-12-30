package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object SubscriptionParser {
    fun parse(input: String, title: String? = null): Subscription =
        parseFeed(input, title, false)

    /** Ephemeral counts only. No rejected URLs, credentials or provider text in notices. */
    internal class ImportSummary {
        var unsupported = 0
        var malformed = 0

        fun message(accepted: Int): String {
            if (unsupported == 0 && malformed == 0) return "Подписка добавлена"
            return "Добавлено серверов — $accepted. Пропущено неподдерживаемых ссылок — $unsupported, повреждённых — $malformed."
        }
    }

    internal fun parseFeed(input: String, title: String?, refreshing: Boolean,
        summary: ImportSummary? = null): Subscription {
        require(input.length <= JsonInputBudget.PROFILE_BYTES &&
            Utf8Size.of(input) <= JsonInputBudget.PROFILE_BYTES) { "Подписка слишком большая" }
        val normalized = input.trim().removePrefix("\uFEFF").trimStart()
        require(normalized.isNotEmpty()) { "Вставьте ссылку или конфигурацию" }

        val decoded = decodeIfBase64(normalized)
        JsonInputBudget.validate(decoded)
        val metadata = SubscriptionHeaders.inline(decoded)
        fun hasPlugin(line: String) = runCatching { ShareLinkCodec.hasShadowsocksPlugin(line) }.getOrDefault(false)
        fun entry(line: String, index: Int): ServerProfile? {
            val server = parseLink(line, index)
            if (summary != null && server == null && !line.startsWith('#')) {
                val scheme = line.substringBefore(":", "").lowercase()
                if (scheme == "ss" && hasPlugin(line)) summary.unsupported++
                else if (scheme in supported) summary.malformed++
                else if (line.contains("://")) summary.unsupported++
            }
            // Initial imports may skip malformed siblings. During refresh a
            // damaged supported entry must not silently delete a saved route.
            require(!refreshing || server != null || line.substringBefore(":", "").lowercase() !in supported) {
                "Повреждённая ссылка сервера. Сохранённая подписка оставлена без изменений."
            }
            if (refreshing && server != null && server.scheme !in SingBoxBridgeConfig.schemes &&
                server.scheme !in setOf("ss", "vmess")) {
                XrayConfigBuilder.shareOutbound(server)
            }
            return server
        }
        fun arrayEntry(value: Any?, index: Int): ServerProfile? {
            require(!refreshing || value is String && value.isNotBlank()) {
                "Повреждённая запись подписки"
            }
            return (value as? String)?.let { entry(it.trim(), index) }
        }
        val servers = when {
            decoded.startsWith("[") -> parseJsonArray(JSONArray(decoded), ::arrayEntry)
            decoded.startsWith("{") -> parseJsonObject(JSONObject(decoded), ::arrayEntry)
            else -> parseLinks(decoded, ::entry)
        }
        require(servers.isNotEmpty()) {
            if (decoded.startsWith("ss://", ignoreCase = true) && hasPlugin(decoded))
                "Плагины Shadowsocks пока не поддерживаются"
            else if (decoded.lineSequence().any { it.trimStart().startsWith("proxies:") ||
                    it.trimStart().startsWith("proxy-groups:") })
                "Формат Clash YAML не поддерживается. Запросите Xray JSON или список ссылок."
            else "Не найдено ни одного поддерживаемого сервера"
        }
        require(servers.size <= 5000) { "В одной подписке поддерживается не более 5000 серверов" }

        return Subscription(
            id = UUID.randomUUID().toString(),
            title = title ?: SubscriptionHeaders.decodeTitle(metadata["profile-title"]) ?: inferTitle(servers),
            source = normalized,
            servers = servers,
            updateIntervalSeconds = SubscriptionRefreshTiming.providerIntervalSeconds(metadata["profile-update-interval"]) ?: 3600,
            announcement = SubscriptionHeaders.decodeAnnouncement(metadata["announce"]),
            uploadBytes = SubscriptionHeaders.userInfo(metadata["subscription-userinfo"], "upload"),
            downloadBytes = SubscriptionHeaders.userInfo(metadata["subscription-userinfo"], "download"),
            totalBytes = SubscriptionHeaders.userInfo(metadata["subscription-userinfo"], "total"),
            expiresAt = SubscriptionHeaders.userInfo(metadata["subscription-userinfo"], "expire"),
        )
    }

    private fun parseLinks(input: String, entry: (String, Int) -> ServerProfile?): List<ServerProfile> = buildList {
        input.lineSequence().map(String::trim).filter(String::isNotEmpty)
            .forEachIndexed { index, line ->
                entry(line, index)?.let {
                    require(size < 5000) { "В одной подписке поддерживается не более 5000 серверов" }
                    add(it)
                }
            }
    }

    private val supported = setOf("vless", "vmess", "trojan", "ss", "hysteria", "hysteria2", "hy2", "tuic", "anytls")

    private fun parseLink(line: String, index: Int): ServerProfile? {
        val scheme = line.substringBefore(":", "").lowercase()
        if (scheme !in supported) return null
        require(line.length <= 128 * 1024) { "Ссылка сервера слишком большая" }
        // Do not display broken TUIC/AnyTLS links as usable servers.
        // Import succeeds only when credentials and address can become a real outbound.
        if (scheme in SingBoxBridgeConfig.schemes &&
            runCatching { SingBoxBridgeConfig.fromShareLink(line, 39051, bridgePassword = "validation-only") }.isFailure
        ) return null
        val uri = runCatching { ShareLinkCodec.endpointUri(line) }.getOrNull()
        if (scheme in setOf("vless", "trojan", "hysteria", "hysteria2", "hy2") &&
            (uri == null || uri.host.isNullOrBlank() || uri.userInfo.isNullOrBlank() ||
                uri.port != -1 && uri.port !in 1..65535)) return null
        val fragment = ShareLinkCodec.fragment(line)
        val ss = if (scheme == "ss") runCatching { ShareLinkCodec.shadowsocks(line) }.getOrNull() else null
        val vmess = if (scheme == "vmess") runCatching {
            ShareLinkCodec.vmess(line).also { XrayConfigBuilder.vmess(it) }
        }.getOrNull() else null
        // A decoded payload is mandatory in both Xray share-link builders.
        // Skip broken entries without losing the usable siblings of a mixed feed.
        if ((scheme == "ss" && ss == null) || (scheme == "vmess" && vmess == null)) return null
        val host = ss?.host ?: vmess?.optString("add") ?: uri?.host.orEmpty().removeSurrounding("[", "]")
        val name = fragment?.takeIf(String::isNotBlank) ?: vmess?.optString("ps")?.takeIf(String::isNotBlank)
        require(name == null || name.length <= 4096) { "Название сервера слишком длинное" }
        return ServerProfile(
            id = "$scheme-$index-${line.hashCode()}",
            name = name ?: host.ifBlank { "Сервер ${index + 1}" },
            scheme = scheme,
            address = host,
            port = ss?.port ?: vmess?.optInt("port", 443) ?: uri?.port?.takeIf { it > 0 },
            raw = line,
            countryFlag = extractFlag(name),
        )
    }

    private fun parseJsonArray(array: JSONArray, entry: (Any?, Int) -> ServerProfile?): List<ServerProfile> = buildList {
        require(array.length() <= 5000) { "В одной подписке поддерживается не более 5000 серверов" }
        for (index in 0 until array.length()) {
            val value = array.opt(index)
            when (value) {
                is JSONObject -> add(parseJsonConfig(value, index))
                else -> entry(value, index)?.let(::add)
            }
        }
    }

    private fun parseJsonObject(root: JSONObject, entry: (Any?, Int) -> ServerProfile?): List<ServerProfile> {
        root.optJSONArray("configs")?.let { return parseJsonArray(it, entry) }
        root.optJSONArray("servers")?.let { return parseJsonArray(it, entry) }
        // A complete Xray config is one profile, not a list of its outbounds.
        return listOf(parseJsonConfig(root, 0))
    }

    private fun parseJsonConfig(config: JSONObject, index: Int): ServerProfile {
        val outbounds = config.optJSONArray("outbounds")
        if (outbounds?.optJSONObject(0)?.let { it.has("type") && !it.has("protocol") } == true)
            throw IllegalArgumentException("Формат sing-box JSON не поддерживается. Запросите Xray JSON или список ссылок.")
        require(if (config.has("outbounds")) outbounds != null && outbounds.length() > 0 &&
            (0 until outbounds.length()).all { !(outbounds.optJSONObject(it)?.opt("protocol") as? String).isNullOrBlank() }
            else !(config.opt("protocol") as? String).isNullOrBlank()) {
            "Не найден профиль Xray JSON. Нужна полная конфигурация Xray или поддерживаемые ссылки серверов."
        }
        val remark = jsonLabel(config) ?: "Сервер ${index + 1}"
        require(remark.length <= 4096) { "Название сервера слишком длинное" }
        val outbound = outbounds?.optJSONObject(0) ?: config
        val address = outbound.optString("address").ifBlank { outbound.optString("server") }
        return ServerProfile(
            id = "json-$index-${remark.hashCode()}",
            name = remark,
            scheme = "xray",
            address = address,
            port = outbound.optInt("port").takeIf { it > 0 },
            raw = config.toString(),
            countryFlag = extractFlag(remark),
        )
    }

    internal fun jsonLabel(config: JSONObject): String? =
        config.optString("remarks")
            .ifBlank { config.optString("name") }
            .ifBlank { config.optString("tag") }
            .takeIf(String::isNotBlank)

    internal fun decodeIfBase64(value: String): String {
        if (value.startsWith("http://") || value.startsWith("https://") || value.contains("://")) return value
        return runCatching {
            val decoded = ShareLinkCodec.base64Text(value).trim().removePrefix("\uFEFF").trimStart()
            if (decoded.startsWith("{") || decoded.startsWith("[") ||
                decoded.lineSequence().any {
                    val scheme = it.trim().substringBefore("://", "").lowercase()
                    scheme in setOf("vless", "vmess", "trojan", "ss", "hysteria", "hysteria2", "hy2", "tuic", "anytls")
                }) decoded else value
        }.getOrDefault(value)
    }

    private fun inferTitle(servers: List<ServerProfile>): String = servers.first().name

    private fun extractFlag(value: String?): String {
        if (value.isNullOrBlank()) return ""
        val points = value.codePoints().toArray()
        for (i in 0 until points.size - 1) {
            if (points[i] in 0x1F1E6..0x1F1FF && points[i + 1] in 0x1F1E6..0x1F1FF) {
                return String(Character.toChars(points[i])) + String(Character.toChars(points[i + 1]))
            }
        }
        return ""
    }

}
