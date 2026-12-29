package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProxyEgressProofTest {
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
