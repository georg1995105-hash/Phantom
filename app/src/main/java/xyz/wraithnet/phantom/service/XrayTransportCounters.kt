package xyz.wraithnet.phantom.service

import org.json.JSONObject
import java.util.Locale

/** Use the dominant observed transport and keep brief background samples from changing the label. */
internal class XrayTransportCounters(private val byTag: Map<String, String>) {
    private var displayed: String? = null
    private var pending: String? = null

    private fun trafficByTransport(report: String): Map<String, Long> = buildMap {
        for (entry in report.split(';')) {
            val fields = entry.split(',')
            if (fields.size != 3) continue
            val transport = byTag[fields[0]] ?: continue
            val bytes = fields[2].toLongOrNull()?.takeIf { it > 0 } ?: continue
            put(transport, getOrDefault(transport, 0L) + bytes)
        }
    }

    fun observed(report: String): String? = trafficByTransport(report).maxByOrNull { it.value }?.key

    fun stableLabel(report: String): String? {
        val totals = trafficByTransport(report)
        val strongest = totals.maxByOrNull { it.value }
        val currentBytes = displayed?.let(totals::get) ?: 0L
        if (strongest == null || strongest.key == displayed || strongest.value / 4 < currentBytes) {
            pending = null
        } else if (displayed == null || strongest.value >= 4096 || pending == strongest.key) {
            // A transfer can establish the new label in one sample. Smaller
            // changes need a second sample to suppress short health checks.
            displayed = strongest.key
            pending = null
        } else {
            pending = strongest.key
        }
        return displayed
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
