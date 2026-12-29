package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProxyEgressProofTest {
    @Test fun standardShareKeysAndBase64SubscriptionsUseTheSameProtectedProof() {
        val accounts = listOf(
            "vless://00000000-0000-0000-0000-000000000001@edge.example:443?security=tls&type=xhttp",
            "trojan://fixture-password@edge.example:443?sni=edge.example",
            "ss://aes-256-gcm:fixture-password@edge.example:8388",
            "vmess://" + java.util.Base64.getEncoder().encodeToString(
                """{"add":"edge.example","port":443,"id":"00000000-0000-0000-0000-000000000001",
                    "net":"ws","tls":"tls","sni":"edge.example"}""".toByteArray(),
            ),
        )
        val plain = accounts.joinToString("\n")
        val encoded = java.util.Base64.getEncoder().encodeToString(plain.toByteArray())
        for (subscription in listOf(plain, encoded)) {
            val parsed = SubscriptionParser.parse(subscription)
            assertEquals(setOf("vless", "trojan", "ss", "vmess"), parsed.servers.map { it.scheme }.toSet())
            for (profile in parsed.servers) {
                val config = XrayConfigBuilder.build(profile)
                val strict = JSONObject(XrayConfigBuilder.withProxyEgressCheck(config, 38002, "proof-key"))
                val rule = strict.getJSONObject("routing").getJSONArray("rules").getJSONObject(0)
                assertEquals("proxy", rule.getString("outboundTag"))
                assertEquals("phantom-egress-proof-key", rule.getJSONArray("inboundTag").getString(0))
            }
        }
        assertEquals("vless", SubscriptionParser.parse(accounts.first()).servers.single().scheme)
    }

    @Test fun directExceptionCannotProduceConnectedButStillAppliesToUserTraffic() {
        val source = JSONObject(XrayConfigBuilder.buildSocksBridge(38001, "session-key"))
        val originalRules = JSONArray().put(JSONObject().put("type", "field")
            .put("domain", JSONArray().put("domain:cloudflare.com")).put("outboundTag", "direct"))
            .put(JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", "proxy"))
        source.getJSONObject("routing").put("rules", originalRules)
        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(source.toString(), 38002, "proof-key"))
        val rules = result.getJSONObject("routing").getJSONArray("rules")
        val strict = rules.getJSONObject(0)
        assertEquals("phantom-egress-proof-key", strict.getJSONArray("inboundTag").getString(0))
        val blocked = strict.getString("outboundTag")
        assertEquals("blackhole", (0 until result.getJSONArray("outbounds").length())
            .map { result.getJSONArray("outbounds").getJSONObject(it) }.single { it.getString("tag") == blocked }.getString("protocol"))
        assertEquals("direct", rules.getJSONObject(rules.length() - 2).getString("outboundTag"))
        assertFalse(rules.getJSONObject(rules.length() - 2).has("inboundTag"))
        assertEquals("proxy", rules.getJSONObject(1).getString("outboundTag"))
    }

    @Test fun mixedBalancerAndDirectFallbackRemainUnconfirmedWithoutChangingBalancer() {
        val source = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        source.getJSONObject("routing").put("balancers", JSONArray().put(JSONObject()
            .put("tag", "auto").put("selector", JSONArray().put("")).put("fallbackTag", "direct")))
            .put("rules", JSONArray().put(JSONObject().put("type", "field").put("balancerTag", "auto")))
        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(source.toString(), 38002, "proof-key"))
        val strict = result.getJSONObject("routing").getJSONArray("rules").getJSONObject(0)
        assertFalse(strict.has("balancerTag"))
        assertTrue(strict.getString("outboundTag").contains("egress-block"))
        val selectors = result.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0).getJSONArray("selector")
        assertEquals(setOf("proxy", "direct", "block"), (0 until selectors.length()).map(selectors::getString).toSet())
        assertEquals("direct", result.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0).getString("fallbackTag"))
    }

    @Test fun nativeSelectorSemanticsNeverHideADirectHandler() {
        val base = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        base.getJSONArray("outbounds").put(JSONObject("""{"tag":" ","protocol":"freedom"}"""))
        val routing = base.getJSONObject("routing")
        val pool = JSONObject("""{"tag":"auto","selector":["proxy"," "],"fallbackTag":"proxy"}""")
        routing.put("balancers", JSONArray().put(pool))
            .put("rules", JSONArray("""[{"type":"field","network":"tcp","balancerTag":"auto"}]"""))
        fun proof() = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val first = proof().getJSONObject("routing").getJSONArray("rules").getJSONObject(0)
        assertFalse(first.has("balancerTag"))
        assertTrue(first.getString("outboundTag").endsWith("egress-block"))
        pool.put("selector", JSONArray("""["proxy",null]"""))
        assertThrows(IllegalArgumentException::class.java) { proof() }
        pool.put("selector", JSONArray().put("proxy,direct"))
        base.put("observatory", JSONObject("""{"subjectSelector":["proxy","direct"]}"""))
        assertThrows(IllegalArgumentException::class.java) { proof() }
    }

    @Test fun ambiguousAndDynamicRoutesCannotBeAttested() {
        val base = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        val rule = JSONObject("""{"type":"field","outboundTag":"proxy","OutboundTag":"direct","port":443}""")
        base.getJSONObject("routing").put("rules", JSONArray().put(rule))
        assertThrows(IllegalArgumentException::class.java) {
            XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key")
        }
        rule.remove("OutboundTag")
        base.put("api", JSONObject().put("services", JSONArray().put("RoutingService")))
        assertThrows(IllegalArgumentException::class.java) {
            XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key")
        }
    }

    @Test fun onlyProvenOutboundsAndDetoursCanReceiveProofTraffic() {
        val base = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        val outbounds = base.getJSONArray("outbounds")
        outbounds.put(JSONObject("""{"tag":"reinject","protocol":"loopback"}"""))
        outbounds.put(JSONObject("""{"tag":"direct-alias","protocol":"direct"}"""))
        outbounds.put(JSONObject("""{"tag":"unknown","protocol":"dns"}"""))
        outbounds.put(JSONObject("""{"tag":"chain","protocol":"vless",
            "streamSettings":{"sockopt":{"dialerProxy":"proxy"}}}"""))
        outbounds.put(JSONObject("""{"tag":"bad-chain","protocol":"vless",
            "streamSettings":{"xhttpSettings":{"extra":{"downloadSettings":{"sockopt":{"dialerProxy":"reinject"}}}}}}"""))
        outbounds.put(JSONObject("""{"tag":"cycle","protocol":"vless",
            "streamSettings":{"sockopt":{"dialerProxy":"cycle"}}}"""))
        val selected = listOf("reinject", "direct-alias", "unknown", "bad-chain", "cycle", "missing", "chain")
        val originalRules = JSONArray()
        for ((index, tag) in selected.withIndex()) originalRules.put(JSONObject()
            .put("type", "field").put("port", 8000 + index).put("outboundTag", tag))
        base.getJSONObject("routing").put("rules", originalRules)

        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val rules = result.getJSONObject("routing").getJSONArray("rules")
        for (index in 0 until selected.lastIndex) {
            assertTrue(rules.getJSONObject(index).getString("outboundTag").endsWith("egress-block"))
        }
        assertEquals("chain", rules.getJSONObject(selected.lastIndex).getString("outboundTag"))
        for (index in selected.indices) {
            assertEquals(originalRules.getJSONObject(index).toString(),
                rules.getJSONObject(index + selected.size + 1).toString())
        }
    }

    @Test fun vlessSocketConnectorIsNotPayloadEgress() {
        val base = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        val outbounds = base.getJSONArray("outbounds")
        val definitions = listOf(
            """{"tag":"socket-direct","protocol":"freedom","settings":{"domainStrategy":"UseIP"}}""",
            """{"tag":"redirected","protocol":"freedom","settings":{"redirect":"127.0.0.1:8080"}}""",
            """{"tag":"folded","protocol":"freedom","Settings":{}}""",
            """{"tag":"reinject","protocol":"loopback"}""",
            """{"tag":"good","protocol":"vless","streamSettings":{"sockopt":{"dialerProxy":"socket-direct"}}}""",
            """{"tag":"download","protocol":"vless","streamSettings":{"network":"xhttp","xhttpSettings":{"extra":{"downloadSettings":{"sockopt":{"dialerProxy":"socket-direct"}}}}}}""",
            """{"tag":"redirect-chain","protocol":"vless","streamSettings":{"sockopt":{"dialerProxy":"redirected"}}}""",
            """{"tag":"legacy","protocol":"vless","proxySettings":{"tag":"socket-direct"}}""",
            """{"tag":"other","protocol":"vmess","streamSettings":{"sockopt":{"dialerProxy":"socket-direct"}}}""",
            """{"tag":"unknown-position","protocol":"vless","streamSettings":{"arbitrary":{"dialerProxy":"socket-direct"}}}""",
            """{"tag":"folded-chain","protocol":"vless","streamSettings":{"sockopt":{"dialerProxy":"folded"}}}""",
            """{"tag":"reinject-chain","protocol":"vless","streamSettings":{"sockopt":{"dialerProxy":"reinject"}}}""",
            """{"tag":"cycle","protocol":"vless","streamSettings":{"sockopt":{"dialerProxy":"cycle"}}}"""
        )
        definitions.forEach { outbounds.put(JSONObject(it)) }
        val allowed = setOf("good", "download")
        val selected = listOf("good", "download", "socket-direct", "redirect-chain", "legacy", "other",
            "unknown-position", "folded-chain", "reinject-chain", "cycle")
        val originalRules = JSONArray()
        selected.forEachIndexed { index, tag ->
            originalRules.put(JSONObject().put("type", "field").put("port", 8000 + index).put("outboundTag", tag))
        }
        base.getJSONObject("routing").put("rules", originalRules)
        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val rules = result.getJSONObject("routing").getJSONArray("rules")
        selected.forEachIndexed { index, tag ->
            val route = rules.getJSONObject(index).getString("outboundTag")
            if (tag in allowed) assertEquals(tag, route)
            else assertTrue("$tag gained a payload egress", route.endsWith("egress-block"))
            assertEquals(originalRules.getJSONObject(index).toString(),
                rules.getJSONObject(index + selected.size + 1).toString())
        }
    }

    @Test fun balancersCannotFallBackToUnsafeDefaultOrSelectReinjection() {
        val base = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        val outbounds = base.getJSONArray("outbounds")
        outbounds.put(0, JSONObject("""{"protocol":"freedom","tag":"direct-default"}"""))
        outbounds.put(JSONObject("""{"protocol":"socks","tag":"proxy-tcp"}"""))
        outbounds.put(JSONObject("""{"protocol":"loopback","tag":"proxy-reinject"}"""))
        outbounds.put(JSONObject("""{"protocol":"freedom"}"""))
        val route = base.getJSONObject("routing")
        route.put("balancers", JSONArray("""[
            {"tag":"mixed","selector":"proxy-","fallbackTag":"block"},
            {"tag":"unsafe-fallback","selector":["proxy-tcp"]},
            {"tag":"safe","selector":["proxy-tcp"],"fallbackTag":"block"}
        ]"""))
        route.put("rules", JSONArray("""[
            {"type":"field","port":8001,"balancerTag":"mixed"},
            {"type":"field","port":8002,"balancerTag":"unsafe-fallback"},
            {"type":"field","port":8003,"balancerTag":"safe"}
        ]"""))

        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val rules = result.getJSONObject("routing").getJSONArray("rules")
        for (index in listOf(0, 1, 3)) {
            assertTrue(rules.getJSONObject(index).getString("outboundTag").endsWith("egress-block"))
        }
        assertEquals("safe", rules.getJSONObject(2).getString("balancerTag"))
        assertEquals("mixed", rules.getJSONObject(4).getString("balancerTag"))
    }

    @Test fun countryFallbackUsesIsolatedRoutesAndPreservesOrdinaryRouting() {
        val base = countryFallback()
        val providerRouting = base.getJSONObject("routing")
        val providerRules = providerRouting.getJSONArray("rules")
        val providerBalancers = providerRouting.getJSONArray("balancers")
        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val routing = result.getJSONObject("routing")
        val rules = routing.getJSONArray("rules")
        val balancers = routing.getJSONArray("balancers")
        val outbounds = result.getJSONArray("outbounds")
        val proofRules = (0 until rules.length() - providerRules.length()).map(rules::getJSONObject)
        fun rulesFor(tag: String) = proofRules.filter { rule ->
            val owners = rule.getJSONArray("inboundTag")
            (0 until owners.length()).any { owners.getString(it) == tag }
        }
        fun balancer(tag: String) = (0 until balancers.length()).map(balancers::getJSONObject)
            .single { it.getString("tag") == tag }

        var scope = "phantom-egress-proof-key"
        for (remote in listOf("proxy", "se", "fi", "nl")) {
            val scopedRules = rulesFor(scope)
            assertTrue("Direct exceptions must fail closed even after reinjection",
                scopedRules.first().getString("outboundTag").endsWith("egress-block"))
            val selected = balancer(scopedRules[1].getString("balancerTag"))
            assertEquals(remote, selected.getJSONArray("selector").getString(0))
            val fallback = selected.getString("fallbackTag")
            if (remote == "nl") {
                assertEquals("block", fallback)
            } else {
                val loop = (0 until outbounds.length()).map(outbounds::getJSONObject)
                    .single { it.getString("tag") == fallback }
                scope = loop.getJSONObject("settings").getString("inboundTag")
                assertFalse(scope.startsWith("failover-"))
            }
        }
        for (i in 0 until providerBalancers.length()) {
            assertEquals(providerBalancers.getJSONObject(i).toString(), balancers.getJSONObject(i).toString())
        }
        for (i in 0 until providerRules.length()) {
            assertEquals(providerRules.getJSONObject(i).toString(),
                rules.getJSONObject(rules.length() - providerRules.length() + i).toString())
        }
    }

    @Test fun dedicatedFallbackWithoutNetworkMatchesItsInbound() {
        val base = countryFallback()
        base.getJSONObject("routing").getJSONArray("rules").getJSONObject(3).remove("network")
        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val routing = result.getJSONObject("routing")
        // All three provider loopbacks get their isolated proof balancers.
        assertEquals(7, routing.getJSONArray("balancers").length())
    }

    @Test fun fallbackCanRouteByPolicyToAProxyOrAnotherBalancer() {
        val base = countryFallback()
        val routing = base.getJSONObject("routing")
        val providerRules = routing.getJSONArray("rules")
        val addedPolicy = JSONObject("""
            {"type":"field","inboundTag":["reserve-a","auxiliary"],"network":["TCP"],
             "domain":["domain:example.net"],"outboundTag":null,"balancerTag":"balancer-fi"}
        """.trimIndent())
        providerRules.getJSONObject(1).put("inboundTag", JSONArray().put("reserve-a").put("auxiliary"))
        providerRules.getJSONObject(1).put("network", JSONArray().put("tcp").put("udp")).remove("type")
        providerRules.getJSONObject(3).remove("balancerTag")
        providerRules.getJSONObject(3).put("outboundTag", "nl")
        val outbounds = base.getJSONArray("outbounds")
        val loop = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.getString("tag") == "loop-se" }
        loop.getJSONObject("settings").put("inboundTag", "reserve-a")
        routing.put("rules", JSONArray().put(addedPolicy).apply {
            for (i in 0 until providerRules.length()) put(providerRules.getJSONObject(i))
        })

        val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
        val verified = result.getJSONObject("routing")
        assertEquals(7, verified.getJSONArray("balancers").length())
        val isolatedPolicy = verified.getJSONArray("rules").getJSONObject(0)
        assertEquals("domain:example.net", isolatedPolicy.getJSONArray("domain").getString(0))
        assertTrue(isolatedPolicy.getString("balancerTag").contains("phantom-egress-proof-key"))
        val proofRules = verified.getJSONArray("rules")
        assertTrue((0 until proofRules.length()).map(proofRules::getJSONObject).any {
            it.optString("outboundTag") == "nl" &&
                it.getJSONArray("inboundTag").getString(0).contains("phantom-egress-proof-key")
        })
    }

    @Test fun cyclicAndDirectCountryFallbacksCannotProveEgress() {
        for (fallback in listOf("loop-se", "direct", "missing")) {
            val base = countryFallback()
            base.getJSONObject("routing").getJSONArray("balancers").getJSONObject(3)
                .put("fallbackTag", fallback)
            val result = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key"))
            val routing = result.getJSONObject("routing")
            assertEquals(4, routing.getJSONArray("balancers").length())
            val mainRule = routing.getJSONArray("rules").getJSONObject(1)
            assertTrue(mainRule.getString("outboundTag").endsWith("egress-block"))
        }
    }

    @Test fun subscriptionDirectExceptionsUseOnlyProvenProxyWithoutChangingHealthOrTunRules() {
        val base = countryFallback()
        val routing = base.getJSONObject("routing")
        val providerRules = routing.getJSONArray("rules")
        val rules = JSONArray()
        rules.put(JSONObject().put("type", "field")
            .put("domain", JSONArray().put("full:never.example")).put("outboundTag", "block"))
        rules.put(JSONObject().put("type", "field")
            .put("ip", JSONArray().put("203.0.113.42")).put("outboundTag", "direct"))
        for (i in 0 until providerRules.length()) rules.put(providerRules.get(i))
        routing.put("rules", rules)
        val root = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key", 38003))
        val r = root.getJSONObject("routing")
        val rr = r.getJSONArray("rules")
        val bb = r.getJSONArray("balancers")
        val oo = root.getJSONArray("outbounds")
        val allOut = (0 until oo.length()).map(oo::getJSONObject)
        val allBalancers = (0 until bb.length()).map(bb::getJSONObject)
        val copies = (0 until rr.length() - rules.length()).map(rr::getJSONObject)
        fun scoped(tag: String) = copies.filter {
            val tags = it.optJSONArray("inboundTag")
            tags != null && (0 until tags.length()).any { i -> tags.getString(i) == tag }
        }
        fun selected(tag: String) = allBalancers.single { it.getString("tag") == tag }
        var health = "phantom-egress-proof-key"
        var subscription = "phantom-subscription-proof-key"
        for (remote in listOf("proxy", "se", "fi", "nl")) {
            val healthRules = scoped(health)
            val subscriptionRules = scoped(subscription)
            assertEquals("block", subscriptionRules[0].getString("outboundTag"))
            assertTrue(healthRules[1].getString("outboundTag").endsWith("egress-block"))
            assertTrue(healthRules[2].getString("outboundTag").endsWith("egress-block"))
            assertFalse(subscriptionRules.any { it.optString("outboundTag") == "direct" || it.has("ip") })
            assertEquals("full:never.example", subscriptionRules[0].getJSONArray("domain").getString(0))
            val hb = selected(healthRules[3].getString("balancerTag"))
            val sb = selected(subscriptionRules[1].getString("balancerTag"))
            assertEquals(remote, hb.getJSONArray("selector").getString(0))
            assertEquals(remote, sb.getJSONArray("selector").getString(0))
            if (remote != "nl") {
                val h = allOut.single { it.getString("tag") == hb.getString("fallbackTag") }
                val sub = allOut.single { it.getString("tag") == sb.getString("fallbackTag") }
                health = h.getJSONObject("settings").getString("inboundTag")
                subscription = sub.getJSONObject("settings").getString("inboundTag")
                assertNotEquals(health, subscription)
            } else {
                assertEquals("block", hb.getString("fallbackTag"))
                assertEquals("block", sb.getString("fallbackTag"))
            }
        }
        for (i in 0 until rules.length()) {
            assertEquals(rules.getJSONObject(i).toString(), rr.getJSONObject(rr.length() - rules.length() + i).toString())
        }
    }

    @Test fun subscriptionCannotTurnUnprovenOrAmbiguousFreedomIntoForwarding() {
        val base = JSONObject(XrayConfigBuilder.buildSocksBridge(38001))
        val out = base.getJSONArray("outbounds")
        out.put(JSONObject().put("tag", "unsafe").put("protocol", "freedom")
            .put("settings", JSONObject().put("redirect", "127.0.0.1:1234")))
        // An unknown or special outbound remains an explicit denial. Only
        // a unique plain direct exception can be skipped.
        base.getJSONObject("routing").put("rules", JSONArray()
            .put(JSONObject().put("type", "field").put("domain", JSONArray().put("full:unsafe.example"))
                .put("outboundTag", "unsafe"))
            .put(JSONObject().put("type", "field").put("network", "tcp").put("outboundTag", "proxy")))
        val root = JSONObject(XrayConfigBuilder.withProxyEgressCheck(base.toString(), 38002, "proof-key", 38003))
        val rr = root.getJSONObject("routing").getJSONArray("rules")
        val first = (0 until rr.length()).map(rr::getJSONObject).first {
            val tags = it.optJSONArray("inboundTag")
            tags != null && (0 until tags.length()).any { i -> tags.getString(i) == "phantom-subscription-proof-key" }
        }
        assertTrue(first.getString("outboundTag").endsWith("egress-block"))
    }

    @Test fun twoAuthenticatedRoutesAreRevokedAtomicallyOnSameProfileReconnect() {
        val raw = "test-profile"
        try {
            ActiveVpnSubscriptionProxy.publish(38001, "session1", raw, 38002)
            val digest = ActiveVpnSubscriptionProxy.digestForProfile(raw)
            val sub = requireNotNull(ActiveVpnSubscriptionProxy.forDigest(digest))
            val proof = requireNotNull(ActiveVpnSubscriptionProxy.forDigest(digest, strictEgress = true))
            assertEquals(38001, sub.port)
            assertEquals(38002, proof.port)
            assertTrue(ActiveVpnSubscriptionProxy.isActive(sub))
            assertTrue(ActiveVpnSubscriptionProxy.isActive(proof))
            ActiveVpnSubscriptionProxy.publish(38003, "session2", raw, 38004)
            assertFalse(ActiveVpnSubscriptionProxy.isActive(sub))
            assertFalse(ActiveVpnSubscriptionProxy.isActive(proof))
            assertEquals(38003, ActiveVpnSubscriptionProxy.forDigest(digest)?.port)
            assertEquals(38004, ActiveVpnSubscriptionProxy.forDigest(digest, true)?.port)
            ActiveVpnSubscriptionProxy.clear()
            assertNull(ActiveVpnSubscriptionProxy.forDigest(digest))
            assertNull(ActiveVpnSubscriptionProxy.forDigest(digest, true))
        } finally { ActiveVpnSubscriptionProxy.clear() }
    }

    private fun countryFallback(): JSONObject = JSONObject(XrayConfigBuilder.buildSocksBridge(38001)).apply {
        val outbounds = getJSONArray("outbounds")
        for (remote in listOf("se", "fi", "nl")) {
            outbounds.put(JSONObject().put("tag", remote).put("protocol", "vless"))
            outbounds.put(JSONObject().put("tag", "loop-$remote").put("protocol", "loopback")
                .put("settings", JSONObject().put("inboundTag", "failover-$remote")))
        }
        getJSONObject("routing").put("balancers", JSONArray("""
            [
              {"tag":"balancer-de","selector":["proxy"],"fallbackTag":"loop-se","strategy":{"type":"roundRobin"}},
              {"tag":"balancer-se","selector":["se"],"fallbackTag":"loop-fi","strategy":{"type":"roundRobin"}},
              {"tag":"balancer-fi","selector":["fi"],"fallbackTag":"loop-nl","strategy":{"type":"roundRobin"}},
              {"tag":"balancer-nl","selector":["nl"],"fallbackTag":"block","strategy":{"type":"roundRobin"}}
            ]
        """.trimIndent())).put("rules", JSONArray("""
            [
              {"type":"field","domain":["domain:direct.example"],"outboundTag":"direct"},
              {"type":"field","network":"tcp,udp","inboundTag":["failover-se"],"balancerTag":"balancer-se"},
              {"type":"field","network":"tcp,udp","inboundTag":["failover-fi"],"balancerTag":"balancer-fi"},
              {"type":"field","network":"tcp,udp","inboundTag":["failover-nl"],"balancerTag":"balancer-nl"},
              {"type":"field","network":"tcp,udp","balancerTag":"balancer-de"}
            ]
        """.trimIndent()))
    }

    @Test fun bridgeCredentialsAreOnTheActualNativeSchema() {
        val root = JSONObject(XrayConfigBuilder.buildEncryptedBridge(38001, "session-secret"))
        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("shadowsocks", outbound.getString("protocol"))
        val server = outbound.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("127.0.0.1", server.getString("address"))
        assertEquals("aes-128-gcm", server.getString("method"))
        assertEquals("session-secret", server.getString("password"))
        assertThrows(IllegalArgumentException::class.java) { XrayConfigBuilder.buildEncryptedBridge(38001, "") }
    }
}
