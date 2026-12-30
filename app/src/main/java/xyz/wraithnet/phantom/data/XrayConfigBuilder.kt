package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Builds an Xray TUN configuration from one Xray-compatible share link. */
object XrayConfigBuilder {
    private val directProtocols = setOf("freedom", "direct")

    internal fun forLatency(config: String, port: Int, password: String): String {
        val root = JSONObject(config)
        // Keep the same inbound tag and routing, including provider balancers.
        val inbound = root.getJSONArray("inbounds").getJSONObject(0)
        configureHttpProbe(inbound, port, password)
        // A direct route must not produce a proxy latency. Still retain any
        // freedom outbound used to dial a real proxy's transport.
        val outbounds = root.getJSONArray("outbounds")
        val original = (0 until outbounds.length()).map(outbounds::getJSONObject)
        val tags = original.map { it.optString("tag") }.filter(String::isNotEmpty)
        val helpers = mutableListOf<String>()
        // Native DNS dispatches with dns.tag (or a per-server tag). Its traffic
        // must still follow the provider rules even when the probe forbids direct egress.
        val dnsTags = mutableSetOf<String>()
        root.optJSONObject("dns")?.let { dns ->
            val default = dns.optString("tag").ifBlank { "phantom-dns-$password" }
            dns.put("tag", default)
            dnsTags.add(default)
            val servers = dns.optJSONArray("servers") ?: JSONArray()
            for (i in 0 until servers.length()) {
                servers.optJSONObject(i)?.optString("tag")?.takeIf(String::isNotBlank)?.let(dnsTags::add)
            }
        }
        val dnsDetours = mutableMapOf<String, String>()
        var defaultDnsDetour: String? = null
        val sockets = original.flatMap { outbound ->
            val stream = outbound.optJSONObject("streamSettings")
            val xhttp = stream?.let { it.optJSONObject("xhttpSettings") ?: it.optJSONObject("splithttpSettings") }
            val download = (xhttp?.optJSONObject("extra") ?: xhttp)?.optJSONObject("downloadSettings")
            listOfNotNull(stream?.optJSONObject("sockopt"), download?.optJSONObject("sockopt"))
        }
        for ((index, outbound) in original.withIndex()) {
            if (outbound.optString("protocol").lowercase() !in directProtocols) continue
            val tag = outbound.optString("tag")
            val detours = sockets.filter { tag.isNotEmpty() && it.optString("dialerProxy") == tag }
            val chains = original.mapNotNull { it.optJSONObject("proxySettings") }
                .filter { tag.isNotEmpty() && it.optString("tag") == tag }
            if (detours.isNotEmpty() || chains.isNotEmpty() || dnsTags.isNotEmpty()) {
                // Pick a prefix no original tag can select, even after expanding a catch-all.
                val prefix = ('\uE000'..'\uF8FF').first { candidate -> tags.none { it.first() == candidate } }
                val helperTag = "${prefix}phantom-probe-dial-$index"
                helpers.add(helperTag)
                detours.forEach { it.put("dialerProxy", helperTag) }
                chains.forEach { it.put("tag", helperTag) }
                if (tag.isNotBlank()) dnsDetours[tag] = helperTag
                if (index == 0) defaultDnsDetour = helperTag
                outbounds.put(JSONObject(outbound.toString()).put("tag", helperTag))
            }
            outbounds.put(index, JSONObject().put("tag", tag).put("protocol", "blackhole"))
        }
        if (dnsTags.isNotEmpty() && (dnsDetours.isNotEmpty() || defaultDnsDetour != null)) {
            val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
            val rules = routing.optJSONArray("rules") ?: JSONArray()
            val updated = JSONArray()
            for (i in 0 until rules.length()) {
                val rule = rules.getJSONObject(i)
                val helper = dnsDetours[rule.optString("outboundTag")]
                if (helper != null && rule.has("outboundTag")) {
                    val inbounds = rule.xrayStringList("inboundTag")
                    val relevant = dnsTags.filter { inbounds.isEmpty() || it in inbounds }
                    if (relevant.isNotEmpty()) updated.put(JSONObject(rule.toString())
                        .put("inboundTag", JSONArray(relevant)).put("outboundTag", helper))
                }
                updated.put(rule)
            }
            defaultDnsDetour?.let { helper ->
                updated.put(JSONObject().put("type", "field").put("inboundTag", JSONArray(dnsTags))
                    .put("outboundTag", helper))
            }
            routing.put("rules", updated)
        }
        // Xray's selectors are prefixes. Keep internal dialers out of catch-all balancers and observers.
        val balancers = root.optJSONObject("routing")?.optJSONArray("balancers") ?: JSONArray()
        for (index in 0 until balancers.length()) {
            balancers.optJSONObject(index)?.excludeInternalOutbounds("selector", helpers, tags)
        }
        root.optJSONObject("observatory")?.excludeInternalOutbounds("subjectSelector", helpers, tags)
        root.optJSONObject("burstObservatory")?.excludeInternalOutbounds("subjectSelector", helpers, tags)
        root.remove("api")
        root.remove("metrics")
        root.put("log", JSONObject().put("loglevel", "none").put("access", "none"))
        return root.toString()
    }

    internal const val TUN_RESOLVER = "10.111.0.1"

    /** Connect Android's system resolver to the DNS policy supplied in a full profile. */
    internal fun withProviderTunDns(config: String): String? {
        val root = JSONObject(config)
        val dns = root.optJSONObject("dns") ?: return null
        if ((dns.optJSONArray("servers")?.length() ?: 0) == 0 &&
            (dns.optJSONObject("hosts")?.length() ?: 0) == 0) return null
        val outbounds = root.getJSONArray("outbounds")
        val existing = (0 until outbounds.length()).map(outbounds::getJSONObject)
        val existingDns = existing.singleOrNull { it.optString("protocol") == "dns" }
            ?.optString("tag")?.takeIf(String::isNotBlank)
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val resolver = existingDns ?: run {
            val tags = existing.map { it.optString("tag") }.filter(String::isNotEmpty)
            val prefix = ('\uE000'..'\uF8FF').first { prefix -> tags.none { it.first() == prefix } }
            val tag = "${prefix}phantom-tun-dns"
            outbounds.put(JSONObject().put("protocol", "dns").put("tag", tag))
            val balancers = routing.optJSONArray("balancers") ?: JSONArray()
            for (i in 0 until balancers.length())
                balancers.getJSONObject(i).excludeInternalOutbounds("selector", listOf(tag), tags)
            for (key in listOf("observatory", "burstObservatory"))
                root.optJSONObject(key)?.excludeInternalOutbounds("subjectSelector", listOf(tag), tags)
            tag
        }
        // Only the Android resolver at our own TUN gateway gets this adapter.
        // Its upstream queries retain the provider's DNS tags, order, routing and fallbacks.
        val rules = JSONArray().put(JSONObject().put("type", "field").put("ip", JSONArray().put(TUN_RESOLVER))
            .put("port", 53).put("inboundTag", JSONArray().put(root.getJSONArray("inbounds").getJSONObject(0).getString("tag")))
            .put("outboundTag", resolver))
        routing.optJSONArray("rules")?.let { original ->
            for (i in 0 until original.length()) rules.put(original.get(i))
        }
        routing.put("rules", rules)
        return root.toString()
    }

