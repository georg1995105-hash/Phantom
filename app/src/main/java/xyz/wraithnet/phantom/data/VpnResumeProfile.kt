package xyz.wraithnet.phantom.data

/** A remembered Android VPN belongs to one subscription, not to the current UI selection. */
internal object VpnResumeProfile {
    const val OWNER = "vpn_last_profile_owner"
    const val KEY = "vpn_last_profile_key"
    val cleared = mapOf("vpn_last_profile_ref" to null, "vpn_last_profile" to null,
        OWNER to null, KEY to null)

    // The source may contain credentials. Bind to it without storing it in preferences.
    fun key(owner: Subscription, server: ServerProfile): String =
        ActiveVpnSubscriptionProxy.digestForProfile(owner.source) + ":" + server.id

    fun match(items: List<Subscription>, raw: String, preferred: Pair<Subscription, ServerProfile>? = null):
        Pair<Subscription, ServerProfile>? {
        if (preferred != null && preferred.second.raw == raw) return preferred
        // Legacy snapshots have no owner. Never guess between two subscriptions.
        return items.asSequence().flatMap { owner ->
            owner.servers.asSequence().filter { it.raw == raw }.map { owner to it }
        }.singleOrNull()
    }

    fun resolve(items: List<Subscription>, raw: String, ownerId: String?, binding: String?): ServerProfile? {
        val candidate = if (ownerId == null && binding == null) {
            match(items, raw)?.second
        } else {
            // Provider refresh keeps the same owner/server IDs when an endpoint changes.
            // A missing ID, replaced source or partial binding cannot select another server.
            val owner = items.singleOrNull { it.id == ownerId } ?: return null
            val prefix = ActiveVpnSubscriptionProxy.digestForProfile(owner.source) + ":"
            if (binding == null || !binding.startsWith(prefix)) return null
            val serverId = binding.removePrefix(prefix)
            owner.servers.singleOrNull { it.id == serverId }
        }
        return candidate?.takeIf { ProtocolSupport.isSupported(it.scheme) && it.raw.isNotBlank() }
    }

    /** The optional backup belongs to the committed, still-current subscription.
     * Never choose between duplicate owners, duplicated routes or unrelated JSON. */
    fun stallBackup(items: List<Subscription>, raw: String, ownerId: String?, binding: String?): ServerProfile? {
        if (ownerId == null || binding == null) return null
        val owner = items.singleOrNull { it.id == ownerId } ?: return null
        val active = resolve(items, raw, ownerId, binding) ?: return null
        if (active.raw != raw) return null
        val firstParty = SubscriptionFetcher.usesProviderJson(owner.source)
        val target = owner.servers.filter { it.scheme.lowercase() in setOf("xray", "json") }
            .singleOrNull { server ->
                if (!server.raw.contains("Автовыбор", ignoreCase = true)) return@singleOrNull false
                runCatching {
                    val candidate = org.json.JSONObject(server.raw)
                    XrayConfigBuilder.acceptsReserve(candidate, firstParty) &&
                        sameRoutingPolicy(org.json.JSONObject(raw), candidate)
                }.getOrDefault(false)
            } ?: return null
        if (target.id == active.id || target.raw == raw ||
            owner.servers.count { it.id == target.id } != 1) return null
        return target.takeIf { match(items, target.raw)?.first?.id == ownerId }
    }

    /** Allow only a change of balancer. All exceptions must remain in the
     * same order and the catch-all must actually select the verified pool. */
    private fun sameRoutingPolicy(active: org.json.JSONObject, backup: org.json.JSONObject): Boolean {
        val routing = backup.getJSONObject("routing")
        val pool = routing.getJSONArray("balancers").getJSONObject(0)
        if (pool.optString("fallbackTag") != "block") return false
        val tag = pool.getString("tag")
        fun policyOutbounds(config: org.json.JSONObject): Map<String, String> {
            val result = mutableMapOf<String, String>()
            val outbounds = config.getJSONArray("outbounds")
            for (i in 0 until outbounds.length()) {
                val entry = outbounds.getJSONObject(i)
                val name = entry.optString("tag")
                if (name != "block" && name != "direct") continue
                require(entry.getString("protocol") == (if (name == "block") "blackhole" else "freedom"))
                require(result.put(name, entry.toString()) == null)
            }
            return result
        }
        val routes = policyOutbounds(backup)
        if ("block" !in routes || routes != policyOutbounds(active)) return false
        val originalRouting = active.getJSONObject("routing")
        // A DNS or domain-resolution change may redirect exceptions even with identical rules.
        if (active.opt("dns")?.toString() != backup.opt("dns")?.toString()) return false
        for (key in listOf("domainStrategy", "domainMatcher")) {
            if (routing.opt(key) != originalRouting.opt(key)) return false
        }
        val rules = routing.getJSONArray("rules")
        val original = originalRouting.getJSONArray("rules")
        val last = rules.length() - 1
        if (tag.isBlank() || last < 0 || original.length() <= last) return false
        val end = rules.getJSONObject(last)
        if (end.length() != 3 || end.optString("type") != "field" ||
            end.optString("network") != "tcp,udp" || end.optString("balancerTag") != tag) return false
        for (i in 0 until last) {
            val rule = rules.getJSONObject(i)
            if (rule.toString() != original.getJSONObject(i).toString()) return false
            if (rule.optString("outboundTag") !in routes ||
                listOf("ip", "port", "domain", "protocol").none { rule.has(it) }) return false
        }
        val covered = mutableSetOf<String>()
        for (i in last until original.length()) {
            val rule = original.getJSONObject(i)
            // Never drop a conditional exception when replacing the final route.
            if (rule.length() != 3 || rule.optString("type") != "field" ||
                rule.optString("network") !in setOf("tcp", "udp", "tcp,udp", "udp,tcp") ||
                rule.optString("balancerTag").isBlank()) return false
            covered.addAll(rule.getString("network").split(','))
        }
        return covered.containsAll(listOf("tcp", "udp"))
    }

    fun shouldStopOnDelete(deleting: String, activeOwner: String?, activeDigest: String?,
        savedOwner: String?, savedDigest: String?, pendingOwner: String?): Boolean {
        if (activeDigest == null && pendingOwner != null) return pendingOwner == deleting
        val actual = if (savedOwner != null && (activeDigest == null || activeDigest == savedDigest))
            savedOwner else activeOwner
        return actual == deleting || pendingOwner == deleting
    }
}
