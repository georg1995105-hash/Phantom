package xyz.wraithnet.phantom.data

import java.util.Base64
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderImportRegressionTest {
    private val source = "https://provider.test/feed"
    private val link = "vless://fixture@one.test:443?security=tls#FI"
    private val proxy = """{"protocol":"vless","tag":"proxy","settings":{"vnext":[
        {"address":"one.test","port":443,"users":[{"id":"fixture","encryption":"none"}]}]}}"""
    private fun config(stream: String = "{}") = """{"remarks":"FI","outbounds":[
        ${proxy.dropLast(1)},"streamSettings":$stream}]}"""
    private fun parse(text: String) = SubscriptionParser.parse(text).copy(source = source)
    private fun validate(text: String, old: Subscription? = null) =
        VpnProfilePreflight.validateSubscription(parse(text).servers, old)

    @Test fun brokenReplacementsFailBeforePersistence() {
        val old = parse(config())
        val initial = old.servers.single().raw
        validate(config())
        validate(config("""{"network":"xhttp","security":"tls","xhttpSettings":{"mode":"auto"}}"""), old)
        for (invalid in listOf(
            config("""{"network":"quic"}"""), config("""{"network":"made-up"}"""),
            config("""{"network":"tcp","method":"made-up"}"""),
            config("""{"network":"xhttp","xhttpSettings":{"extra":{"downloadSettings":{"network":"h2"}}}}"""),
            config("""{"network":"xhttp","xhttpSettings":{"mode":"unknown"}}"""),
            """{"protocol":"vless","settings":{"vnext":[]}}""",
            """{"protocol":"unsupported"}""", link.replace("security=tls", "type=made-up"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { validate(invalid, old) }
            assertEquals(initial, old.servers.single().raw)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionParser.parseFeed(link.replace("security=tls", "type=made-up"), null, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProviderSubscriptionFormat.matchingJson(config("""{"network":"quic"}"""), listOf("FI"), old) {
                VpnProfilePreflight.validateSubscription(it, old)
            }
        }
        assertNull(ProviderSubscriptionFormat.matchingJson(
            "[" + config() + "," + config().replace("one.test", "two.test") + "]", listOf("FI", "FI")))
    }

    @Test fun endpointsRequireIntegerPortsAndProtocolCredentialsInBothShapes() {
        for (port in listOf("0", "443.5", "65536", "4294967739", "\"443\"")) {
            assertThrows(IllegalArgumentException::class.java) {
                validate(config().replace("\"port\":443", "\"port\":$port"))
            }
        }
        for (compact in listOf(true, false)) {
            fun body(protocol: String, extra: String): String {
                val peer = """{"address":"one.test","port":443$extra}"""
                val settings = if (compact) peer else """{"servers":[$peer]}"""
                return """{"protocol":"$protocol","settings":$settings}"""
            }
            val password = ""","password":"fixture""""
            val method = ""","method":"aes-128-gcm""""
            validate(body("trojan", password))
            validate(body("shadowsocks", password + method))
            for (bad in listOf(body("trojan", ""), body("trojan", ""","password":17"""),
                body("shadowsocks", method), body("shadowsocks", password),
                body("shadowsocks", password + method.replace("aes-128-gcm", "unknown")))) {
                assertThrows(IllegalArgumentException::class.java) { validate(bad) }
            }
        }
    }

    @Test fun savedDuplicateNamesRequireUniqueExactJsonMatchesAcrossNegotiation() {
        val first = config()
        val second = first.replace("one.test", "two.test")
        val third = first.replace("one.test", "three.test")
        val saved = parse("[$first,$second]")
        val names = listOf("FI", "FI")
        val reordered = ProviderSubscriptionFormat.matchingJson("[$second,$first]", names, saved)!!
        val refreshed = parse(reordered)
        assertEquals(saved.servers.map { it.raw }, refreshed.servers.map { it.raw })
        assertNull(ProviderSubscriptionFormat.matchingJson("[$third,$first]", names, saved))
        assertNull(ProviderSubscriptionFormat.matchingJson("[$first,$first]", names, saved))
        assertNull(ProviderSubscriptionFormat.matchingJson("[$first,$first]", names, parse("[$first,$first]")))
        assertNull(ProviderSubscriptionFormat.matchingJson("[$second,$first]", names, parse(link)))
    }

    @Test fun directAliasesCannotProduceLatencyProof() {
        for (alias in listOf("direct", "freedom")) {
            val text = """{"inbounds":[{"protocol":"socks","tag":"in"}],
                "outbounds":[{"protocol":"$alias","tag":"local"},$proxy]}"""
            val probe = JSONObject(XrayConfigBuilder.forLatency(text, 10800, "fixture"))
            assertEquals("blackhole", probe.getJSONArray("outbounds").getJSONObject(0).getString("protocol"))
        }
    }

    @Test fun stringAndArrayInboundRulesAreEquivalent() {
        fun body(tags: String) = """{"inbounds":[{"tag":"A","protocol":"socks"},{"tag":"B","protocol":"http"}],
            "outbounds":[$proxy,{"tag":"block","protocol":"blackhole"}],"routing":{"rules":[
            {"type":"field","inboundTag":$tags,"outboundTag":"block"}]}}"""
        for (tags in listOf("\"B\"", """["B"]""")) {
            assertThrows(IllegalArgumentException::class.java) { validate(body(tags)) }
        }
        for (tags in listOf("\"A,B\"", """["A","B"]""")) {
            val raw = body(tags)
            validate(raw)
            val built = XrayConfigBuilder.build(parse(raw).servers.single())
            assertEquals(JSONObject(raw).getJSONObject("routing").toString(), JSONObject(built).getJSONObject("routing").toString())
            val checked = XrayConfigBuilder.withConnectivityCheck(built, 10800, "fixture")
            val routing = JSONObject(checked).getJSONObject("routing").getJSONArray("rules").getJSONObject(0)
            assertEquals(listOf("A", "B", "phantom-check-fixture"), routing.getJSONArray("inboundTag").let {
                (0 until it.length()).map(it::getString)
            })
        }
    }

    @Test fun pluginIsNeverStrippedAndLegacyPasswordIsLiteral() {
        val basic = "ss://aes-128-gcm:test%2541@one.test:443/"
        val plugin = basic + "?plugin=obfs-local%3Bobfs%3Dhttp"
        assertThrows(IllegalArgumentException::class.java) { ShareLinkCodec.shadowsocks(plugin) }
        assertThrows(IllegalArgumentException::class.java) { parse(plugin) }
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionParser.parseFeed(link + "\n" + plugin, null, true)
        }
        assertEquals("test%41", ShareLinkCodec.shadowsocks(basic).password)
        val credentials = "aes-128-gcm:test%41+:%"
        val legacy = Base64.getEncoder().encodeToString((credentials + "@one.test:443").toByteArray())
        val sip = Base64.getUrlEncoder().withoutPadding().encodeToString(credentials.toByteArray())
        for (text in listOf("ss://$legacy", "ss://$sip@one.test:443"))
            assertEquals("test%41+:%", ShareLinkCodec.shadowsocks(text).password)
    }

    @Test fun hoppingUsesThePinnedCoreDialerAndKeepsSalamander() {
        val ports = "443,8443-8445"
        val options = "mportHopInt=9&obfs=salamander&obfs-password=fixture&sni=sample.test"
        for (text in listOf("hy2://pass@[2001:db8::1]:$ports/?$options#A",
            "hysteria2://pass@[2001:db8::1]:443/?mport=$ports&$options#A")) {
            val profile = parse(text).servers.single()
            assertEquals(text, profile.raw)
            assertEquals(443, profile.port)
            val result = XrayConfigBuilder.shareOutbound(profile)
            assertEquals("2001:db8::1", result.getJSONObject("settings").getString("address"))
            val stream = result.getJSONObject("streamSettings")
            assertEquals("sample.test", stream.getJSONObject("tlsSettings").getString("serverName"))
            val masks = stream.getJSONObject("finalmask").getJSONArray("udp")
            assertEquals("udphop", masks.getJSONObject(0).getString("type"))
            assertEquals("salamander", masks.getJSONObject(1).getString("type"))
            val hop = masks.getJSONObject(0).getJSONObject("settings")
            assertEquals(ports, hop.getString("remotePorts"))
            assertEquals(9, hop.getInt("interval"))
        }
        assertEquals(1000, parse("hy2://pass@one.test:1000-1100").servers.single().port)
        for (bad in listOf("0-55", "65536,443", "443,,555", "20-10", "20-21-22", "1-65535,1", "443-444?mport=443"))
            assertThrows(IllegalArgumentException::class.java) { parse("hy2://pass@one.test:$bad") }
    }

    @Test fun metadataIsBoundedAndHttpWins() {
        val body = """#profile-title: Example One
            |#profile-update-interval: 3
            |#subscription-userinfo: upload=20; total=1000; download=-10
            |#announce: Test
            |#support-url: https://ignored.test
            |#x-phantom-profile-name: base64:VGVzdA==
            |$link
            |#profile-title: ignored""".trimMargin()
        for (payload in listOf(body, Base64.getEncoder().encodeToString(body.toByteArray()))) {
            val local = parse(payload)
            assertEquals("Example One", local.title)
            assertEquals(10800L, local.updateIntervalSeconds)
            assertEquals(20L, local.uploadBytes)
            assertNull(local.downloadBytes)
            assertNull(local.accountTitle)
            assertNull(local.supportUrl)
            val response = Response.Builder().protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .request(Request.Builder().url(source).build()).body(payload.toResponseBody())
                .header("profile-title", "HTTP Title").header("announce", "0")
                .header("subscription-userinfo", "total=2000").build()
            val received = response.use { SubscriptionFetcher.readSubscription(it, source, null) }
            assertEquals("HTTP Title", received.title)
            assertEquals(10800L, received.updateIntervalSeconds)
            assertNull(received.uploadBytes)
            assertEquals(2000L, received.totalBytes)
            assertNull(received.announcement)
            assertNull(received.supportUrl)
            assertNull(received.accountTitle)
        }
        for (prefix in listOf("#profile-title: A\n#Profile-Title: B", "#profile-title: base64:!!!",
            "#profile-title: a\u202Eb", "#profile-title: " + "x".repeat(300))) {
            assertEquals("FI", parse(prefix + "\n" + link).title)
        }
    }
}
