package xyz.wraithnet.phantom.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SingBoxBridgeConfigTest {
    private val tuic = "tuic://0e30184e-81b9-4ac0-9e43-e47b9c6ad0aa:abc%2Bdef%40ghi@" +
        "solar.veor.pro:25443?congestion_control=cubic&alpn=h3&sni=solar.veor.pro&allow_insecure=0#SE"

    @Test fun tuicLinkImportPersistsProfile() {
        val result = SubscriptionParser.parse(tuic)
        assertEquals(1, result.servers.size)
        assertEquals("tuic", result.servers.single().scheme)
        assertEquals("SE", result.servers.single().name)
    }

    @Test fun realTuicConfigHasValidTLSAndNativeUdpParameters() {
        val config = JSONObject(SingBoxBridgeConfig.fromShareLink(tuic, 39121, bridgePassword = "fixture"))
        assertTrue("Android must protect sing-box QUIC sockets from its VPN loop",
            config.getJSONObject("route").getBoolean("auto_detect_interface"))
        val local = config.getJSONArray("inbounds").getJSONObject(0)
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("shadowsocks", local.getString("type"))
        assertEquals("aes-128-gcm", local.getString("method"))
        assertEquals("fixture", local.getString("password"))
        assertEquals("127.0.0.1", local.getString("listen"))
        assertEquals(39121, local.getInt("listen_port"))
        assertEquals("tuic", outbound.getString("type"))
        assertEquals("solar.veor.pro", outbound.getString("server"))
        assertEquals(25443, outbound.getInt("server_port"))
        assertEquals("abc+def@ghi", outbound.getString("password"))
        assertEquals("h3", outbound.getJSONObject("tls").getJSONArray("alpn").getString(0))
        assertFalse(outbound.getJSONObject("tls").getBoolean("insecure"))
    }

    @Test fun resolvedServerAddressKeepsOriginalTLSIdentity() {
        val json = JSONObject(SingBoxBridgeConfig.fromShareLink(tuic, 39121, "203.0.113.21", bridgePassword = "fixture"))
        val outbound = json.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("203.0.113.21", outbound.getString("server"))
        assertEquals("solar.veor.pro", outbound.getJSONObject("tls").getString("server_name"))
        assertEquals("0e30184e-81b9-4ac0-9e43-e47b9c6ad0aa",
            outbound.getString("uuid"))
    }

    @Test fun realAnyTLSConfigIsSupported() {
        val json = JSONObject(SingBoxBridgeConfig.fromShareLink(
            "anytls://my%40password@example.org:443?sni=edge.example.org", 39821, bridgePassword = "fixture"))
        val outbound = json.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("anytls", outbound.getString("type"))
        assertEquals("my@password", outbound.getString("password"))
        assertEquals("edge.example.org",
            outbound.getJSONObject("tls").getString("server_name"))
    }

    @Test fun bridgeRoutesAllTcpUdpViaAuthenticatedAead() {
        val root = JSONObject(XrayConfigBuilder.buildEncryptedBridge(39918, "fixture"))
        val proxy = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("shadowsocks", proxy.getString("protocol"))
        val server = proxy.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("127.0.0.1", server.getString("address"))
        assertEquals(39918, server.getInt("port"))
        assertEquals("aes-128-gcm", server.getString("method"))
        assertEquals("fixture", server.getString("password"))
        assertEquals("tcp,udp", root.getJSONObject("routing")
            .getJSONArray("rules").getJSONObject(0).getString("network"))
    }

    @Test fun rejectsMissingCredentialsAndInvalidHost() {
        for (link in listOf(
            "tuic://user@example.org:443",
            "tuic://invalid:password@example.org:443",
            "tuic://00000000-0000-0000-0000-000000000001:secret@example.org:0",
            "anytls://@example.org:443"
        )) {
            assertThrows(Exception::class.java) {
                SingBoxBridgeConfig.fromShareLink(link, 38001, bridgePassword = "fixture")
            }
        }
    }

    @Test fun tuicUsesRealNativeLatencyWithoutChangingOtherProtocolPings() {
        assertTrue(ProtocolSupport.usesNativeLatency("tuic"))
        assertTrue(ProtocolSupport.usesNativeLatency("TUIC"))
        for (scheme in listOf("vless", "xray", "json", "hysteria2", "hy2",
            "anytls", "ss", "vmess", "trojan")) {
            assertFalse("Preserve legacy TCP RTT for $scheme",
                ProtocolSupport.usesNativeLatency(scheme))
        }
    }

    @Test fun tuicPreservesExplicitUdpRelayAndKeepaliveSettings() {
        val config = JSONObject(SingBoxBridgeConfig.fromShareLink(
            tuic.substringBefore('?') +
                "?udp_relay_mode=quic&heartbeat=15s&congestion_control=bbr" +
                "&zero_rtt_handshake=true", 39121, bridgePassword = "fixture"))
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("quic", outbound.getString("udp_relay_mode"))
        assertEquals("15s", outbound.getString("heartbeat"))
        assertEquals("bbr", outbound.getString("congestion_control"))
        assertTrue(outbound.getBoolean("zero_rtt_handshake"))
        assertFalse(outbound.has("udp_over_stream"))
        val defaults = JSONObject(SingBoxBridgeConfig.fromShareLink(tuic, 39121, bridgePassword = "fixture"))
            .getJSONArray("outbounds").getJSONObject(0)
        assertFalse("Do not silently alter provider UDP defaults",
            defaults.has("udp_relay_mode"))
        assertFalse(defaults.has("heartbeat"))
        assertFalse(defaults.has("udp_over_stream"))
    }

    @Test fun tuicSupportsUdpOverStreamOnlyWhenExplicitlySelected() {
        val config = JSONObject(SingBoxBridgeConfig.fromShareLink(
            tuic.substringBefore('?') + "?udp_over_stream=1", 39121, bridgePassword = "fixture"))
        assertTrue(config.getJSONArray("outbounds").getJSONObject(0)
            .getBoolean("udp_over_stream"))
    }

    @Test fun tuicRejectsMutuallyExclusiveUdpModes() {
        assertThrows(Exception::class.java) {
            SingBoxBridgeConfig.fromShareLink(
                tuic.substringBefore('?') + "?udp_relay_mode=quic&udp_over_stream=true", 39121, bridgePassword = "fixture")
        }
        assertThrows(Exception::class.java) {
            SingBoxBridgeConfig.fromShareLink(
                tuic.substringBefore('?') + "?udp_relay_mode=invalid", 39121, bridgePassword = "fixture")
        }
    }

    @Test fun mixedSubscriptionDoesNotDiscardTuic() {
        val links = tuic + "\n" + "vless://00000000-0000-0000-0000-000000000001@v.example.org:443?type=xhttp#VLESS"
        val result = SubscriptionParser.parse(links)
        assertEquals(2, result.servers.size)
        assertTrue(result.servers.any { it.scheme == "tuic" })
        assertTrue(result.servers.any { it.scheme == "vless" })
    }
}
