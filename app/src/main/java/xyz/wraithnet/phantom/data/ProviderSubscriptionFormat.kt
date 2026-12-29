package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Provider-independent format negotiation; never replace saved routes with share links. */
internal object ProviderSubscriptionFormat {
    fun matchingJson(body: String, names: List<String>): String? {
        val profiles = try {
            SubscriptionParser.parse(body).servers
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: JSONException) {
            return null
        }
        if (names.isEmpty() || profiles.size != names.size || profiles.any { it.scheme != "xray" }) return null
        val received = profiles.map { it.name }
        val ordered = if (received == names) profiles else {
            // Providers may sort their format endpoints differently. Reordering
            // is safe only when each name identifies exactly one full profile.
            if (names.toSet().size != names.size || received.toSet() != names.toSet()) return null
            val byName = profiles.associateBy { it.name }
            names.map { byName.getValue(it) }
        }
        val normalized = body.trim().removePrefix("\uFEFF").trimStart()
        if (received == names && normalized.startsWith("[")) return normalized
        return JSONArray(ordered.map { JSONObject(it.raw) }).toString()
    }

    fun requirePreserved(previous: Subscription?, incoming: List<ServerProfile>) {
        val saved = previous?.servers ?: return
        if (saved.none { it.scheme == "xray" } || incoming.all { it.scheme == "xray" }) return
        // Match explicit provider labels regardless of position. Unnamed
        // profiles can be matched only by their config, not by an index label.
        val counts = incoming.filter { it.scheme == "xray" }.groupingBy(::jsonIdentity).eachCount()
        val required = saved.filter { it.scheme == "xray" }.groupingBy(::jsonIdentity).eachCount()
        require(saved.any { it.scheme != "xray" } &&
            required.all { (identity, count) -> (counts[identity] ?: 0) >= count }) {
            "Провайдер не сохранил формат профилей. Сохранённая JSON-конфигурация оставлена без изменений."
        }
    }

    private fun jsonIdentity(profile: ServerProfile): Pair<Boolean, String> {
        val label = runCatching { SubscriptionParser.jsonLabel(JSONObject(profile.raw)) }.getOrNull()
        return if (label == null) false to profile.raw else true to label
    }
}
