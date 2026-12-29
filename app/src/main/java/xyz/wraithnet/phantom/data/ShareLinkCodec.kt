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
    fun endpointUri(raw: String): URI = URI(raw.trim().substringBefore('#'))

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

    private val vmessTransports = setOf(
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
        require(transport.isBlank() || transport.lowercase() in vmessTransports) { "Неизвестный транспорт VMess" }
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

    /** Both SIP002 ss://BASE64(method:password)@host:port and legacy all-base64. */
    fun shadowsocks(raw: String): Shadowsocks {
        require(raw.startsWith("ss://", ignoreCase = true)) { "Неверная ссылка Shadowsocks" }
        val body = raw.substringAfter("://").substringBefore('#').substringBefore('?')
        val split = if ('@' in body) body else base64Text(body)
        val at = split.lastIndexOf('@')
        require(at > 0) { "Отсутствует адрес сервера Shadowsocks" }

        val rawCredentials = split.substring(0, at)
        val creds = if (':' in rawCredentials) percentDecode(rawCredentials)
            else base64Text(percentDecode(rawCredentials))
        val separator = creds.indexOf(':')
        require(separator > 0) { "Не указан метод шифрования Shadowsocks" }
        val method = creds.substring(0, separator)
        require(method.lowercase() in shadowsocksMethods) { "Неподдерживаемый метод Shadowsocks" }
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
