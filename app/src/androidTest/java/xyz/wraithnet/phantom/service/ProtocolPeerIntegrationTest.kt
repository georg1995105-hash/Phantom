package xyz.wraithnet.phantom.service

import androidx.test.platform.app.InstrumentationRegistry
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.wraithnet.phantom.data.SingBoxBridgeConfig
import xyz.wraithnet.phantom.data.SubscriptionParser
import xyz.wraithnet.phantom.data.XrayConfigBuilder
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL

class ProtocolPeerIntegrationTest {
    @Test fun providerAutoSelectReachesXhttpFallbackWithoutHittingAServiceRule() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        org.junit.Assume.assumeTrue("Requires CI protocol peers", "peers.json" in assets.list("").orEmpty())
        val body = assets.open("provider-balance.json").bufferedReader().use { it.readText() }
        val profile = SubscriptionParser.parse(body).servers.single()
        val config = JSONObject(XrayConfigBuilder.build(profile))
        val (port, tcpPort) = ServerSocket(0).use { first ->
            ServerSocket(0).use { second -> first.localPort to second.localPort }
        }
        // Two local HTTP inputs make the route change deterministic in the same
        // running core. The first still uses the real provider balancer and its fallback.
        val inbounds = config.getJSONArray("inbounds")
        val inbound = inbounds.getJSONObject(0)
        inbound.put("protocol", "http").put("listen", "127.0.0.1").put("port", port)
        inbound.remove("settings")
        inbounds.put(JSONObject().put("tag", "test-tcp").put("protocol", "http")
            .put("listen", "127.0.0.1").put("port", tcpPort))
        val cases = JSONObject(assets.open("peers.json").bufferedReader().use { it.readText() })
        val tcpProfile = SubscriptionParser.parse(cases.getString("VLESS-TCP")).servers.single()
        config.getJSONArray("outbounds").put(XrayConfigBuilder.shareOutbound(tcpProfile).put("tag", "test-tcp-egress"))
        val routing = config.getJSONObject("routing")
        val previousRules = routing.getJSONArray("rules")
        val rules = JSONArray().put(JSONObject().put("type", "field")
            .put("inboundTag", JSONArray().put("test-tcp")).put("outboundTag", "test-tcp-egress"))
        for (i in 0 until previousRules.length()) rules.put(previousRules.getJSONObject(i))
        routing.put("rules", rules)
        val serialized = config.toString()
        val counters = XrayTransportCounters.fromConfig(serialized)
        XrayEnvironment.initialize(instrumentation.targetContext)
        val core = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(code: Long, message: String): Long = 0
        })
        try {
            core.startLoop(serialized, 0)
            for ((inputPort, transport) in listOf(port to "XHTTP", tcpPort to "TCP", port to "XHTTP")) {
                core.queryAllOutboundTrafficStats()
                var displayed: String? = null
                // Two independent small transfers also cover the presentation
                // hysteresis, not just the raw native counter decoder.
                repeat(2) {
                    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", inputPort))
                    val request = URL("http://127.0.0.1:34301/ProviderRouting").openConnection(proxy)
                        as HttpURLConnection
                    try {
                        request.connectTimeout = 4_000
                        request.readTimeout = 4_000
                        assertEquals(204, request.responseCode)
                    } finally {
                        request.disconnect()
                    }
                    val report = core.queryAllOutboundTrafficStats()
                    assertEquals("Observed transport must follow actual native traffic", transport,
                        counters.observed(report))
                    displayed = counters.stableLabel(report)
                }
                assertEquals("Full UI description must follow native XHTTP/TCP/XHTTP switches",
                    "VLESS · $transport · JSON", displayed)
            }
        } finally {
            core.stopLoop()
        }
    }

    @Test fun importedLinksReachTheRunnerThroughTheirOwnProtocolPeer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        org.junit.Assume.assumeTrue("Requires CI protocol peers", "peers.json" in assets.list("").orEmpty())
        val cases = JSONObject(assets.open("peers.json").bufferedReader().use { it.readText() })
        val requiredTransports = setOf(
            "VLESS-TCP", "VLESS-WS", "VLESS-gRPC", "VLESS-XHTTP", "VLESS-HTTPUpgrade",
            "VLESS-mKCP", "VLESS-Vision-REALITY", "VLESS-XHTTP-REALITY", "VLESS-XHTTP-H3",
            "VLESS-TCP-HTTP", "vmess", "trojan", "shadowsocks", "hysteria2", "tuic", "anytls"
        )
        val caseNames = cases.keys().asSequence().toSet()
        assertTrue("Missing ordinary transport peers: ${requiredTransports - caseNames}",
            caseNames.containsAll(requiredTransports))
        // These two peers deliberately return an unreachable first DNS address.
        // TuicEndpointFallbackAndroidTest exercises their real coordinator/TUN
        // recovery; a direct native latency measurement has no such coordinator.
        val endpointFaults = setOf("tuic-fallback-v4", "tuic-fallback-v6")
        val context = instrumentation.targetContext
        // An authorized app is required for the real sing-box socket protect()
        // callback, even when this test omits the Android TUN inbound.
        val grant = instrumentation.uiAutomation.executeShellCommand(
            "appops set ${context.packageName} ACTIVATE_VPN allow")
        android.os.ParcelFileDescriptor.AutoCloseInputStream(grant).use { it.readBytes() }
        org.junit.Assert.assertNull("VPN consent was not granted", android.net.VpnService.prepare(context))
        XrayEnvironment.initialize(context)
        val failures = mutableListOf<String>()
        for (name in caseNames - endpointFaults) {
            var bridge: SingBoxBridge? = null
            try {
                val server = SubscriptionParser.parse(cases.getString(name)).servers.single()
                val config = if (SingBoxBridgeConfig.requiresSingBox(server)) {
                    val engine = SingBoxBridge(context)
                    bridge = engine
                    XrayConfigBuilder.buildEncryptedBridge(engine.start(server.raw), engine.bridgePassword)
                } else XrayConfigBuilder.build(server)
                val probe = JSONObject(config).put("inbounds", JSONArray())
                // Loopback is the peer's loopback. No HTTP service exists on the Android side.
                val delay = Libv2ray.measureOutboundDelay(probe.toString(), "http://127.0.0.1:34301/$name")
                assertTrue("$name did not reach the server-side origin (delay=$delay)", delay > 0)
                android.util.Log.i("PhantomProtocolTest", "$name PASS")
            } catch (error: Throwable) {
                failures.add("$name: ${error.message?.take(300)}")
            } finally {
                bridge?.stop()
            }
        }
        assertTrue(failures.joinToString(), failures.isEmpty())
    }
}
