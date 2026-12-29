package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

/** Panel-independent profile imports: Marzban/3x-ui-style share URLs and lists. */
class UniversalSubscriptionImportTest {
    private val vless =
        "vless://00000000-0000-0000-0000-000000000001@vpn.example.org:443?type=xhttp&security=reality#Sweden"
    private val trojan =
        "trojan://examplePassword@proxy.example.org:443?security=tls#Netherlands"

    @Test fun requestsProviderJsonOnlyForThePhantomSubscriptionEndpoint() {
        val original = "https://sub2.wraithnet.xyz/testOnlyId016ABC"
        assertEquals("$original/json", SubscriptionFetcher.requestUrl(original))
        assertEquals("$original/json?platform=android",
            SubscriptionFetcher.requestUrl("$original/?platform=android"))
        assertEquals("$original/json", SubscriptionFetcher.requestUrl("$original/json"))
        val unchanged = listOf(
            "https://sub.example.org/testOnlyId016ABC",
            "https://sub2.wraithnet.xyz.example.org/testOnlyId016ABC",
            "https://sub2.wraithnet.xyz:8443/testOnlyId016ABC",
            "http://sub2.wraithnet.xyz/testOnlyId016ABC",
            "$original/clash",
            "https://sub2.wraithnet.xyz/",
        )
        unchanged.forEach { assertEquals(it, SubscriptionFetcher.requestUrl(it)) }
    }

    @Test fun importSingleVlessLink() {
        val parsed = SubscriptionParser.parse(vless)
        assertEquals(1, parsed.servers.size)
        assertEquals("vless", parsed.servers.single().scheme)
        assertEquals("Sweden", parsed.servers.single().name)
    }

