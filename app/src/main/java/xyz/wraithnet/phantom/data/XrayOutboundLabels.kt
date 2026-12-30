package xyz.wraithnet.phantom.data

import org.json.JSONObject
import java.util.Locale

/** Presentation only: never rewrites the provider's outbounds or routing. */
internal object XrayOutboundLabels {
    private val local = setOf("freedom", "direct", "blackhole", "block", "dns", "loopback")

    fun transport(outbound: JSONObject): String {
        val protocol = outbound.optString("protocol").lowercase(Locale.ROOT)
        val stream = outbound.optJSONObject("streamSettings")
        val network = stream?.optString("method", stream.optString("network")).orEmpty().lowercase(Locale.ROOT)
        return when (network) {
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
    fun configured(root: JSONObject): String? = configuredEntries(root, labelOnly = true).firstOrNull()?.let(::describe)

    private fun JSONObject.valuesFor(key: String): List<String> = when (val value = opt(key)) {
        is String -> value.split(',')
        is org.json.JSONArray -> (0 until value.length()).map { value.optString(it) }
        else -> emptyList()
    }

    /** The entry represented by the row, before any runtime fallback. */
    fun configuredEntries(root: JSONObject, labelOnly: Boolean = false): List<JSONObject> {
        val array = root.optJSONArray("outbounds") ?: return listOfNotNull(root.takeIf { describe(it) != null })
        val outbounds = (0 until array.length()).mapNotNull(array::optJSONObject)
        val routing = root.optJSONObject("routing")
        val rules = routing?.optJSONArray("rules")
        val balancers = routing?.optJSONArray("balancers")
        var selectedMembers = emptyList<JSONObject>()
        var unresolvedPool = false
        fun balancer(tag: String): JSONObject? {
            val entry = (0 until (balancers?.length() ?: 0)).mapNotNull { balancers?.optJSONObject(it) }
                .firstOrNull { it.optString("tag") == tag } ?: return null
            val prefixes = entry.valuesFor("selector").filter(String::isNotBlank)
            val backup = entry.optString("fallbackTag")
            selectedMembers = outbounds.filter { outbound ->
                val name = outbound.optString("tag")
                describe(outbound) != null && (labelOnly || name != backup) && prefixes.any(name::startsWith)
            }
            return selectedMembers.firstOrNull() ?: if (labelOnly)
                outbounds.firstOrNull { it.optString("tag") == backup } else null
        }
        fun route(inbound: String?): JSONObject? {
            for (i in 0 until (rules?.length() ?: 0)) {
                val rule = rules?.optJSONObject(i) ?: continue
                // Conditional routes (DNS/media/etc.) do not describe the default entry.
                if (rule.keys().asSequence().any { it !in setOf("type", "inboundTag", "network", "outboundTag", "balancerTag") }) continue
                val network = rule.valuesFor("network").map { it.trim() }.filter(String::isNotBlank)
                if (network.isNotEmpty() && network.toSet() != setOf("tcp", "udp")) continue
                val inputs = rule.valuesFor("inboundTag")
                if (inputs.isNotEmpty() && inbound !in inputs) continue
                if (rule.has("balancerTag")) return balancer(rule.optString("balancerTag")).also {
                    unresolvedPool = it == null
                }
                val candidate = outbounds.firstOrNull { it.optString("tag") == rule.optString("outboundTag") }
                if (candidate != null) return candidate
            }
            return null
        }
        val inputs = root.optJSONArray("inbounds")
        val protocols = listOf("tun", "socks", "mixed", "http")
        val inbound = (0 until (inputs?.length() ?: 0)).mapNotNull { inputs?.optJSONObject(it) }
            .filter { it.optString("protocol").lowercase() in protocols }
            .minByOrNull { protocols.indexOf(it.optString("protocol").lowercase()) }
        // An unreferenced single selector can still identify a published pool.
        // Never take a fallback or arbitrary unrelated entry as a ping target.
        if (!labelOnly && balancers?.length() == 1 && (rules?.length() ?: 0) == 0) {
            balancer(balancers.optJSONObject(0)?.optString("tag").orEmpty())
            return selectedMembers
        }
        var entry = route(inbound?.optString("tag")) ?: outbounds.firstOrNull()
        val visited = mutableSetOf<JSONObject>()
        while (entry != null && visited.add(entry)) {
            if (!labelOnly && unresolvedPool) return emptyList()
            if (describe(entry) != null)
                return if (entry === selectedMembers.firstOrNull()) selectedMembers else listOf(entry)
            if (entry.optString("protocol") != "loopback") break
            entry = route(entry.optJSONObject("settings")?.optString("inboundTag"))
        }
        return if (labelOnly) listOfNotNull(outbounds.firstOrNull { describe(it) != null }) else emptyList()
    }
}
