package xyz.wraithnet.phantom.service

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import xyz.wraithnet.phantom.data.PhantomHttp
import xyz.wraithnet.phantom.data.SubscriptionFetcher
import xyz.wraithnet.phantom.data.SubscriptionParser
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.SubscriptionRefresh
import xyz.wraithnet.phantom.data.XrayConfigBuilder
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/** Genuine Android TUN, pinned VLESS/XHTTP/REALITY, real authenticated
 * subscription request. No real provider credentials, external app data or
 * production endpoint. Both APKs installed on the SAME disposable emulator. */
@RunWith(AndroidJUnit4::class)
class DeFailoverProofRegressionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val phase get() = requireNotNull(InstrumentationRegistry.getArguments().getString("ownerPhase"))
    private val subscriptionUrl = "https://owner-sub.phantom.test:34306/OwnerRegression/json"
    private val directTrap = "https://10.0.2.2:34304/OwnerRegression/json"
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun await(timeout: Long, message: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < until) {
            if (condition()) return
            Thread.sleep(100)
        }
        assertTrue(message, condition())
    }

    private fun stop() {
        context.startService(Intent(context, PhantomVpnService::class.java).setAction(PhantomVpnService.ACTION_STOP))
        await(9_000, "STOP did not publish disconnected") {
            VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_DISCONNECTED
        }
    }

    private fun provider(): JSONObject {
        val cases = JSONObject(instrumentation.context.assets.open("peers.json").bufferedReader().use { it.readText() })
        val profile = SubscriptionParser.parse(cases.getString("VLESS-XHTTP-REALITY")).servers.single()
        val proxy = XrayConfigBuilder.shareOutbound(profile).put("tag", "proxy")
        proxy.getJSONObject("streamSettings").put("sockopt", JSONObject().put("dialerProxy", "socket-direct"))
        val direct = JSONObject().put("protocol", "freedom").put("tag", "socket-direct")
            .put("settings", JSONObject().put("domainStrategy", "AsIs"))
        return JSONObject().put("remarks", "Germany XHTTP REALITY transport fixture")
            .put("inbounds", JSONArray().put(JSONObject().put("protocol", "socks").put("tag", "client")))
            .put("outbounds", JSONArray().put(proxy).put(direct)
                .put(JSONObject().put("protocol", "blackhole").put("tag", "block")))
            .put("routing", JSONObject().put("rules", JSONArray()
                .put(JSONObject().put("type", "field").put("ip", JSONArray().put("10.0.2.2"))
                    .put("port", 34304).put("outboundTag", "socket-direct"))
                .put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("client"))
                    .put("outboundTag", "proxy"))))
    }

    private fun entryPayloads(): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress("10.0.2.2", 34301), 2_000)
        socket.soTimeout = 2_000
        socket.getOutputStream().write("GET /TcpEntryCounts HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray())
        val response = socket.getInputStream().bufferedReader().readText()
        check(response.startsWith("HTTP/1.0 200") || response.startsWith("HTTP/1.1 200"))
        JSONArray(response.substringAfter("\r\n\r\n")).getInt(1)
    }

    private fun ownerTlsCount(): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress("10.0.2.2", 34301), 2_000)
        socket.soTimeout = 2_000
        socket.getOutputStream().write("GET /OwnerTlsCount HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray())
        val response = socket.getInputStream().bufferedReader().readText()
        check(response.startsWith("HTTP/1.0 200") || response.startsWith("HTTP/1.1 200"))
        JSONArray(response.substringAfter("\r\n\r\n")).getInt(0)
    }

    /** Positive control on the exact OLD APK, same TLS CA, hostname, client
     * request and authenticated proxy. The positive control has one VLESS outbound. */
    private fun validateOldHttpsFixture() {
        val ordinary = provider()
        context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, ordinary.toString()))
        await(40_000, "Conventional VLESS control could not verify") {
            val s = VpnRuntimeBridge.snapshot(context)
            s.running && s.status == PhantomVpnService.STATUS_CONNECTED && s.connectedSince > 0L && !s.blocking
        }
        try {
            val s = VpnRuntimeBridge.snapshot(context)
            val route = checkNotNull(SubscriptionRefresh.route(context, s.status, s.profileDigest, s.connectedSince))
            val before = ownerTlsCount()
            val found = runBlocking {
                SubscriptionFetcher.download(context, subscriptionUrl, "synthetic-old-https-control",
                    vpnRoute = route, manual = true)
            }
            assertEquals("Owner regression fixture", SubscriptionParser.parse(found.body).servers.single().name)
            assertEquals("Current APK must reach the certificate-verified TLS origin", before + 1, ownerTlsCount())
            println("PH_OWNER_OLD_HTTPS_CONTROL valid=true native=true tlsOriginPlusOne=true")
        } finally { stop() }
    }

    private fun assertRealTunTransfer(label: String = phase) {
        val payload = ByteArray(1_048_576) { (it * 31 + 19).toByte() }
        val header = "POST /VpnTransfer HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray()
        val response = ShellSocketProbe.exchange("198.18.0.1", 34301, header + payload,
            timeoutSeconds = 8, maxResponseBytes = 2 * 1024 * 1024)
        val head = response.toString(Charsets.ISO_8859_1)
        assertTrue("Ordinary shell UID must make a real transfer through XHTTP/REALITY", head.startsWith("HTTP/1.0 200") || head.startsWith("HTTP/1.1 200"))
        val split = head.indexOf("\r\n\r\n")
        assertTrue(split >= 0)
        val body = response.copyOfRange(split + 4, response.size)
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        assertEquals(1_048_576, body.size)
        assertTrue("Server SHA-256 acknowledgement must match every downloaded byte",
            body.indices.all { body[it] == digest[it % digest.size] })
        println("PH_OWNER_TUN_1MIB phase=$label tx=${payload.size} rx=${body.size}")
    }

    private val regions = listOf("proxy", "se", "fi", "nl")
    private val failoverTags = listOf("de", "se", "fi", "nl")

    private fun failoverProvider(): JSONObject {
        val cases = JSONObject(instrumentation.context.assets.open("peers.json").bufferedReader().use { it.readText() })
        val original = provider()
        val outbounds = JSONArray()
        for (region in regions) {
            val profile = SubscriptionParser.parse(cases.getString("DE-FAILOVER-$region")).servers.single()
            val outbound = XrayConfigBuilder.shareOutbound(profile).put("tag", region)
            outbound.getJSONObject("streamSettings").put("sockopt", JSONObject().put("dialerProxy", "socket-direct"))
            outbounds.put(outbound)
        }
        outbounds.put(original.getJSONArray("outbounds").getJSONObject(1))
        outbounds.put(original.getJSONArray("outbounds").getJSONObject(2))
        val rules = JSONArray().put(original.getJSONObject("routing").getJSONArray("rules").getJSONObject(0))
            .put(JSONObject().put("type", "field").put("domain", JSONArray().put("full:owner-block.invalid"))
                .put("outboundTag", "block"))
        val balancers = JSONArray()
        for ((index, region) in failoverTags.withIndex()) {
            val next = failoverTags.getOrNull(index + 1)
            if (next != null) {
                outbounds.put(JSONObject().put("tag", "loop-$next").put("protocol", "loopback")
                    .put("settings", JSONObject().put("inboundTag", "failover-$next")))
            }
            balancers.put(JSONObject().put("tag", "balancer-$region").put("selector", JSONArray().put(regions[index]))
                .put("strategy", JSONObject().put("type", "roundRobin"))
                .put("fallbackTag", if (next == null) "block" else "loop-$next"))
            if (index != 0) {
                rules.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("failover-$region"))
                    .put("network", "tcp,udp").put("balancerTag", "balancer-$region"))
            }
        }
        rules.put(JSONObject().put("type", "field").put("network", "tcp,udp").put("balancerTag", "balancer-de"))
        return original.put("outbounds", outbounds)
            .put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", rules).put("balancers", balancers))
            .put("burstObservatory", JSONObject().put("subjectSelector", JSONArray(regions))
                .put("pingConfig", JSONObject().put("destination", "http://owner-health.phantom.test:34301/OwnerHealth")
                    .put("interval", "10s").put("timeout", "2s").put("sampling", 1).put("httpMethod", "GET")))
    }

    private fun fixture(path: String, method: String = "GET"): String = Socket().use { socket ->
        socket.connect(InetSocketAddress("10.0.2.2", 34301), 2_000)
        socket.soTimeout = 2_000
        socket.getOutputStream().write(
            "$method $path HTTP/1.1\r\nHost: fixture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
        )
        socket.getInputStream().bufferedReader().readText()
    }

    private fun enableTransports(enabled: List<String>) {
        val response = fixture("/DeTransports/" + enabled.joinToString(","), "POST")
        assertTrue("Fixture failed to change disposable transport availability", response.startsWith("HTTP/1.0 204"))
    }

    private fun subscriptionCounts(): List<Int> {
        val result = fixture("/DeSubscriptionCounts")
        assertTrue(result.startsWith("HTTP/1.0 200"))
        val json = JSONObject(result.substringAfter("\r\n\r\n"))
        return regions.map(json::getInt)
    }

    private fun assertVerifiedSubscriptionRoute(route: ActiveVpnSubscriptionProxy.Route, region: String) {
        val before = subscriptionCounts()
        val expected = regions.indexOf(region)
        var lastSuccessfulRead = false
        var attempt = 0
        await(55_000, "Verified HTTPS did not reach synthetic region $region") {
            if (++attempt % 10 == 1) {
                lastSuccessfulRead = runBlocking {
                    runCatching {
                        PhantomHttp.get(context, subscriptionUrl, callTimeoutMs = 2_500,
                            vpnRoute = route, manual = true, allowRedirects = false) { response ->
                            response.code == 200 && response.body?.string().orEmpty().contains("Owner regression fixture")
                        }
                    }.getOrDefault(false)
                }
            }
            lastSuccessfulRead && subscriptionCounts()[expected] > before[expected]
        }
        val after = subscriptionCounts()
        assertTrue(after[expected] > before[expected])
        for (index in regions.indices) {
            if (index != expected) assertEquals("Unexpected region reached trusted origin", before[index], after[index])
        }
        assertTrue(ActiveVpnSubscriptionProxy.isActive(context, route))
        println("PH_DE_VERIFIED_HTTPS region=$region")
    }

    private fun checkDirectTrapAvailable(): Int {
        val before = entryPayloads()
        Socket().use { socket ->
            socket.connect(InetSocketAddress("10.0.2.2", 34304), 2_000)
            socket.getOutputStream().write(byteArrayOf(42))
            socket.shutdownOutput()
        }
        await(5_000, "The disposable direct trap must count its control payload") {
            entryPayloads() == before + 1
        }
        return before + 1
    }

    private fun assertDirectDenied(route: ActiveVpnSubscriptionProxy.Route, before: Int) {
        assertTrue(runBlocking {
            runCatching {
                SubscriptionFetcher.download(context, directTrap, "synthetic-direct-trap", vpnRoute = route, manual = true)
            }.isFailure
        })
        assertEquals("Direct route reached the trap", before, entryPayloads())
    }

    @Test fun stableControl() {
        assertEquals("stable", phase)
        assertEquals(104L, context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
        assertEquals("xyz.wraithnet.phantom.beta", context.packageName)
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull(VpnService.prepare(context))
        stop()
        enableTransports(regions)
        val raw = failoverProvider().toString()
        val marker = context.getSharedPreferences("de_failover_upgrade", Context.MODE_PRIVATE)
        val firstInstall = context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
        assertTrue(marker.edit().putString("stableIdentity", "${Process.myUid()}:$firstInstall")
            .putString("stableProfile", raw).commit())
        try {
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
            await(50_000, "Stable .77 must confirm the same full profile") {
                val state = VpnRuntimeBridge.snapshot(context)
                state.running && state.status == PhantomVpnService.STATUS_CONNECTED &&
                    state.connectedSince > 0L && !state.blocking
            }
            val route = checkNotNull(ActiveVpnSubscriptionProxy.forProfile(context, raw))
            assertRealTunTransfer("stable")
            assertVerifiedSubscriptionRoute(route, "proxy")
            enableTransports(listOf("nl"))
            assertVerifiedSubscriptionRoute(route, "nl")
            assertRealTunTransfer("stableReserve")
            println("PH_077_CONTROL primary=true reserve=true sameProfile=true")
        } finally {
            enableTransports(regions)
            stop()
        }
    }

    @Test fun germanyFailoverBeforeAndAfter() {
        val baseline = phase == "before"
        assertTrue(baseline || phase == "after")
        val version = requireNotNull(InstrumentationRegistry.getArguments().getString("expectedVersion")).toLong()
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        assertEquals(version, info.longVersionCode)
        val marker = context.getSharedPreferences("de_failover_upgrade", Context.MODE_PRIVATE)
        val identity = "${Process.myUid()}:${info.firstInstallTime}"
        if (baseline) assertTrue(marker.edit().putString("sameInstall", identity).commit())
        else assertEquals(identity, marker.getString("sameInstall", null))

        val raw = failoverProvider().toString()
        assertEquals("xyz.wraithnet.phantom.beta", context.packageName)
        assertEquals(identity, marker.getString("stableIdentity", null))
        assertEquals(raw, marker.getString("stableProfile", null))
        val store = SubscriptionStore(context)
        val activeId = "de-failover-active"
        val remoteId = "de-failover-remote"
        val active = SubscriptionParser.parse(raw).copy(id = activeId, source = "", title = "Germany DE failover")
        if (baseline) {
            val remote = SubscriptionParser.parse(provider().put("remarks", "Saved subscription seed").toString())
                .copy(id = remoteId, source = subscriptionUrl, title = "Failover QA subscription",
                    customTitle = "Failover QA subscription", updatedAt = System.currentTimeMillis())
            store.update { current -> current.filterNot { it.id in setOf(activeId, remoteId) } + active + remote }
            assertTrue(marker.edit().putLong("savedUpdatedAt", remote.updatedAt).commit())
        }
        val remote = store.read().single { it.id == remoteId }
        assertEquals(marker.getLong("savedUpdatedAt", -1), remote.updatedAt)
        assertEquals(subscriptionUrl, remote.source)
        assertEquals("Failover QA subscription", remote.customTitle)
        assertEquals(active.servers.single().raw, store.read().single { it.id == activeId }.servers.single().raw)

        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        if (!baseline) {
            assertEquals("all", prefs.getString("app_route_mode", null))
            assertEquals(active.servers.single().id, prefs.getString("selected_server_id", null))
        }
        if (baseline) assertTrue(prefs.edit().putString("app_route_mode", "all").remove("app_route_packages")
            .putString("selected_server_id", active.servers.single().id).remove("pinned_sub_id").commit())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull(VpnService.prepare(context))
        assertNotEquals(Process.myUid(), shell("id -u").trim().toInt())
        assertFalse(android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("owner-sub.phantom.test"))
        stop()
        enableTransports(regions)
        try {
            if (baseline) validateOldHttpsFixture()
            val trap = checkDirectTrapAvailable()
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
            await(50_000, "Did not observe exact expected A/B proof status") {
                val snapshot = VpnRuntimeBridge.snapshot(context)
                snapshot.running && snapshot.connectedSince > 0L && !snapshot.blocking &&
                    (if (baseline) snapshot.status == PhantomVpnService.STATUS_DEGRADED &&
                        snapshot.error.contains("6 проверок; ошибка TLS × 6")
                    else snapshot.status == PhantomVpnService.STATUS_CONNECTED)
            }
            val initial = VpnRuntimeBridge.snapshot(context)
            val route = checkNotNull(SubscriptionRefresh.route(context, initial.status, initial.profileDigest, initial.connectedSince))
            assertRealTunTransfer()
            assertDirectDenied(route, trap)
            if (baseline) {
                val before = subscriptionCounts()
                assertTrue(runBlocking {
                    runCatching {
                        SubscriptionFetcher.download(context, subscriptionUrl, "synthetic-baseline",
                            vpnRoute = route, manual = true)
                    }.isFailure
                })
                assertEquals(before, subscriptionCounts())
                assertEquals(remote.updatedAt, store.read().single { it.id == remoteId }.updatedAt)
                println("PH_DE_BASELINE tlsFailures=6 tun=true refreshReachedOrigin=false")
                stop()
                assertFalse(ActiveVpnSubscriptionProxy.isActive(context, route))
                return
            }

            assertVerifiedSubscriptionRoute(route, "proxy")
            val start = SystemClock.elapsedRealtime()
            val bad = runBlocking {
                runCatching {
                    PhantomHttp.get(context, subscriptionUrl.replace("owner-sub.", "wrong-sub."),
                        callTimeoutMs = 5_000, vpnRoute = route, manual = true,
                        allowRedirects = false) { it.code }
                }.exceptionOrNull()
            }
            assertTrue("Wrong SAN must fail hostname verification: ${bad?.javaClass}",
                generateSequence(bad) { it.cause }.any { it is javax.net.ssl.SSLPeerUnverifiedException })
            println("PH_082_SAN wrongHostRejected=true")
            assertVerifiedSubscriptionRoute(route, "proxy")
            println("PH_082_TLS negativeAndPositiveMs=${SystemClock.elapsedRealtime() - start}")
            enableTransports(listOf("nl"))
            assertVerifiedSubscriptionRoute(route, "nl")
            assertEquals(initial.connectedSince, VpnRuntimeBridge.snapshot(context).connectedSince)
            assertEquals(initial.profileDigest, VpnRuntimeBridge.snapshot(context).profileDigest)
            assertRealTunTransfer("reserve")
            val beforeRefresh = subscriptionCounts()
            ActivityScenario.launch(MainActivity::class.java).use {
                val refresh = hasContentDescription("Обновить подписку ${remote.title}")
                compose.onNode(hasScrollAction()).performScrollToNode(refresh)
                compose.waitUntil(20_000) {
                    compose.onAllNodes(refresh and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNode(refresh and isEnabled()).performTouchInput { click() }
                compose.waitUntil(30_000) {
                    store.read().single { it.id == remoteId }.updatedAt > remote.updatedAt
                }
                val refreshed = store.read().single { it.id == remoteId }
                assertEquals(remote.customTitle, refreshed.customTitle)
                assertEquals(remote.source, refreshed.source)
                assertEquals("Owner regression fixture", refreshed.servers.single().name)
            }
            assertEquals(beforeRefresh.mapIndexed { index, count -> if (index == 3) count + 1 else count },
                subscriptionCounts())
            store.update { current ->
                current.map { if (it.id == remoteId) it.copy(updatedAt = 0L) else it }
            }
            val beforeWorker = subscriptionCounts()
            val worker = androidx.work.testing.TestListenableWorkerBuilder<SubscriptionRefreshWorker>(context).build()
            assertEquals(androidx.work.ListenableWorker.Result.success(), runBlocking { worker.doWork() })
            val saved = store.read().single { it.id == remoteId }
            assertTrue(saved.updatedAt > 0L)
            assertEquals(remote.customTitle, saved.customTitle)
            assertEquals(remote.source, saved.source)
            assertEquals("Owner regression fixture", saved.servers.single().name)
            assertEquals(beforeWorker.mapIndexed { i, n -> if (i == 3) n + 1 else n }, subscriptionCounts())
            assertDirectDenied(route, trap)
            println("PH_082_WORKER sameInstall=true fullProfile=true viaReserve=true sniValidated=true")
            enableTransports(emptyList())
            // The core's observer must reach its terminal block. Wait for the
            // profile verifier on a fresh instance as well, just as on connect.
            stop()
            assertFalse(ActiveVpnSubscriptionProxy.isActive(context, route))
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
            await(50_000, "All test transports down must leave VPN unconfirmed") {
                val status = VpnRuntimeBridge.snapshot(context)
                status.running && status.status == PhantomVpnService.STATUS_DEGRADED &&
                    status.error.contains("HTTPS через VPN не подтвердился")
            }
            val outage = VpnRuntimeBridge.snapshot(context)
            val outageRoute = checkNotNull(SubscriptionRefresh.route(context, outage.status, outage.profileDigest, outage.connectedSince))
            assertDirectDenied(outageRoute, trap)
            enableTransports(listOf("proxy"))
            await(85_000, "A live VPN must verify again after the primary transport returns") {
                val state = VpnRuntimeBridge.snapshot(context)
                state.running && state.status == PhantomVpnService.STATUS_CONNECTED &&
                    state.connectedSince == outage.connectedSince && state.profileDigest == outage.profileDigest
            }
            assertVerifiedSubscriptionRoute(outageRoute, "proxy")
            assertRealTunTransfer("restored")
            val peers = JSONObject(instrumentation.context.assets.open("peers.json").bufferedReader().use { it.readText() })
            val other = peers.getString("VLESS-XHTTP-REALITY").substringBefore('#') + "#Alternate%20XHTTP%20key"
            assertTrue(other.startsWith("vless://"))
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, other))
            val otherDigest = ActiveVpnSubscriptionProxy.digestForProfile(other)
            await(50_000, "Switch away from the restored Germany profile failed") {
                val state = VpnRuntimeBridge.snapshot(context)
                state.running && state.status == PhantomVpnService.STATUS_CONNECTED && state.profileDigest == otherDigest
            }
            assertFalse(ActiveVpnSubscriptionProxy.isActive(context, outageRoute))
            assertRealTunTransfer("switched")
            val switched = VpnRuntimeBridge.snapshot(context)
            val switchedRoute = checkNotNull(SubscriptionRefresh.route(context, switched.status, switched.profileDigest, switched.connectedSince))
            val beforeSwitchTls = ownerTlsCount()
            assertTrue(runBlocking {
                PhantomHttp.get(context, subscriptionUrl, callTimeoutMs = 5_000,
                    vpnRoute = switchedRoute, manual = true, allowRedirects = false) { response ->
                    response.code == 200 && response.body?.string().orEmpty().contains("Owner regression fixture")
                }
            })
            assertEquals(beforeSwitchTls + 1, ownerTlsCount())
            println("PH_DE_STANDARD_KEY verifiedHttps=true switchedRoute=true")
            stop()
            assertFalse(ActiveVpnSubscriptionProxy.isActive(context, switchedRoute))
            assertEquals(trap, entryPayloads())
            println("PH_DE_CANDIDATE primary=true lastFallback=true manualRefresh=true restored=true switched=true directTrapZero=true sameInstall=true stopRevoked=true")
        } finally {
            enableTransports(regions)
            stop()
        }
    }

    @Test fun genericScopedFallbackUsesNetworkArrayAndOrderedBranch() {
        assertEquals("after", phase)
        val profile = failoverProvider()
        val routing = profile.getJSONObject("routing")
        val providerRules = routing.getJSONArray("rules")
        val rules = JSONArray()
        for (index in 0 until providerRules.length()) {
            val rule = providerRules.getJSONObject(index)
            if (rule.optJSONArray("inboundTag")?.optString(0) == "failover-se") {
                // Subscription HTTPS must use FI, while ordinary endpoints use the
                // original SE rule. The first rule only applies on reinjection.
                rules.put(JSONObject().put("type", "field")
                    .put("inboundTag", JSONArray(listOf("failover-se", "other-scope")))
                    .put("network", JSONArray(listOf("TCP", "udp")))
                    .put("domain", JSONArray().put("full:owner-sub.phantom.test"))
                    .put("balancerTag", "balancer-fi"))
            }
            rules.put(rule)
        }
        routing.put("rules", rules)

        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull(VpnService.prepare(context))
        stop()
        val trap = checkDirectTrapAvailable()
        enableTransports(listOf("se", "fi", "nl"))
        try {
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, profile.toString()))
            await(60_000, "Healthy generic scoped fallback did not verify") {
                val state = VpnRuntimeBridge.snapshot(context)
                state.running && state.status == PhantomVpnService.STATUS_CONNECTED && !state.blocking
            }
            val initial = VpnRuntimeBridge.snapshot(context)
            val route = checkNotNull(SubscriptionRefresh.route(context, initial.status, initial.profileDigest, initial.connectedSince))
            assertVerifiedSubscriptionRoute(route, "fi")
            assertRealTunTransfer("generic")
            assertDirectDenied(route, trap)
            stop()
            assertFalse(ActiveVpnSubscriptionProxy.isActive(context, route))
            println("PH_DE_GENERIC_SCOPE networkArray=true selectedBranch=fi directTrapZero=true")
        } finally {
            enableTransports(regions)
            stop()
        }
    }
}