    @Test fun importStandardBase64SubscriptionWithMultipleProtocols() {
        val content = "$vless\n$trojan\n"
        val encoded = Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8))
        val parsed = SubscriptionParser.parse(encoded, "Other VPN subscription")
        assertEquals("Other VPN subscription", parsed.title)
        assertEquals(2, parsed.servers.size)
        assertEquals(listOf("vless", "trojan"), parsed.servers.map { it.scheme })
    }

    @Test fun importUrlSafeUnpaddedBase64Subscriptions() {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("$vless\n$trojan".toByteArray(Charsets.UTF_8))
        assertEquals(2, SubscriptionParser.parse(encoded).servers.size)
    }

    @Test fun mixedSubscriptionKeepsTuicAnyTlsHysteria2AndVless() {
        val tuic = "tuic://00000000-0000-0000-0000-000000000002:secret@se.example.org:25443?sni=se.example.org#TUIC"
        val anytls = "anytls://secret@se.example.org:443?sni=se.example.org#AnyTLS"
        val hy2 = "hysteria2://secret@de.example.org:443?sni=de.example.org#Germany"
        val mixed = listOf(tuic, vless, hy2, anytls).joinToString("\n")
        val subscription = SubscriptionParser.parse(mixed)
        assertEquals(4, subscription.servers.size)
        assertEquals(listOf("tuic", "vless", "hysteria2", "anytls"),
            subscription.servers.map { it.scheme })
        assertTrue(subscription.servers.all { ProtocolSupport.isSupported(it.scheme) })
    }

    @Test fun brokenVmessAndShadowsocksCannotReplaceAWorkingFeed() {
        fun b64(value: String) = Base64.getEncoder().encodeToString(value.toByteArray())
        val broken = listOf(
            "vmess://%%%#DE",
            "vmess://" + b64("{}"),
            "vmess://" + b64("""{"add":"vm.example","id":"123","net":"quic"}"""),
            "vmess://" + b64("""{"add":"vm.example","id":"123","net":"unknown-network"}"""),
            "vmess://" + b64("""{"add":"vm.example","id":"${"a".repeat(31)}"}"""),
            "vmess://" + b64("""{"add":"vm.example","id":"${"я".repeat(16)}"}"""),
            "vmess://" + b64("""{"add":"vm.example","id":"123","port":65536}"""),
            "ss://broken#DE",
            "ss://bogus:secret@example.com:8388",
        )
        for (line in broken) {
            assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse(line) }
        }
        val good = listOf(
            "vmess://" + b64("""{"add":"vm.example","id":"123","ps":"DE"}"""),
            "vmess://" + b64("""{"add":"vm.example","id":"${"a".repeat(30)}","net":"websocket"}"""),
            "vmess://" + b64("""{"add":"vm.example","id":"00000000000040008000000000000001","net":"splithttp"}"""),
            "ss://" + b64("aes-256-gcm:secret") + "@ss.example:8388",
            "ss://" + b64("aes-256-gcm:secret@legacy.example:8388"),
            "ss://" + b64("aead_chacha20_poly1305:secret") + "@ss.example:8388",
            vless,
        )
        val feed = b64((broken + good).joinToString("\n"))
        assertEquals(good, SubscriptionParser.parse(feed).servers.map { it.raw })
    }

    @Test fun unknownProtocolsAreNotMisrepresentedAsSupported() {
        val unsupported = "tuic://password@not-supported.example.org:443"
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionParser.parse(unsupported)
        }
    }

    @Test fun readableUnescapedServerNamesDoNotBreakLiveEndpoints() {
        val remark = "#🇸🇪 Stockholm Sweden"
        val vlessLink = vless.substringBefore('#') + remark
        val hy2Link = "hysteria2://secret@hy2.example.org:443?sni=hy2.example.org" + remark
        val tuicLink = "tuic://00000000-0000-4000-8000-000000000002:secret@" +
            "tuic.example.org:25443?sni=tuic.example.org" + remark
        val anyTlsLink = "anytls://secret@anytls.example.org:443?sni=anytls.example.org" + remark

        val imported = SubscriptionParser.parse(
            listOf(vlessLink, hy2Link, tuicLink, anyTlsLink).joinToString("\n")
        ).servers
        assertEquals(4, imported.size)
        assertTrue(imported.all { it.name == "🇸🇪 Stockholm Sweden" })
        assertEquals(listOf("vpn.example.org", "hy2.example.org", "tuic.example.org",
            "anytls.example.org"), imported.map { it.address })
        assertEquals(listOf(443, 443, 25443, 443), imported.map { it.port })

        val vlessOutbound = XrayConfigBuilder.shareOutbound(imported[0])
        assertEquals("vpn.example.org", vlessOutbound.getJSONObject("settings")
            .getJSONArray("vnext").getJSONObject(0).getString("address"))
        val hy2Outbound = XrayConfigBuilder.shareOutbound(imported[1])
        assertEquals("hy2.example.org", hy2Outbound.getJSONObject("settings").getString("address"))
        for ((profile, scheme) in listOf(imported[2] to "tuic", imported[3] to "anytls")) {
            val config = org.json.JSONObject(
                SingBoxBridgeConfig.fromShareLink(profile.raw, 39051, bridgePassword = "fixture"))
            assertEquals(scheme, config.getJSONArray("outbounds")
                .getJSONObject(0).getString("type"))
        }
        assertEquals(TcpEndpoint("vpn.example.org", 443),
            TcpEndpoint.forProfile(imported[0]))
        assertEquals(TcpEndpoint("anytls.example.org", 443),
            TcpEndpoint.forProfile(imported[3]))
    }

    @Test fun encodedServerNameAndLiteralPlusRemainUnchanged() {
        val named = vless.substringBefore('#') + "#US+New%20York%20VIP"
        val server = SubscriptionParser.parse(named).servers.single()
        assertEquals("US+New York VIP", server.name)
        assertEquals("vpn.example.org", server.address)
        assertEquals("vless", XrayConfigBuilder.shareOutbound(server).getString("protocol"))
    }
}
