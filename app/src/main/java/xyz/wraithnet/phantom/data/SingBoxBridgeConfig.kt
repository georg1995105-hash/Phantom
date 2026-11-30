package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** AEAD-protected local TCP/UDP → TUIC / AnyTLS bridge behind Android's Xray TUN. */
object SingBoxBridgeConfig {
    val schemes = setOf("tuic", "anytls")

    fun requiresSingBox(profile: ServerProfile): Boolean =
        profile.scheme.lowercase() in schemes

    fun fromShareLink(
        raw: String, localPort: Int, resolvedServerIp: String? = null, probePassword: String? = null,
        autoDetectInterface: Boolean = true,
        bridgePassword: String? = null,
    ): String {
        require(localPort in 1024..65535) { "Неверный локальный порт" }
        val uri = ShareLinkCodec.endpointUri(raw)
        val protocol = uri.scheme?.lowercase() ?: ""
        require(protocol in schemes) { "Протокол не поддерживается sing-box" }
        val host = requireNotNull(uri.host) { "Нет адреса сервера" }.removeSurrounding("[", "]")
        require(uri.port in 1..65535) { "Неверный порт сервера" }

        val decodedUser = ShareLinkCodec.percentDecode(uri.rawUserInfo.orEmpty())
        require(decodedUser.isNotBlank()) { "Нет данных авторизации" }
        val query = query(uri.rawQuery.orEmpty())
        val sni = query["sni"] ?: query["peer"] ?: host
        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", sni)
            .put("insecure", query["allow_insecure"] == "1" || query["insecure"] == "1")
        query["alpn"]?.takeIf { it.isNotBlank() }?.let {
            tls.put("alpn", JSONArray(it.split(",").map(String::trim).filter(String::isNotBlank)))
        }

        val outbound = JSONObject()
            .put("type", protocol)
            .put("tag", "proxy")
            .put("server", resolvedServerIp?.takeIf { it.isNotBlank() } ?: host)
            .put("server_port", uri.port)
            .put("tls", tls)
        if (resolvedServerIp == null && !host.contains(':') && !host.all { it.isDigit() || it == '.' }) {
            // Let the native dialer consider every A/AAAA answer on each reconnect.
            // Android's LocalDNSTransport below is always bound to the physical network.
            outbound.put("domain_resolver", JSONObject().put("server", "physical")
                .put("strategy", "prefer_ipv4"))
                .put("fallback_delay", "300ms")
        }
        when (protocol) {
            "tuic" -> {
                val separator = decodedUser.indexOf(':')
                require(separator > 0 && separator < decodedUser.lastIndex) {
                    "Ссылка TUIC должна содержать UUID и пароль"
                }
                val uuid = decodedUser.substring(0, separator)
                require(runCatching { UUID.fromString(uuid) }.isSuccess) {
                    "Неверный UUID TUIC"
                }
                val congestion = query["congestion_control"]?.takeIf(String::isNotBlank) ?: "cubic"
                require(congestion in setOf("cubic", "new_reno", "bbr")) {
                    "Неизвестный алгоритм управления TUIC"
                }
                val udpMode = query["udp_relay_mode"]?.takeIf(String::isNotBlank)
                require(udpMode == null || udpMode in setOf("native", "quic")) {
                    "Неизвестный режим передачи UDP в TUIC"
                }
                val udpOverStream = query["udp_over_stream"]?.let { booleanValue(it) }
                require(udpMode == null || udpOverStream != true) {
                    "TUIC: udp_relay_mode нельзя использовать одновременно с udp_over_stream"
                }
                outbound.put("uuid", uuid)
                    .put("password", decodedUser.substring(separator + 1))
                    .put("congestion_control", congestion)
                    .put("zero_rtt_handshake",
                        query["zero_rtt_handshake"]?.let { booleanValue(it) } ?: false)
                udpMode?.let { outbound.put("udp_relay_mode", it) }
                udpOverStream?.let { outbound.put("udp_over_stream", it) }
                query["heartbeat"]?.takeIf(String::isNotBlank)
                    ?.let { outbound.put("heartbeat", it) }
            }
            "anytls" -> outbound.put("password", decodedUser)
        }

        val inbound = JSONObject()
            .put("type", if (probePassword == null) "shadowsocks" else "http")
            .put("tag", if (probePassword == null) "local-aead" else "latency")
            .put("listen", "127.0.0.1")
            .put("listen_port", localPort)
        if (probePassword != null) {
            require(probePassword.isNotBlank()) { "Нет ключа проверки" }
            inbound.put("users", JSONArray().put(JSONObject()
                .put("username", "phantom").put("password", probePassword)))
        } else {
            require(!bridgePassword.isNullOrBlank()) { "Нет ключа локального моста" }
            inbound.put("method", "aes-128-gcm").put("password", bridgePassword)
        }
        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(outbound))
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "local").put("tag", "physical"))).put("disable_cache", true))
            .put("route", JSONObject()
                .put("auto_detect_interface", autoDetectInterface)
                .put("final", "proxy"))
            .toString()
    }

    private fun booleanValue(value: String): Boolean = when (value.lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> error("Неверный параметр TUIC: ожидается true/false или 1/0")
    }

    private fun query(raw: String): Map<String, String> = raw.split("&")
        .filter { it.isNotBlank() }
        .associate {
            ShareLinkCodec.percentDecode(it.substringBefore("=")).lowercase() to
                ShareLinkCodec.percentDecode(it.substringAfter("=", ""))
        }
}
