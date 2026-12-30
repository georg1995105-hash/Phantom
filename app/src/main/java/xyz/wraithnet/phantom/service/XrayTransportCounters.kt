package xyz.wraithnet.phantom.service

import org.json.JSONObject
import xyz.wraithnet.phantom.data.XrayOutboundLabels
import xyz.wraithnet.phantom.data.TrafficBytes
import xyz.wraithnet.phantom.data.TrafficRates

/** Use the dominant observed transport and keep brief background samples from changing the label. */
internal class XrayTransportCounters(
    private val byTag: Map<String, String>,
    private val transportNames: Map<String, String> = emptyMap(),
    private val configuredLabel: String? = null,
    private val blockedTags: Set<String> = emptySet(),
) {
    private val responseWatch = UploadResponseWatch()

    data class Sample(val delta: TrafficBytes?, val checkResponse: Boolean)

    fun sample(report: String?, now: Long): Sample {
        val byOutbound = mutableMapOf<String, TrafficBytes>()
        val total = report?.let {
            TrafficRates.bytesFromReport(it, blockedTags) { tag, bytes ->
                if (tag in byTag) byOutbound[tag] = (byOutbound[tag] ?: TrafficBytes()) + bytes
            }
        }
        return Sample(total, responseWatch.sample(byOutbound, total, now))
    }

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
        ?.let { transportNames[it] ?: it }

    /** Unknown and direct uploads prevent attributing a mixed stall to XHTTP. */
    fun onlyXhttpUpload(report: String): Boolean {
        var seen = false
        for (entry in report.split(';')) {
            val fields = entry.split(',')
            if (fields.size != 3 || fields[0] in blockedTags || fields[1] != "uplink") continue
            if ((fields[2].toLongOrNull() ?: return false) <= 0L) continue
            val label = byTag[fields[0]] ?: return false
            if ((transportNames[label] ?: label) != "XHTTP") return false
            seen = true
        }
        return seen
    }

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
        return displayed ?: configuredLabel
    }

    companion object {
        fun fromConfig(json: String): XrayTransportCounters = runCatching {
            val root = JSONObject(json)
            val outbounds = root.getJSONArray("outbounds")
            val names = mutableMapOf<String, String>()
            val blocked = mutableSetOf<String>()
            val labels = buildMap {
                for (i in 0 until outbounds.length()) {
                    val outbound = outbounds.optJSONObject(i) ?: continue
                    val tag = outbound.optString("tag")
                    if (tag.isBlank() || tag.any { it in ",;>" }) continue
                    if (outbound.optString("protocol").lowercase() in setOf("blackhole", "block")) blocked.add(tag)
                    val description = XrayOutboundLabels.describe(outbound)?.let { "$it · JSON" } ?: continue
                    put(tag, description)
                    names[description] = XrayOutboundLabels.transport(outbound)
                }
            }
            XrayTransportCounters(labels, names,
                XrayOutboundLabels.configured(root)?.let { "$it · JSON" }, blocked)
        }.getOrElse { XrayTransportCounters(emptyMap()) }
    }
}
