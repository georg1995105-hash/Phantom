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