    private fun configureHttpProbe(inbound: JSONObject, port: Int, password: String) {
        inbound.put("protocol", "http").put("listen", "127.0.0.1").put("port", port)
            .put("settings", JSONObject().put("accounts", JSONArray().put(
                JSONObject().put("user", "phantom").put("pass", password)
            )))
    }

    /** Native CoreController.measureDelay has no inbound tag. Check the routing used by Android apps. */
    internal fun withConnectivityCheck(config: String, port: Int, password: String): String {
        val root = JSONObject(config)
        val inbounds = root.getJSONArray("inbounds")
        val tun = inbounds.getJSONObject(0)
        val probeTag = "phantom-check-$password"
        val probe = JSONObject(tun.toString()).put("tag", probeTag)
        configureHttpProbe(probe, port, password)
        inbounds.put(probe)
        val rules = root.optJSONObject("routing")?.optJSONArray("rules") ?: JSONArray()
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            val tags = rule.xrayStringList("inboundTag")
            if (tun.getString("tag") in tags) rule.put("inboundTag", JSONArray(tags + probeTag))
        }
        return root.toString()
    }

    /**
     * A separate diagnostic inbound cannot count a provider direct exception as VPN proof.
     * Normal TUN requests retain the original routing. Proof accepts only
     * known proxy outbounds and rejects ambiguous routes, including reinjection.
     */
    internal fun withProxyEgressCheck(config: String, port: Int, password: String,
        subscriptionPort: Int? = null): String {
        require(subscriptionPort == null || subscriptionPort != port)
        val root = JSONObject(config)
        // Xray's Go decoder folds field names. Never attest a different graph
        // from the one Xray reads, or one mutable via the runtime API.
        fun JSONObject.requireExactKeys(vararg fields: String) {
            for (key in keys()) require(fields.none { it != key && it.equals(key, ignoreCase = true) }) {
                "Ambiguous Xray routing field"
            }
        }
        root.requireExactKeys("inbounds", "outbounds", "routing", "api", "observatory", "burstObservatory")
        require(root.isNull("api")) { "Dynamic routing cannot be attested" }
        val inbounds = root.getJSONArray("inbounds")
        val tun = inbounds.getJSONObject(0)
        val probeTag = "phantom-egress-$password"
        val inbound = JSONObject(tun.toString()).put("tag", probeTag)
        configureHttpProbe(inbound, port, password)
        inbounds.put(inbound)
        val subscriptionTag = subscriptionPort?.let { subPort ->
            val tag = "phantom-subscription-$password"
            val sub = JSONObject(tun.toString()).put("tag", tag)
            configureHttpProbe(sub, subPort, password)
            inbounds.put(sub)
            tag
        }
        val outbounds = root.getJSONArray("outbounds")
        val original = (0 until outbounds.length()).map(outbounds::getJSONObject)
        if (original.first().optString("tag").isEmpty()) original.first().put("tag", "phantom-default-$password")
        val tags = original.map { it.optString("tag") }.filter(String::isNotEmpty)
        original.forEach {
            it.requireExactKeys("tag", "protocol")
            require(!it.has("tag") || it.opt("tag") is String) { "Invalid outbound tag" }
        }
        val proven = provenEgressTags(original)
        val defaultTag = original.first().getString("tag")
        val prefix = ('\uE000'..'\uF8FF').first { candidate -> tags.none { it.first() == candidate } }
        val blockTag = "${prefix}phantom-egress-block"
        outbounds.put(JSONObject().put("protocol", "blackhole").put("tag", blockTag))
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        routing.requireExactKeys("rules", "balancers")
        routing.requireExactKeys("script")
        require(routing.isNull("script") || routing.optString("script").isEmpty()) { "Scripted routing cannot be attested" }
        val balancers = routing.optJSONArray("balancers") ?: JSONArray()
        val originalBalancers = (0 until balancers.length()).map(balancers::getJSONObject)
        originalBalancers.forEach { it.requireExactKeys("tag", "selector", "fallbackTag") }
        val originalRules = routing.optJSONArray("rules") ?: JSONArray()
        val providerRules = (0 until originalRules.length()).map(originalRules::getJSONObject)
        providerRules.forEach {
            it.requireExactKeys("inboundTag", "outboundTag", "balancerTag", "ruleTag", "webhook")
        }

        val rules = JSONArray()
        val internalTags = mutableListOf(blockTag)
        val tunTag = tun.optString("tag")
        val proofBalancers = isolateEgressBalancers(
            original, originalBalancers, providerRules, proven, defaultTag, tunTag, blockTag,
            prefix + "phantom-egress-$password-", outbounds, balancers, rules, internalTags,
        )
        // A provider can deliberately EXCLUDE its subscription origin from ordinary
        // VPN traffic. The strict health/diagnostic route must continue to block
        // that exception. A requested subscription refresh must instead use a
        // proven VPN route, never the payload freedom handler. Skip only unique,
        // plain direct destinations in this separate authenticated routing scope.
        // Explicit blackholes, unknown/ambiguous outbounds and unsafe balancers
        // retain their fail-closed meaning. No domain/provider/country special case.
        val directTags = if (subscriptionTag == null) emptySet() else
            original.groupBy { it.optString("tag") }.filter { (tag, entries) ->
                tag.isNotBlank() && entries.singleOrNull()?.let(::plainFreedomConnector) == true
            }.keys
        val subscriptionRules = if (directTags.isEmpty()) providerRules else providerRules.filterNot {
            !it.has("balancerTag") && (it.opt("outboundTag") as? String) in directTags
        }
        // Native loopback redispatches under its own inbound tag. When the rule
        // policy differs, clone only the separate subscription fallback scope so
        // it cannot fall back into the strict scope or the provider's direct path.
        val separateSubscription = subscriptionTag != null && subscriptionRules.size != providerRules.size
        val subscriptionBalancers = if (!separateSubscription) proofBalancers else isolateEgressBalancers(
            original, originalBalancers, subscriptionRules, proven, defaultTag, tunTag, blockTag,
            prefix + "phantom-subscription-$password-", outbounds, balancers, rules, internalTags,
        )
        for (i in 0 until balancers.length()) {
            balancers.getJSONObject(i).excludeInternalOutbounds("selector", internalTags, tags)
        }
        for (key in listOf("observatory", "burstObservatory")) {
            root.optJSONObject(key)?.excludeInternalOutbounds("subjectSelector", internalTags, tags)
        }
        // The native outbound manager caches prefix selections by joining
        // them with commas. Distinct arrays may share that cache key.
        val selections = mutableMapOf<String, List<String>>()
        fun register(selectors: List<String>) {
            val key = selectors.joinToString(",")
            require(selections.getOrPut(key) { selectors } == selectors) {
                "Ambiguous Xray selector cache key"
            }
        }
        for (i in 0 until balancers.length()) {
            register(balancers.getJSONObject(i).xrayStringList("selector"))
        }
        for (key in listOf("observatory", "burstObservatory")) {
            root.optJSONObject(key)?.let {
                it.requireExactKeys("subjectSelector")
                register(it.xrayStringList("subjectSelector"))
            }
        }
        fun appendRoute(scopeRules: List<JSONObject>, inboundTags: List<String>,
            mappedBalancers: Map<String, String>) {
            for (rule in scopeRules) {
                val owners = rule.xrayStringList("inboundTag")
                if (owners.isEmpty() || tunTag in owners) {
                    rules.put(egressRule(rule, inboundTags, proven, mappedBalancers, blockTag))
                }
            }
            inboundTags.forEach { tag ->
                rules.put(egressCatchAll(tag, if (defaultTag in proven) defaultTag else blockTag))
            }
        }
        if (!separateSubscription) {
            // Identical policies share the proven fallback graph.
            appendRoute(providerRules, listOfNotNull(probeTag, subscriptionTag), proofBalancers)
        } else {
            appendRoute(providerRules, listOf(probeTag), proofBalancers)
            appendRoute(subscriptionRules, listOf(checkNotNull(subscriptionTag)), subscriptionBalancers)
        }
        providerRules.forEach { rules.put(it) }
        routing.put("rules", rules)
        return root.toString()
    }

    private data class EgressLoopback(
        val outbound: JSONObject,
        val rules: List<JSONObject>,
        val requiredBalancers: Set<String>,
    )

    private data class EgressBalancer(
        val source: JSONObject,
        val loopback: EgressLoopback,
        val index: Int,
        val remaining: MutableSet<String> = loopback.requiredBalancers.toMutableSet(),
    )

    /**
     * A native loopback redispatches through the provider router, so reusing its
     * inbound tag could select a direct rule. Give each accepted fallback a new
     * inbound and copy its rules with the same fail-closed policy as the probe.
     */
    private fun isolateEgressBalancers(
        original: List<JSONObject>,
        originalBalancers: List<JSONObject>,
        providerRules: List<JSONObject>,
        proven: Set<String>,
        defaultTag: String,
        tunTag: String,
        blockTag: String,
        scope: String,
        outbounds: JSONArray,
        balancers: JSONArray,
        rules: JSONArray,
        internalTags: MutableList<String>,
    ): Map<String, String> {
        val tags = original.map { it.optString("tag") }.filter(String::isNotEmpty)
        // Bound the cross-product of shared fallback rules and generated
        // inbound names. Reserve 36 characters for the production UUID even
        // when preflight uses a shorter placeholder.
        val loopCount = original.count { it.optString("protocol") == "loopback" }
        val fallbackCount = originalBalancers.count { !it.isNull("fallbackTag") }
        val projection = maxOf(loopCount, fallbackCount).toLong() * providerRules.size
        val allowLoopbacks = loopCount > 0 && projection * (maxOf(64, scope.length) + 16) <=
            JsonInputBudget.PROFILE_BYTES
        val loopbacks = if (!allowLoopbacks) emptyMap() else original.groupBy { it.optString("tag") }.mapNotNull { (tag, entries) ->
            if (tag.isBlank()) return@mapNotNull null
            val source = entries.singleOrNull() ?: return@mapNotNull null
            val loopback = egressLoopback(source, providerRules, tunTag) ?: return@mapNotNull null
            tag to loopback
        }.toMap()
        val counts = originalBalancers.groupingBy { it.optString("tag") }.eachCount()
        val accepted = mutableMapOf<String, String>()
        val pending = mutableMapOf<String, MutableList<EgressBalancer>>()
        val ready = ArrayDeque<String>()
        // Fallbacks that route only to terminal outbounds have no balancer dependencies.
        ready.addLast("")
        for ((index, balancer) in originalBalancers.withIndex()) {
            val tag = balancer.optString("tag")
            if (tag.isBlank() || counts[tag] != 1) continue
            val selectors = balancer.xrayStringList("selector")
            val candidates = tags.filter { candidate -> selectors.any(candidate::startsWith) }
            if (candidates.isEmpty() || candidates.any { it !in proven }) continue

            val declaredFallback = (balancer.opt("fallbackTag") as? String).orEmpty()
            if (declaredFallback.ifEmpty { defaultTag } in proven) {
                accepted[tag] = tag
                ready.addLast(tag)
            } else {
                val loopback = loopbacks[declaredFallback] ?: continue
                val fallback = EgressBalancer(balancer, loopback, index)
                for (dependency in loopback.requiredBalancers.ifEmpty { setOf("") }) {
                    pending.getOrPut(dependency) { mutableListOf() }.add(fallback)
                }
            }
        }

        val scopedOwners = mutableMapOf<JSONObject, MutableList<String>>()
        val scopedCatchAll = mutableListOf<JSONObject>()
        // Grow from verified terminal routes; a cycle or unknown target never
        // enters the queue. The original balancing strategy and candidates stay intact.
        while (ready.isNotEmpty()) {
            val next = ready.removeFirst()
            for (fallback in pending.remove(next).orEmpty()) {
                fallback.remaining.remove(next)
                if (fallback.remaining.isNotEmpty()) continue
                val (source, loopback, index) = fallback
                val inboundTag = "$scope-in-$index"
                val outboundTag = "$scope-loop-$index"
                val balancerTag = "$scope-balancer-$index"
                val outbound = JSONObject(loopback.outbound.toString()).put("tag", outboundTag)
                outbound.getJSONObject("settings").put("inboundTag", inboundTag)
                outbounds.put(outbound)
                balancers.put(JSONObject(source.toString()).put("tag", balancerTag)
                    .put("fallbackTag", outboundTag))
                internalTags.add(outboundTag)
                for (rule in loopback.rules) {
                    scopedOwners.getOrPut(rule) { mutableListOf() }.add(inboundTag)
                }
                scopedCatchAll.add(egressCatchAll(inboundTag, if (defaultTag in proven) defaultTag else blockTag))
                val originalTag = source.getString("tag")
                accepted[originalTag] = balancerTag
                ready.addLast(originalTag)
            }
        }
        // Share global predicates across fallback inbounds without changing their order.
        for (rule in providerRules) {
            val owners = scopedOwners[rule] ?: continue
            rules.put(egressRule(rule, owners, proven, accepted, blockTag))
        }
        scopedCatchAll.forEach { rules.put(it) }
        return accepted
    }

    /** Collect paths still reachable after the native loopback assigns its inbound tag. */
    private fun egressLoopback(
        source: JSONObject,
        rules: List<JSONObject>,
        tunTag: String,
    ): EgressLoopback? {
        if (source.optString("protocol") != "loopback" ||
            source.keys().asSequence().any { it !in setOf("tag", "protocol", "settings") }) return null
        val settings = source.optJSONObject("settings") ?: return null
        if (settings.keys().asSequence().any { it !in setOf("inboundTag", "sniffing") }) return null
        val inbound = settings.opt("inboundTag") as? String ?: return null
        if (inbound.isBlank() || inbound == tunTag) return null

        val applicable = mutableListOf<JSONObject>()
        val requiredBalancers = mutableSetOf<String>()
        for (rule in rules) {
            val owners = rule.xrayStringList("inboundTag")
            if (owners.isNotEmpty() && inbound !in owners) continue
            val networks = rule.xrayStringList("network")
            if (networks.isNotEmpty() && networks.none { it.equals("tcp", ignoreCase = true) }) continue

            applicable.add(rule)
            if ((rule.opt("outboundTag") as? String).isNullOrEmpty()) {
                (rule.opt("balancerTag") as? String)?.takeIf(String::isNotBlank)?.let(requiredBalancers::add)
            }
            // Rules after an unconditional match cannot affect this TCP route.
            if (rule.keys().asSequence().all {
                    it in setOf("type", "inboundTag", "network", "outboundTag", "balancerTag", "ruleTag", "webhook")
                }) break
        }
        return EgressLoopback(source, applicable, requiredBalancers)
    }

    private fun egressRule(
        original: JSONObject,
        inboundTags: List<String>,
        proven: Set<String>,
        balancers: Map<String, String>,
        blockTag: String,
    ): JSONObject {
        val copy = JSONObject(original.toString()).put("inboundTag", JSONArray(inboundTags))
        copy.remove("ruleTag")
        copy.remove("webhook")
        val outbound = (copy.opt("outboundTag") as? String).orEmpty()
        val balancer = balancers[(copy.opt("balancerTag") as? String).orEmpty()]
        when {
            outbound.isNotEmpty() && outbound in proven -> copy.remove("balancerTag")
            outbound.isEmpty() && balancer != null -> copy.put("balancerTag", balancer)
            else -> {
                copy.remove("balancerTag")
                copy.put("outboundTag", blockTag)
            }
        }
        return copy
    }

    private fun egressCatchAll(inboundTag: String, outboundTag: String): JSONObject =
        JSONObject().put("type", "field").put("inboundTag", JSONArray().put(inboundTag))
            .put("outboundTag", outboundTag)

    private val provenEgressProtocols = setOf(
        "vless", "vmess", "trojan", "shadowsocks", "socks", "http", "hysteria", "wireguard", "masque",
        "blackhole", "block",
    )

    /** A terminal freedom handler may dial the transport peer of VLESS, but
     * it is never a proven payload egress. Xray's DialSystem redirects the new
     * outbound target to the configured remote VLESS destination, not the
     * original request. Keep this exception deliberately narrow. */
    private fun plainFreedomConnector(outbound: JSONObject): Boolean {
        if (outbound.optString("protocol").lowercase() !in directProtocols ||
            outbound.keys().asSequence().any { it !in setOf("tag", "protocol", "settings") }) return false
        if (outbound.isNull("settings")) return true
        val settings = outbound.optJSONObject("settings") ?: return false
        return settings.keys().asSequence().all { it == "domainStrategy" } &&
            (settings.isNull("domainStrategy") || settings.opt("domainStrategy") is String)
    }

    private fun provenEgressTags(outbounds: List<JSONObject>): Set<String> {
        val missing = mutableMapOf<String, Int>()
        val dependents = mutableMapOf<String, MutableList<String>>()
        val ready = ArrayDeque<String>()
        val groups = outbounds.groupBy { it.optString("tag") }
        val connectors = groups.filter { (tag, matches) ->
            tag.isNotBlank() && matches.singleOrNull()?.let(::plainFreedomConnector) == true
        }.keys
        for ((tag, matches) in groups) {
            val outbound = matches.singleOrNull() ?: continue
            if (tag.isBlank() || outbound.optString("protocol").lowercase() !in provenEgressProtocols) continue
            val detours = egressDetours(outbound, connectors)
            missing[tag] = detours.size
            for (detour in detours) dependents.getOrPut(detour, ::mutableListOf).add(tag)
            if (detours.isEmpty()) ready.addLast(tag)
        }
        // Only admit routes whose full dependency graph is known. Missing,
        // disallowed and cyclic detours never enter the ready queue.
        val proven = mutableSetOf<String>()
        while (ready.isNotEmpty()) {
            val tag = ready.removeFirst()
            proven.add(tag)
            for (dependent in dependents[tag].orEmpty()) {
                val remaining = missing.getValue(dependent) - 1
                missing[dependent] = remaining
                if (remaining == 0) ready.addLast(dependent)
            }
        }
        return proven
    }

    private fun egressDetours(outbound: JSONObject, connectors: Set<String>): Set<String> = buildSet {
        for (key in outbound.keys()) {
            if (key.equals("proxySettings", ignoreCase = true)) {
                val settings = outbound.optJSONObject(key) ?: continue
                for (field in settings.keys()) if (field.equals("tag", ignoreCase = true)) {
                    settings.optString(field).takeIf(String::isNotEmpty)?.let { add(it) }
                }
            }
        }
        // XHTTP can have an independent socket policy in its download stream,
        // including inside extra. Inspect transport subobjects as well.
        // Only canonical socket-policy objects whose target is the VLESS
        // transport endpoint may use a terminal freedom connector. Do not
        // exempt legacy proxySettings, arbitrary nested data or other protocols.
        val sockets = buildList<JSONObject> {
            if (outbound.optString("protocol") == "vless") {
                val stream = outbound.optJSONObject("streamSettings")
                stream?.optJSONObject("sockopt")?.let(::add)
                if (stream?.optString("network") in setOf("xhttp", "splithttp")) {
                    val xhttp = stream?.optJSONObject("xhttpSettings")
                    xhttp?.optJSONObject("downloadSettings")?.optJSONObject("sockopt")?.let(::add)
                    xhttp?.optJSONObject("extra")?.optJSONObject("downloadSettings")
                        ?.optJSONObject("sockopt")?.let(::add)
                }
            }
        }
        val pending = ArrayDeque<Any>()
        outbound.keys().asSequence().filter { it.equals("streamSettings", ignoreCase = true) }
            .mapNotNull(outbound::optJSONObject).forEach(pending::addLast)
        while (pending.isNotEmpty()) {
            when (val value = pending.removeFirst()) {
                is JSONObject -> for (key in value.keys()) {
                    val child = value.get(key)
                    if (key.equals("dialerProxy", ignoreCase = true) && child is String && child.isNotEmpty() &&
                        !(key == "dialerProxy" && child in connectors && sockets.any { it === value })) add(child)
                    if (child is JSONObject || child is JSONArray) pending.addLast(child)
                }
                is JSONArray -> for (index in 0 until value.length()) {
                    val child = value.get(index)
                    if (child is JSONObject || child is JSONArray) pending.addLast(child)
                }
            }
        }
    }

    private fun JSONObject.xrayStringList(key: String): List<String> = when (val value = opt(key)) {
        is JSONArray -> (0 until value.length()).map { index ->
            // Android coerces null into "null"; the Go decoder sees "".
            requireNotNull(value.opt(index) as? String) { "Invalid Xray string list" }
        }
        is String -> value.split(',')
        else -> {
            require(isNull(key)) { "Invalid Xray string list" }
            emptyList()
        }
    }

    private fun JSONObject.excludeInternalOutbounds(key: String, helpers: List<String>, original: List<String>) {
        if (helpers.isEmpty()) return
        val selectors = xrayStringList(key)
        if (helpers.any { helper -> selectors.any { helper.startsWith(it) } }) {
            put(key, JSONArray(original.filter { tag -> selectors.any { tag.startsWith(it) } }.distinct()))
        }
    }

    fun build(profile: ServerProfile): String {
        val source = profile.raw.trim()
        if (source.startsWith("{")) return buildJson(source)
        val outbound = shareOutbound(profile).put("tag", "proxy")

        return enableTrafficStats(JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(
                JSONObject()
                    .put("tag", "tun")
                    .put("port", 0)
                    .put("protocol", "tun")
                    .put("settings", JSONObject().put("name", "tun0").put("mtu", 1400).put("userLevel", 8))
                    .put("sniffing", JSONObject()
                        .put("enabled", true)
                        .put("destOverride", JSONArray().put("http").put("tls").put("quic")),
                    ),
            ))
            .put("outbounds", JSONArray()
                .put(outbound)
                .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                .put(JSONObject().put("tag", "block").put("protocol", "blackhole")))
            .put("routing", JSONObject()
                .put("domainStrategy", "AsIs")
                .put("rules", JSONArray().put(JSONObject()
                    .put("type", "field")
                    .put("network", "tcp,udp")
                    .put("outboundTag", "proxy"))))
            .put("dns", JSONObject().put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8"))))
            .toString()
    }

    internal fun shareOutbound(profile: ServerProfile): JSONObject {
        require(profile.scheme.lowercase() in setOf("vless", "vmess", "trojan", "ss", "hysteria", "hysteria2", "hy2")) {
            "${profile.scheme.uppercase()} работает через sing-box и пока не подключён"
        }

        return when (profile.scheme.lowercase()) {
            "vless" -> vless(profile.raw)
            "vmess" -> vmess(ShareLinkCodec.vmess(profile.raw))
            "trojan" -> trojan(profile.raw)
            "ss" -> shadowsocks(profile.raw)
            "hysteria", "hysteria2", "hy2" -> hysteria2(profile.raw)
            else -> error("Неподдерживаемый Xray-протокол")
        }
    }

    /** Authenticated local TCP/UDP transport. SOCKS5 auth alone cannot protect UDP relays. */
    fun buildEncryptedBridge(localPort: Int, password: String): String {
        require(password.isNotBlank()) { "Нет ключа локального моста" }
        val root = JSONObject(buildSocksBridge(localPort))
        root.getJSONArray("outbounds").getJSONObject(0)
            .put("protocol", "shadowsocks")
            .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("address", "127.0.0.1").put("port", localPort)
                .put("method", "aes-128-gcm").put("password", password))))
        return root.toString()
    }

    /** Native SOCKS outbound fixture/config adapter; the live bridge uses authenticated AEAD.
     * This is a real transport bridge, not a substitute for an unavailable protocol.
     */
    fun buildSocksBridge(localPort: Int, password: String? = null): String {
        require(localPort in 1024..65535) { "Некорректный локальный SOCKS-порт" }
        return enableTrafficStats(JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(JSONObject()
                .put("tag", "tun")
                .put("port", 0)
                .put("protocol", "tun")
                .put("settings", JSONObject()
                    .put("name", "tun0").put("mtu", 1400).put("userLevel", 8))
                .put("sniffing", JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic")))))
            .put("outbounds", JSONArray()
                .put(JSONObject()
                    .put("tag", "proxy")
                    .put("protocol", "socks")
                    .put("settings", JSONObject()
                        .put("address", "127.0.0.1").put("port", localPort).apply {
                            if (password != null) {
                                require(password.isNotBlank()) { "Нет ключа SOCKS-моста" }
                                put("user", "phantom").put("pass", password)
                            }
                        }))
                .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                .put(JSONObject().put("tag", "block").put("protocol", "blackhole")))
            .put("routing", JSONObject()
                .put("domainStrategy", "AsIs")
                .put("rules", JSONArray().put(JSONObject()
                    .put("type", "field").put("network", "tcp,udp")
                    .put("outboundTag", "proxy"))))
            .put("dns", JSONObject().put("servers",
                JSONArray().put("1.1.1.1").put("8.8.8.8"))))
            .toString()
    }

    /** Preserve complete Xray JSON from any provider, replacing local inbounds with TUN. */
    internal fun buildJson(
        raw: String, smoothAuto: Boolean = false, autoRates: Map<String, Long> = emptyMap(),
        onAutoPool: ((Set<String>) -> Unit)? = null,
    ): String {
        val input = JSONObject(raw)
        val root = if (input.has("outbounds")) input else JSONObject()
            .put("outbounds", JSONArray().put(input))
        val outbounds = root.optJSONArray("outbounds")
        require(outbounds != null && outbounds.length() > 0) { "Нет исходящих соединений в Xray JSON" }
        // Android exposes one TUN. Never merge distinct inbound routing policies.
        // An explicit provider TUN is authoritative; otherwise the local proxy
        // inbounds must agree on every inboundTag predicate before adaptation.
        val oldInbounds = root.optJSONArray("inbounds")
        val clientProtocols = listOf("tun", "socks", "mixed", "http")
        val clients = (0 until (oldInbounds?.length() ?: 0)).mapNotNull { oldInbounds?.optJSONObject(it) }
            .filter { it.optString("protocol").lowercase() in clientProtocols }
        val explicitTuns = clients.filter { it.optString("protocol").equals("tun", ignoreCase = true) }
        require(explicitTuns.size <= 1) { "Xray JSON содержит несколько TUN-входов: маршрут неоднозначен" }
        val rules = root.optJSONObject("routing")?.optJSONArray("rules") ?: JSONArray()
        val selected = explicitTuns.singleOrNull()
            ?: clients.minByOrNull { clientProtocols.indexOf(it.optString("protocol").lowercase()) }
        if (explicitTuns.isEmpty() && selected != null) {
            for (i in 0 until rules.length()) {
                val tags = rules.getJSONObject(i).xrayStringList("inboundTag").toSet()
                if (tags.isEmpty()) continue
                fun matches(inbound: JSONObject): Boolean = inbound.optString("tag") in tags
                require(clients.all { matches(it) == matches(selected) }) {
                    "Xray JSON задаёт разные маршруты для локальных входов. Нужен явный TUN-вход"
                }
            }
        }
        val sourceTag = selected?.optString("tag").orEmpty()
        val dns = root.optJSONObject("dns")
        val dnsTags = mutableSetOf<String>()
        dns?.optString("tag")?.takeIf(String::isNotBlank)?.let(dnsTags::add)
        val dnsServers = dns?.optJSONArray("servers") ?: JSONArray()
        for (i in 0 until dnsServers.length()) {
            dnsServers.optJSONObject(i)?.optString("tag")?.takeIf(String::isNotBlank)?.let(dnsTags::add)
        }
        val reservedTags = mutableSetOf<String>().apply {
            addAll(dnsTags)
            for (i in 0 until (oldInbounds?.length() ?: 0)) {
                oldInbounds?.optJSONObject(i)?.optString("tag")?.takeIf(String::isNotBlank)?.let(::add)
            }
            for (i in 0 until rules.length()) {
                addAll(rules.getJSONObject(i).xrayStringList("inboundTag"))
            }
        }
        require(sourceTag.isBlank() || sourceTag !in dnsTags) {
            "Xray JSON использует общий тег для DNS и клиентского входа"
        }
        val tunTag = sourceTag.ifBlank {
            if ((oldInbounds?.length() ?: 0) == 0 && "tun" !in dnsTags) "tun"
            else generateSequence(0) { it + 1 }.map { if (it == 0) "tun" else "phantom-tun-$it" }
                .first { it !in reservedTags }
        }
        // Preserve an explicitly configured TUN's options, including userLevel.
        // Only interface identity and MTU are Android-owned.
        val sniffing = selected?.optJSONObject("sniffing")
            ?: JSONObject().put("enabled", true)
                .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
        val tunSettings = if (explicitTuns.isNotEmpty())
            explicitTuns.single().optJSONObject("settings") ?: JSONObject()
            else JSONObject()
        val tun = JSONObject().put("tag", tunTag).put("port", 0).put("protocol", "tun")
            .put("settings", tunSettings.put("name", "tun0").put("mtu", 1400))
            .put("sniffing", sniffing)
        // Keep the provider routing array byte-for-byte semantically unchanged.
        // Removed local listeners are not opened on Android; their tags must
        // never be aliased onto the chosen TUN.
        root.put("inbounds", JSONArray().put(tun))
        if (smoothAuto) tuneAutomaticPool(root, autoRates, onAutoPool)
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.getJSONObject(i)
            if (!outbound.isNull("streamSettings")) validateStream(outbound.getJSONObject("streamSettings"))
        }
        // Full provider JSON owns its transport tuning. Share links still get
        // Phantom's defaults, but imported outbounds must not be rewritten.
        if (!root.has("log")) root.put("log", JSONObject().put("loglevel", "warning"))
        return enableTrafficStats(root).toString()
    }

    // Only the single automatic XHTTP pool with the original one-sample
    // policy. Keep manual countries, fallback chains and custom policies intact.
    // Xray leastLoad ranks jitter, then response time. One sample cannot
    // measure jitter. Three samples retain the average probe frequency and
    // tolerate a single miss, excluding a persistently failing route.
    internal fun tuneAutomaticPool(
        root: JSONObject, autoRates: Map<String, Long> = emptyMap(),
        onAutoPool: ((Set<String>) -> Unit)? = null,
    ) = inspectAutomaticPool(root, autoRates, 4..4, onAutoPool)

    // Validate a disposable copy. Do not tune the live configuration or change
    // speed sampling for providers with a different number of endpoints.
    internal fun acceptsReserve(root: JSONObject, firstParty: Boolean): Boolean {
        var matched = false
        inspectAutomaticPool(root, emptyMap(), if (firstParty) 2..16 else 4..4) { matched = true }
        return matched
    }

    private fun inspectAutomaticPool(
        root: JSONObject, autoRates: Map<String, Long>, sizes: IntRange,
        onAutoPool: ((Set<String>) -> Unit)?,
    ) {
        if (!root.optString("remarks").contains("Автовыбор", ignoreCase = true)) return
        val pool = root.optJSONObject("routing")?.optJSONArray("balancers")
            ?.takeIf { it.length() == 1 }?.optJSONObject(0) ?: return
        val strategy = pool.optJSONObject("strategy") ?: return
        val settings = strategy.optJSONObject("settings") ?: return
        if (strategy.optString("type") != "leastLoad" || settings.length() != 1 ||
            settings.optInt("expected") != 1) return
        val ping = root.optJSONObject("burstObservatory")?.optJSONObject("pingConfig") ?: return
        if (ping.optInt("sampling") != 1 || ping.optString("interval") != "10s" ||
            ping.optString("timeout") != "3s") return
        val outbounds = root.optJSONArray("outbounds") ?: return
        val selectors = pool.optJSONArray("selector") ?: return
        val observed = root.optJSONObject("burstObservatory")?.optJSONArray("subjectSelector") ?: return
        if (selectors.toString() != observed.toString() || ping.optString("httpMethod") != "HEAD") return
        val fallback = pool.optString("fallbackTag").takeIf { it.isNotBlank() } ?: return
        var blockedFallback = false
        val members = linkedSetOf<String>()
        for (index in 0 until outbounds.length()) {
            val item = outbounds.optJSONObject(index) ?: return
            val tag = item.optString("tag")
            if (tag == fallback) blockedFallback = item.optString("protocol").lowercase() in setOf("blackhole", "block")
            if ((0 until selectors.length()).none { tag.startsWith(selectors.optString(it)) }) continue
            if (item.optString("protocol") != "vless" ||
                item.optJSONObject("streamSettings")?.optString("network") != "xhttp") return
            if (!members.add(tag)) return
        }
        if (!blockedFallback || members.size !in sizes) return
        ping.put("sampling", 3)
        settings.put("tolerance", 0.34)
        // Speed hints are opt-in only for an unambiguous four-selector pool.
        // Match tags exactly and keep arbitrary provider data out of Binder and regexes.
        if (selectors.length() != members.size) return
        val safe = Regex("[A-Za-z0-9_-]{1,64}")
        if (members.any { !safe.matches(it) } ||
            (0 until selectors.length()).map { selectors.optString(it) }.toSet() != members) return
        onAutoPool?.invoke(members)
        val ranked = autoRates.filter { (tag, speed) -> tag in members && speed > 0 }
            .entries.sortedByDescending { it.value }
        if (ranked.size < 2 || ranked[0].value < 1.35 * ranked[1].value) return
        // leastLoad multiplies jitter by sqrt(cost). Limit the bonus to 10% and
        // preserve loss checks, fallback and the provider's original selectors.
        val cost = JSONObject().put("regexp", true).put("match", "^${ranked[0].key}$")
            .put("value", 0.81)
        settings.put("costs", JSONArray().put(cost))
    }

    /** Preserve provider routing and policies while enabling outbound byte counters. */
    private fun enableTrafficStats(root: JSONObject): JSONObject {
        if (!root.has("stats")) root.put("stats", JSONObject())
        val policy = root.optJSONObject("policy") ?: JSONObject()
        val system = policy.optJSONObject("system") ?: JSONObject()
        system.put("statsOutboundUplink", true)
        system.put("statsOutboundDownlink", true)
        root.put("policy", policy.put("system", system))
        return root
    }

    // The pinned Xray otherwise installs a zero-length QUIC connection ID
    // generator. Keep the standard QUIC IDs on mobile, without changing TLS
    // verification, server name or the transport selected by the provider.
    private fun mobileQuic() = JSONObject().put("quicParams", JSONObject()
        .put("disableChromeParrot", true))

    /** Native Xray 26.x Hysteria2 transport with QUIC keepalive and Salamander. */
    private fun hysteria2(raw: String): JSONObject {
        val uri = ShareLinkCodec.endpointUri(raw)
        val q = query(uri)
        val host = requireNotNull(uri.host) { "У Hysteria2 нет адреса сервера" }.removeSurrounding("[", "]")
        val auth = decode(uri.rawUserInfo ?: "")
        require(auth.isNotBlank()) { "В ссылке Hysteria2 нет пароля" }
        val stream = JSONObject()
            .put("network", "hysteria")
            .put("security", "tls")
            .put("hysteriaSettings", JSONObject().put("version", 2).put("auth", auth)
                .put("udpIdleTimeout", 60))
            .put("tlsSettings", JSONObject()
                .put("serverName", q["sni"] ?: q["peer"] ?: host)
                .put("alpn", JSONArray().apply {
                    (q["alpn"] ?: "h3").split(",").forEach { put(it) }
                })
                .put("fingerprint", q["fp"] ?: "chrome")
                .apply { applyCertificateOptions(q) })
        val finalmask = mobileQuic()
        finalmask.getJSONObject("quicParams").put("keepAlivePeriod", 15)
        // Xray 26.11.9 requires the port-hopping dialer to be the FIRST UDP mask.
        val masks = JSONArray()
        q["mport"]?.takeIf(String::isNotBlank)?.let { ports ->
            val interval = q["mportHopInt"]?.toIntOrNull()?.coerceAtLeast(5) ?: 30
            masks.put(JSONObject().put("type", "udphop").put("settings", JSONObject()
                .put("mode", "intervalRemote").put("remotePorts", ShareLinkCodec.checkedHopPorts(ports))
                .put("interval", interval)))
        }
        if (q["obfs"]?.lowercase() == "salamander") {
            val password = q["obfs-password"].orEmpty()
            require(password.isNotBlank()) { "У Salamander отсутствует пароль" }
            masks.put(JSONObject().put("type", "salamander")
                .put("settings", JSONObject().put("password", password)))
        } else if (!q["obfs"].isNullOrBlank()) {
            throw IllegalArgumentException("Эта маскировка Hysteria2 пока не поддерживается")
        }
        if (masks.length() > 0) finalmask.put("udp", masks)
        stream.put("finalmask", finalmask)
        return JSONObject()
            .put("protocol", "hysteria")
            .put("settings", JSONObject().put("version", 2).put("address", host).put("port", port(uri)))
            .put("streamSettings", stream)
    }

    private fun vless(raw: String): JSONObject {
        val uri = ShareLinkCodec.endpointUri(raw)
        val query = query(uri)
        val user = requireNotNull(uri.rawUserInfo?.let(::decode)) { "В VLESS-ссылке отсутствует UUID" }
        val outbound = JSONObject()
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject()
                .put("address", uri.host)
                .put("port", port(uri))
                .put("users", JSONArray().put(JSONObject()
                    .put("id", user)
                    .put("encryption", query["encryption"] ?: "none")
                    .put("flow", query["flow"] ?: ""),
                )),
            )))
        return addStream(outbound, query)
    }

    internal fun vmess(json: JSONObject): JSONObject {
        val query = mapOf(
            "type" to ((json.opt("net") as? String) ?: "tcp"),
            "security" to json.optString("tls"),
            "sni" to json.optString("sni"),
            "host" to json.optString("host"),
            "path" to json.optString("path"),
            "serviceName" to json.optString("path"),
            "headerType" to json.optString("type"),
            "mode" to json.optString("mode").ifBlank {
                json.optString("type").takeIf { json.optString("net") == "grpc" }.orEmpty()
            },
            "authority" to json.optString("authority"),
            "extra" to json.optString("extra"),
            "alpn" to json.optString("alpn"),
            "fp" to json.optString("fp"),
        ).filterValues(String::isNotBlank)
        val outbound = JSONObject()
            .put("protocol", "vmess")
            .put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject()
                .put("address", json.getString("add"))
                .put("port", json.optInt("port", 443))
                .put("users", JSONArray().put(JSONObject()
                    .put("id", json.getString("id"))
                    .put("alterId", json.optInt("aid", 0))
                    .put("security", json.optString("scy", "auto")),
                )),
            )))
        return addStream(outbound, query)
    }

    private fun trojan(raw: String): JSONObject {
        val uri = ShareLinkCodec.endpointUri(raw)
        val query = query(uri).toMutableMap().apply {
            // Trojan links default to TLS by protocol contract. Missing security
            // must never silently become plaintext when using the shared builder.
            if (this["security"].isNullOrBlank()) this["security"] = "tls"
        }
        require(query["security"]?.lowercase() in setOf("tls", "reality")) {
            "Trojan требует TLS или REALITY"
        }
        val outbound = JSONObject()
            .put("protocol", "trojan")
            .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("address", uri.host)
                .put("port", port(uri))
                .put("password", decode(uri.rawUserInfo ?: "")),
            )))
        return addStream(outbound, query)
    }

    private fun shadowsocks(raw: String): JSONObject {
        val credentials = ShareLinkCodec.shadowsocks(raw)
        return JSONObject()
            .put("protocol", "shadowsocks")
            .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("address", credentials.host)
                .put("port", credentials.port)
                .put("method", credentials.method)
                .put("password", credentials.password))))
    }

    // Pinned Xray uses "method" before "network" and may dial an independent XHTTP download.
    private fun validateStream(stream: JSONObject) {
        val key = if (!stream.isNull("method")) "method" else "network"
        val network = if (stream.isNull(key)) "tcp" else stream.optString(key).lowercase()
        requireTransport(network)
        val security = stream.optString("security").lowercase()
        require(security in setOf("", "none", "tls", "reality")) { "Неизвестный режим защиты Xray" }
        require(security != "reality" || network in setOf("raw", "tcp", "xhttp", "splithttp", "grpc")) {
            "Этот транспорт не поддерживает REALITY"
        }
        val xhttp = stream.optJSONObject("xhttpSettings") ?: stream.optJSONObject("splithttpSettings") ?: return
        val mode = xhttp.optString("mode")
        require(mode in setOf("", "auto", "stream-up", "stream-one", "packet-up")) { "Неверный режим XHTTP" }
        val options = if (xhttp.isNull("extra")) xhttp else xhttp.getJSONObject("extra")
        if (!options.isNull("downloadSettings")) {
            require(mode != "stream-one") { "Режим stream-one не поддерживает отдельный канал скачивания" }
            validateStream(options.getJSONObject("downloadSettings"))
        }
    }

    private fun requireTransport(network: String) {
        require(network !in setOf("quic", "h2", "h3", "http")) {
            "Старый транспорт $network удалён из Xray. Используйте XHTTP с ALPN h3 или Hysteria2."
        }
        require(network in ShareLinkCodec.xrayTransports) { "Неизвестный транспорт Xray" }
    }

    private fun addStream(outbound: JSONObject, query: Map<String, String>): JSONObject {
        val requested = (query["type"] ?: query["network"] ?: "tcp").lowercase()
        val network = when (requested) {
            "splithttp" -> "xhttp"
            "kcp" -> "mkcp"
            "websocket" -> "ws"
            else -> requested
        }
        if (network == "xhttp" && query["alpn"]?.split(',')?.any {
                it.trim().equals("h3", ignoreCase = true)
            } == true) {
            require((query["security"] ?: "none").equals("tls", ignoreCase = true)) {
                "XHTTP через HTTP/3 требует TLS и ALPN h3"
            }
        }
        val stream = JSONObject().put("network", network)
        when (network) {
            "raw", "tcp" -> if (query["headerType"].equals("http", ignoreCase = true)) {
                val request = JSONObject()
                query["path"]?.takeIf(String::isNotBlank)?.let { request.put("path", JSONArray(it.split(','))) }
                query["host"]?.takeIf(String::isNotBlank)?.let {
                    request.put("headers", JSONObject().put("Host", JSONArray(it.split(','))))
                }
                stream.put("rawSettings", JSONObject().put("header",
                    JSONObject().put("type", "http").put("request", request)))
            }
            "ws" -> stream.put("wsSettings", JSONObject().put("path", query["path"] ?: "/").apply {
                query["host"]?.takeIf(String::isNotBlank)?.let { put("host", it) }
            })
            "grpc" -> stream.put("grpcSettings", JSONObject()
                .put("serviceName", query["serviceName"] ?: query["path"] ?: "")
                .put("multiMode", query["mode"].equals("multi", ignoreCase = true))
                .apply { query["authority"]?.takeIf(String::isNotBlank)?.let { put("authority", it) } })
            "splithttp", "xhttp" -> {
                stream.put("network", "xhttp")
                // Mixed ALPN uses HTTP/2 in the pinned core.
                if (alpn(query) == listOf("h3")) stream.put("finalmask", mobileQuic())
                val settings = JSONObject().put("path", query["path"] ?: "/")
                    .put("host", query["host"] ?: "").put("mode", query["mode"] ?: "auto")
                query["extra"]?.takeIf(String::isNotBlank)?.let {
                    JsonInputBudget.validate(it)
                    val extra = runCatching { JSONObject(it) }.getOrElse {
                        throw IllegalArgumentException("Параметр extra в XHTTP должен содержать JSON-объект")
                    }
                    settings.put("extra", extra)
                }
                stream.put("xhttpSettings", settings)
            }
            "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject()
                .put("path", query["path"] ?: "/")
                .put("host", query["host"] ?: ""))
            "mkcp" -> stream.put("kcpSettings", JSONObject().apply {
                query["seed"]?.takeIf { it.isNotBlank() }?.let { put("seed", it) }
            })
        }
        when ((query["security"] ?: "").trim().lowercase()) {
            "tls" -> stream.put("security", "tls").put("tlsSettings", tls(query))
            "reality" -> stream.put("security", "reality").put("realitySettings", reality(query))
            "", "none" -> stream.put("security", "none")
            else -> throw IllegalArgumentException("Неизвестный режим защиты соединения. Проверьте параметр security в ссылке.")
        }
        validateStream(stream)
        return outbound.put("streamSettings", stream)
    }

    private fun alpn(query: Map<String, String>) =
        query["alpn"].orEmpty().split(',').map(String::trim).filter(String::isNotBlank)

    private fun tls(query: Map<String, String>) = JSONObject()
        .put("serverName", query["sni"] ?: query["serverName"] ?: "")
        .apply { applyCertificateOptions(query) }
        .put("alpn", JSONArray(alpn(query)))
        .put("fingerprint", query["fp"] ?: "chrome")

    private fun JSONObject.applyCertificateOptions(query: Map<String, String>) {
        val pin = query["pcs"] ?: query["pinSHA256"] ?: query["pinnedPeerCertSha256"]
        pin?.takeIf { it.isNotBlank() }?.let { put("pinnedPeerCertSha256", it) }
        query["vcn"]?.takeIf { it.isNotBlank() }?.let { put("verifyPeerCertByName", it) }
        val insecure = listOf("allowInsecure", "insecure", "allow_insecure").any {
            query[it] == "1" || query[it].equals("true", ignoreCase = true)
        }
        require(!insecure || !pin.isNullOrBlank()) {
            "Ядру нужен проверяемый сертификат. Запросите ссылку с отпечатком SHA-256 или доверенным сертификатом."
        }
    }

    private fun reality(query: Map<String, String>) = JSONObject()
        .put("serverName", query["sni"] ?: query["serverName"] ?: "")
        .put("publicKey", query["pbk"] ?: query["publicKey"] ?: "")
        .put("shortId", query["sid"] ?: query["shortId"] ?: "")
        .put("fingerprint", query["fp"] ?: query["fingerprint"] ?: "chrome")
        .put("spiderX", query["spx"] ?: query["spiderX"] ?: "/")

    private fun query(uri: URI): Map<String, String> = uri.rawQuery.orEmpty()
        .split('&').filter { it.isNotBlank() }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
        }

    private fun port(uri: URI): Int = uri.port.takeIf { it > 0 } ?: 443
    private fun decode(value: String): String = ShareLinkCodec.percentDecode(value)
}
