package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Provider-independent format negotiation; never replace saved routes with share links. */
internal object ProviderSubscriptionFormat {
    fun matchingJson(body: String, names: List<String>, previous: Subscription? = null): String? {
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
        requirePreserved(previous, profiles)
        val normalized = body.trim().removePrefix("\uFEFF").trimStart()
        if (received == names && normalized.startsWith("[")) return normalized
        return JSONArray(ordered.map { JSONObject(it.raw) }).toString()
    }

    fun requirePreserved(previous: Subscription?, incoming: List<ServerProfile>) {
        val saved = previous?.servers ?: return
        val savedJson = saved.filter { it.scheme == "xray" }
        if (savedJson.isEmpty()) return
        val incomingJson = incoming.filter { it.scheme == "xray" }
        val preservesProfiles = if (savedJson.size == saved.size) {
            incomingJson.isNotEmpty() && incomingJson.size == incoming.size
        } else {
            // A mixed feed must retain its full profiles even if its next
            // response contains nothing but JSON.
            val counts = incomingJson.groupingBy(::jsonIdentity).eachCount()
            savedJson.groupingBy(::jsonIdentity).eachCount().all { (identity, count) ->
                (counts[identity] ?: 0) >= count
            }
        }
        require(preservesProfiles) {
            "Провайдер не сохранил формат профилей. Сохранённая JSON-конфигурация оставлена без изменений."
        }
    }

    internal fun jsonIdentity(profile: ServerProfile): Pair<Boolean, String> {
        val config = runCatching {
            JsonInputBudget.validate(profile.raw)
            JSONObject(profile.raw)
        }.getOrNull() ?: return false to profile.raw
        val label = SubscriptionParser.jsonLabel(config)
        return if (label == null) false to buildString { appendCanonicalJson(config) } else true to label
    }

    private fun StringBuilder.appendCanonicalJson(value: Any?) {
        when (value) {
            is JSONObject -> {
                append('{')
                value.keys().asSequence().sorted().forEachIndexed { index, key ->
                    if (index > 0) append(',')
                    append(JSONObject.quote(key)).append(':')
                    appendCanonicalJson(value.get(key))
                }
                append('}')
            }
            is JSONArray -> {
                append('[')
                for (index in 0 until value.length()) {
                    if (index > 0) append(',')
                    appendCanonicalJson(value.get(index))
                }
                append(']')
            }
            is String -> append(JSONObject.quote(value))
            is Number -> append(JSONObject.numberToString(value))
            else -> append(value)
        }
    }
}
