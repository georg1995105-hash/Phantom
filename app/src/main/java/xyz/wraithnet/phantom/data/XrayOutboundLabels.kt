package xyz.wraithnet.phantom.data

import org.json.JSONObject
import java.util.Locale

/** Presentation only: never rewrites the provider's outbounds or routing. */
internal object XrayOutboundLabels {
    private val local = setOf("freedom", "blackhole", "dns", "loopback")

    fun transport(outbound: JSONObject): String {
        val protocol = outbound.optString("protocol").lowercase(Locale.ROOT)
        return when (val network = outbound.optJSONObject("streamSettings")
            ?.optString("network").orEmpty().lowercase(Locale.ROOT)) {
            "", "raw", "tcp" -> when (protocol) {
                "hysteria", "hysteria2", "tuic", "anytls" -> protocol.uppercase(Locale.ROOT)
                "wireguard" -> "UDP"
                else -> "TCP"
            }
            "splithttp", "xhttp" -> "XHTTP"
            "mkcp", "kcp" -> "mKCP"
            "grpc" -> "gRPC"
            else -> network.uppercase(Locale.ROOT)
        }
    }

    fun describe(outbound: JSONObject): String? {
        val protocol = outbound.optString("protocol").lowercase(Locale.ROOT)
        if (protocol.isBlank() || protocol in local) return null
        val security = outbound.optJSONObject("streamSettings")?.optString("security")
            ?.takeIf { it.isNotBlank() && !it.equals("none", true) }
        return listOfNotNull(protocol.uppercase(Locale.ROOT), transport(outbound),
            security?.uppercase(Locale.ROOT)).joinToString(" · ")
    }

    /** Configured entry before runtime traffic exists, including an inactive automatic row. */
    fun configured(root: JSONObject): String? = configuredEntries(root).firstOrNull()?.let(::describe)

    /** The entry represented by the row, before any runtime fallback. */
    fun configuredEntries(root: JSONObject): List<JSONObject> {
        val array = root.optJSONArray("outbounds") ?: return listOfNotNull(root.takeIf { describe(it) != null })
        val outbounds = (0 until array.length()).mapNotNull(array::optJSONObject)
        val routing = root.optJSONObject("routing")
        val rules = routing?.optJSONArray("rules")
        val balancers = routing?.optJSONArray("balancers")
        var selectedMembers = emptyList<JSONObject>()
        fun balancer(tag: String): JSONObject? {
            val entry = (0 until (balancers?.length() ?: 0)).mapNotNull { balancers?.optJSONObject(it) }
                .firstOrNull { it.optString("tag") == tag } ?: return null
            val selectors = entry.optJSONArray("selector")
            val prefixes = (0 until (selectors?.length() ?: 0)).map { selectors!!.optString(it) }
                .filter(String::isNotBlank)
            selectedMembers = outbounds.filter { outbound ->
                describe(outbound) != null && prefixes.any(outbound.optString("tag")::startsWith)
            }
            return selectedMembers.firstOrNull() ?: outbounds.firstOrNull { it.optString("tag") == entry.optString("fallbackTag") }
        }
        fun route(inbound: String?): JSONObject? {
            for (i in 0 until (rules?.length() ?: 0)) {
                val rule = rules?.optJSONObject(i) ?: continue
                // Conditional routes (DNS/media/etc.) do not describe the default entry.
                if (rule.keys().asSequence().any { it !in setOf("type", "inboundTag", "network", "outboundTag", "balancerTag") }) continue
                val network = rule.optString("network").replace(" ", "")
                if (network.isNotBlank() && network.split(',').toSet() != setOf("tcp", "udp")) continue
                val inputs = rule.optJSONArray("inboundTag")
                if (inputs != null && (inbound == null ||
                        (0 until inputs.length()).none { inputs.optString(it) == inbound })) continue
                val candidate = if (rule.has("balancerTag")) balancer(rule.optString("balancerTag"))
                    else outbounds.firstOrNull { it.optString("tag") == rule.optString("outboundTag") }
                if (candidate != null) return candidate
            }
            return null
        }
        val inputs = root.optJSONArray("inbounds")
        val protocols = listOf("tun", "socks", "mixed", "http")
        val inbound = (0 until (inputs?.length() ?: 0)).mapNotNull { inputs?.optJSONObject(it) }
            .filter { it.optString("protocol").lowercase() in protocols }
            .minByOrNull { protocols.indexOf(it.optString("protocol").lowercase()) }
        var entry = route(inbound?.optString("tag")) ?: outbounds.firstOrNull()
        val visited = mutableSetOf<JSONObject>()
        while (entry != null && visited.add(entry)) {
            if (describe(entry) != null)
                return if (entry === selectedMembers.firstOrNull()) selectedMembers else listOf(entry)
            if (entry.optString("protocol") != "loopback") break
            entry = route(entry.optJSONObject("settings")?.optString("inboundTag"))
        }
        return listOfNotNull(outbounds.firstOrNull { describe(it) != null })
    }
}
