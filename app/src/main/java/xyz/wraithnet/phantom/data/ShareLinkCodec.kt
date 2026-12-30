package xyz.wraithnet.phantom.data

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

/**
 * URI share links use percent encoding, not application/x-www-form-urlencoded.
 * URLDecoder otherwise turns literal '+' in VPN passwords into spaces.
 */
object ShareLinkCodec {
    fun percentDecode(raw: String): String =
        URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")

    /**
     * The fragment is only a display name, not part of the transport endpoint.
     * Some providers include literal spaces and emoji in it; java.net.URI(raw)
     * rejects those otherwise usable share links.
     */
    fun endpointUri(raw: String): URI {
        val link = raw.trim().substringBefore('#')
        if (!ProtocolSupport.isHysteria(link.substringBefore(':'))) return URI(link)
        // java.net.URI cannot parse a list in the port field, including after [IPv6].
        // Preserve the original authority except for replacing the list by its first port.
        val authority = link.substringAfter("://", "").substringBefore('?').substringBefore('/')
        val peer = authority.substringAfterLast('@')
        val ports = peer.substringAfterLast(':', "")
        if (',' !in ports && '-' !in ports) return URI(link)
        val checked = checkedHopPorts(ports)
        val start = link.indexOf("://") + 3 + authority.length - ports.length
        val normalized = link.replaceRange(start, start + ports.length, checked.substringBefore(',').substringBefore('-'))
        val uri = URI(normalized)
        require(uri.rawQuery.orEmpty().split('&').none {
            percentDecode(it.substringBefore('=')) == "mport"
        }) { "Список портов Hysteria2 указан дважды" }
        return URI(normalized + (if (uri.rawQuery == null) "?" else "&") + "mport=" + checked)
    }

    internal fun checkedHopPorts(ports: String): String {
        var count = 0
        fun port(s: String): Int {
            require(s.length in 1..5 && s.all { it in '0'..'9' } && s.toInt() in 1..65535) {
                "Неверный порт Hysteria2"
            }
            return s.toInt()
        }
        // Xray expands ranges into individual ports. Bound the total even for repeated ranges.
        for (item in ports.splitToSequence(',')) {
            val first = port(item.substringBefore('-'))
            val last = port(item.substringAfter('-'))
            require(first <= last) { "Неверный диапазон портов Hysteria2" }
            count += last - first + 1
            require(count <= 65535) { "Слишком много портов Hysteria2" }
        }
        return ports
    }

    fun fragment(raw: String): String? =
        raw.substringAfter('#', "").takeIf(String::isNotBlank)?.let {
            runCatching { percentDecode(it) }.getOrDefault(it)
        }

    fun base64Text(raw: String): String {
        val text = raw.trim().replace(Regex("\\s"), "")
        val bytes = runCatching { Base64.getDecoder().decode(text) }
            .getOrElse { Base64.getUrlDecoder().decode(text) }
        return bytes.toString(Charsets.UTF_8)
    }

    internal val xrayTransports = setOf(
        "raw", "tcp", "xhttp", "splithttp", "kcp", "mkcp", "grpc", "ws", "websocket",
        "httpupgrade", "hysteria", "masque", "xdrive",
    )
    // Xray also accepts compact UUIDs and an optional dash before each group.
    private val vmessUuidPrefix = Regex("^-?[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}",
        RegexOption.IGNORE_CASE)

    fun vmess(raw: String): JSONObject {
        val decoded = base64Text(raw.substringAfter("://").substringBefore('#'))
        JsonInputBudget.validate(decoded)
        val json = JSONObject(decoded)
        require((json.opt("add") as? String)?.isNotBlank() == true) { "Не указан хост VMess" }
        val id = (json.opt("id") as? String).orEmpty()
        val idBytes = Utf8Size.of(id)
        require(id.isNotBlank() &&
            (idBytes <= 30 || (idBytes in 32L..36L && vmessUuidPrefix.matches(id)))) {
            "Неверный ID VMess"
        }
        val transport = (json.opt("net") as? String).orEmpty()
        require(transport.isBlank() || transport.lowercase() in xrayTransports) { "Неизвестный транспорт VMess" }
        json.optString("port", "").takeIf { !json.isNull("port") && it.isNotBlank() }?.let { port ->
            require(port.toIntOrNull()?.let { it in 1..65535 } == true) { "Неверный порт VMess" }
        }
        return json
    }

    data class Shadowsocks(
        val method: String,
        val password: String,
        val host: String,
        val port: Int,
    )

    // Include the aliases accepted by the pinned Xray core.
    private val shadowsocksMethods = setOf(
        "aes-128-gcm", "aead_aes_128_gcm",
        "aes-256-gcm", "aead_aes_256_gcm",
        "chacha20-poly1305", "aead_chacha20_poly1305", "chacha20-ietf-poly1305",
        "xchacha20-poly1305", "aead_xchacha20_poly1305", "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
    )

    internal fun supportsShadowsocksMethod(method: String) = method.lowercase() in shadowsocksMethods

    internal fun hasShadowsocksPlugin(link: String): Boolean =
        link.substringBefore('#').substringAfter('?', "").splitToSequence('&').any {
            percentDecode(it.substringBefore('=')).equals("plugin", ignoreCase = true) &&
                it.substringAfter('=', "").isNotBlank()
        }

    /** Both SIP002 ss://BASE64(method:password)@host:port and legacy all-base64. */
    fun shadowsocks(raw: String): Shadowsocks {
        require(raw.startsWith("ss://", ignoreCase = true)) { "Неверная ссылка Shadowsocks" }
        val link = raw.substringAfter("://").substringBefore('#')
        require(!hasShadowsocksPlugin(link)) { "Плагины Shadowsocks пока не поддерживаются" }
        val body = link.substringBefore('?')
        val legacy = '@' !in body
        val split = if (legacy) base64Text(body) else body
        val at = split.lastIndexOf('@')
        require(at > 0) { "Отсутствует адрес сервера Shadowsocks" }

        val rawCredentials = split.substring(0, at)
        // A whole-link Base64 payload already contains the literal password.
        val creds = if (legacy) rawCredentials else {
            val decoded = percentDecode(rawCredentials)
            if (':' in decoded) decoded else base64Text(decoded)
        }
        val separator = creds.indexOf(':')
        require(separator > 0) { "Не указан метод шифрования Shadowsocks" }
        val method = creds.substring(0, separator)
        require(supportsShadowsocksMethod(method)) { "Неподдерживаемый метод Shadowsocks" }
        val password = creds.substring(separator + 1)
        require(password.isNotBlank()) { "Не указан пароль Shadowsocks" }

        val hostPort = percentDecode(split.substring(at + 1))
        val uri = URI("ss://$hostPort")
        val host = requireNotNull(uri.host) { "Не указан хост Shadowsocks" }
            .removePrefix("[").removeSuffix("]")
        val port = uri.port
        require(port in 1..65535) { "Неверный порт Shadowsocks" }
        return Shadowsocks(method, password, host, port)
    }
}
