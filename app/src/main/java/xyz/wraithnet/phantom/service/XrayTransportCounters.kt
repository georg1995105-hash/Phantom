package xyz.wraithnet.phantom.service

import org.json.JSONObject
import java.util.Locale

/** Labels describe proxy outbounds that carried bytes in the last native sample. */
internal class XrayTransportCounters(private val byTag: Map<String, String>) {
    fun observed(report: String): String? {
        val transports = report.split(';').mapNotNull { entry ->
            val fields = entry.split(',')
            if (fields.size != 3 || (fields[2].toLongOrNull() ?: 0L) <= 0L) null
            else byTag[fields[0]]
        }.toSortedSet()
        return transports.takeIf { it.isNotEmpty() }?.joinToString(" / ")
    }

    companion object {
        fun fromConfig(json: String): XrayTransportCounters = runCatching {
            val outbounds = JSONObject(json).getJSONArray("outbounds")
            val transports = buildMap {
                for (i in 0 until outbounds.length()) {
                    val outbound = outbounds.optJSONObject(i) ?: continue
                    if (outbound.optString("protocol") !in setOf("vless", "vmess", "trojan", "shadowsocks")) continue
                    val tag = outbound.optString("tag")
                    if (tag.isBlank() || tag.any { it in ",;>" }) continue
                    val stream = outbound.optJSONObject("streamSettings")
                    val transport = when (stream?.optString("network").orEmpty().lowercase(Locale.ROOT)) {
                        "", "raw", "tcp" -> "TCP"
                        "xhttp", "splithttp" -> "XHTTP"
                        "ws" -> "WS"
                        "grpc" -> "gRPC"
                        "httpupgrade" -> "HTTPUpgrade"
                        "kcp", "mkcp" -> "mKCP"
                        else -> continue
                    }
                    put(tag, transport)
                }
            }
            XrayTransportCounters(transports)
        }.getOrElse { XrayTransportCounters(emptyMap()) }
    }
}
