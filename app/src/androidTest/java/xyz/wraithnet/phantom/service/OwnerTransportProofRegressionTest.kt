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
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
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
import xyz.wraithnet.phantom.data.SubscriptionMutations
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.SubscriptionRefresh
import xyz.wraithnet.phantom.data.XrayConfigBuilder
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/** Genuine Android TUN, pinned VLESS/XHTTP/REALITY, real authenticated
 * subscription request. No real provider credentials, external app data or
 * production endpoint. Both APKs installed on the SAME disposable emulator. */
@RunWith(AndroidJUnit4::class)
class OwnerTransportProofRegressionTest {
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
     * request and authenticated proxy. Only the VLESS dialer is conventional. */
    private fun validateOldHttpsFixture() {
        val ordinary = provider()
        ordinary.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings").remove("sockopt")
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
            assertEquals("Same old APK must reach the certificate-verified TLS origin", before + 1, ownerTlsCount())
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

    @Test fun physicalSymptomOn80AndProxiedRefreshOn81() {
        val baseline = phase == "before"
        assertTrue("Unknown regression test phase", baseline || phase == "after")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        assertEquals(if (baseline) 107L else 108L, info.longVersionCode)
        val marker = context.getSharedPreferences("owner_transport_regression_fixture", Context.MODE_PRIVATE)
        val identity = "${Process.myUid()}:${info.firstInstallTime}"
        if (baseline) assertTrue(marker.edit().putString("sameInstall", identity).commit())
        else assertEquals("Candidate must replace the same install without clearing data", identity, marker.getString("sameInstall", null))

        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val oldMode = prefs.getString("app_route_mode", null)
        val oldPackages = prefs.getStringSet("app_route_packages", null)?.toSet()
        assertTrue(prefs.edit().putString("app_route_mode", "all").remove("app_route_packages").commit())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull("VPN permission missing", VpnService.prepare(context))
        assertNotEquals("Transfer must originate from a separate Android UID", Process.myUid(), shell("id -u").trim().toInt())
        try {
            stop()
            assertFalse("Synthetic subscription may not use cleartext", android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("owner-sub.phantom.test"))
            if (baseline) validateOldHttpsFixture()
            val raw = provider().toString()
            val store = SubscriptionStore(context)
            val itemId = "owner-native-probe-subscription"
            if (baseline) {
                val seeded = SubscriptionParser.parse(raw).copy(id = itemId, source = subscriptionUrl,
                    customTitle = "Preserved owner title", updatedAt = System.currentTimeMillis())
                store.update { current -> current.filterNot { it.id == itemId } + seeded }
                assertTrue(marker.edit().putLong("savedUpdatedAt", seeded.updatedAt).commit())
            }
            val saved = store.read().single { it.id == itemId && it.source == subscriptionUrl }
            assertEquals(marker.getLong("savedUpdatedAt", -1L), saved.updatedAt)
            assertEquals("Preserved owner title", saved.customTitle)
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
            await(40_000, "Expected real verification outcome not observed") {
                val s = VpnRuntimeBridge.snapshot(context)
                s.available && s.running && s.connectedSince > 0L && s.profileDigest != null &&
                    !s.blocking && (if (baseline) s.status == PhantomVpnService.STATUS_DEGRADED &&
                        s.error.contains("HTTPS через VPN не подтвердился")
                    else s.status == PhantomVpnService.STATUS_CONNECTED)
            }
            val snapshot = VpnRuntimeBridge.snapshot(context)
            val route = checkNotNull(SubscriptionRefresh.route(context, snapshot.status,
                snapshot.profileDigest, snapshot.connectedSince))
            assertTrue(ActiveVpnSubscriptionProxy.isActive(context, route))
            assertRealTunTransfer()
            val beforeTls = ownerTlsCount()
            val download = runBlocking {
                runCatching {
                    SubscriptionRefresh.withBudget(manual = true) {
                        SubscriptionFetcher.download(context, subscriptionUrl, "synthetic-owner-test",
                            previous = saved, vpnRoute = route, manual = true)
                    }
                }
            }
            if (baseline) {
                assertTrue("Exact .80 should reproduce its false negative on a real working transport", download.isFailure)
                assertFalse("Wrong fixture failure", download.exceptionOrNull()?.message.orEmpty().contains("CLEARTEXT"))
                assertEquals("Old strict route must not reach the TLS origin", beforeTls, ownerTlsCount())
                assertEquals(saved.updatedAt, store.read().single { it.id == itemId }.updatedAt)
                println("PH_OWNER_REPRO phase=before status=${snapshot.status} refreshFailure=${download.exceptionOrNull()?.javaClass?.simpleName}")
            } else {
                val remote = download.getOrThrow()
                assertEquals("Fixed strict route must reach the trusted TLS origin exactly once", beforeTls + 1, ownerTlsCount())
                val parsed = SubscriptionParser.parse(remote.body)
                assertEquals(1, parsed.servers.size)
                assertEquals("Owner regression fixture", parsed.servers.single().name)
                assertTrue(ActiveVpnSubscriptionProxy.isActive(context, route))
                val refreshed = SubscriptionMutations.downloaded(parsed, remote, saved.source, saved)
                store.update { current -> SubscriptionMutations.replaceDownloaded(current, saved, refreshed, strict = true) }
                val stored = store.read().single { it.id == itemId }
                assertEquals(saved.source, stored.source)
                assertEquals(saved.customTitle, stored.customTitle)
                assertTrue(stored.updatedAt > saved.updatedAt)
                assertEquals("Owner regression fixture", stored.servers.single().name)
                // Independently ask a certificate-verified real HTTPS endpoint.
                val verified = runBlocking {
                    listOf("https://www.gstatic.com/generate_204" to 204,
                        "https://www.cloudflare.com/cdn-cgi/trace" to 200).any { (url, code) ->
                        runCatching {
                            PhantomHttp.get(context, url, callTimeoutMs = 5_000,
                                vpnRoute = route, manual = true) { response -> response.code } == code
                        }.getOrDefault(false)
                    }
                }
                assertTrue("Green must have actual authenticated HTTPS evidence", verified)
                println("PH_OWNER_FIXED phase=after status=${snapshot.status} subscription=1 https=true sameInstall=true")
            }
            val before = entryPayloads()
            val refused = runBlocking { runCatching {
                SubscriptionFetcher.download(context, directTrap, "synthetic-owner-test", vpnRoute = route, manual = true)
            } }
            assertTrue("Strict helper must refuse explicit direct payload route", refused.isFailure)
            assertEquals("Direct origin received subscription payload", before, entryPayloads())
            assertTrue("Native active session disappeared", ActiveVpnSubscriptionProxy.isActive(context, route))
            val current = VpnRuntimeBridge.snapshot(context)
            assertEquals(snapshot.connectedSince, current.connectedSince)
            assertEquals(snapshot.profileDigest, current.profileDigest)
            assertRealTunTransfer()
            stop()
            assertFalse("STOP must revoke strict helper credentials", ActiveVpnSubscriptionProxy.isActive(context, route))
            println("PH_OWNER_DIRECT_TRAP_ZERO phase=$phase staleRouteRevoked=true")
        } finally {
            stop()
            prefs.edit().putString("app_route_mode", oldMode).putStringSet("app_route_packages", oldPackages).commit()
        }
    }

    private fun fixtureControl(path: String, requestId: String) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("10.0.2.2", 34301), 2_000)
            socket.soTimeout = 2_000
            socket.getOutputStream().write(("POST $path HTTP/1.1\r\nHost: fixture\r\nX-Handover: $requestId\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
            val status = socket.getInputStream().bufferedReader().readLine().orEmpty()
            assertTrue("Disposable fixture refused $path: $status", Regex("HTTP/1\\.[01] 204\\b").containsMatchIn(status))
        }
    }

    /** Verification sites fail independently of the transport. The actual
     * user's Home refresh button must still update its owner, and restore
     * green only after the external verifier works again. */
    @Test fun verifierOutagePreservesRealUiRefreshAndRecoversSameSession() {
        assertEquals("after", phase)
        val store = SubscriptionStore(context)
        val itemId = "owner-native-probe-subscription"
        val raw = provider().toString()
        val activeId = "owner-native-active-local"
        val remoteRaw = provider().put("remarks", "Previous owner fixture").toString()
        val activeOwner = SubscriptionParser.parse(raw).copy(id = activeId,
            source = "", title = "Active route fixture", updatedAt = System.currentTimeMillis())
        val remoteOwner = SubscriptionParser.parse(remoteRaw).copy(id = itemId,
            source = subscriptionUrl, title = "Preserved owner title",
            customTitle = "Preserved owner title", updatedAt = System.currentTimeMillis())
        store.update { current -> current.filterNot { it.id == activeId || it.id == itemId } + activeOwner + remoteOwner }
        val saved = store.read().single { it.id == itemId }
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val oldMode = prefs.getString("app_route_mode", null)
        val oldPackages = prefs.getStringSet("app_route_packages", null)?.toSet()
        assertEquals(108L, context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
        val oldSelected = prefs.getString("selected_server_id", null)
        val oldPinned = prefs.getString("pinned_sub_id", null)
        assertTrue(prefs.edit().putString("app_route_mode", "all").remove("app_route_packages")
            .putString("selected_server_id", activeOwner.servers.single().id).remove("pinned_sub_id").commit())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull("VPN permission missing", VpnService.prepare(context))
        assertNotEquals("Transfer must originate from a separate Android UID", Process.myUid(), shell("id -u").trim().toInt())
        val requestId = java.util.UUID.randomUUID().toString()
        stop()
        // The existing fixture permits an outage only after a real external
        // HTTPS check. Prime with the same candidate/profile, then stop.
        context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
        await(40_000, "Candidate could not prime the verified fixture") {
            val s = VpnRuntimeBridge.snapshot(context)
            s.status == PhantomVpnService.STATUS_CONNECTED && s.running && !s.blocking
        }
        stop()
        fixtureControl("/HandoverStart", requestId)
        fixtureControl("/HandoverBlock", requestId)
        var restored = false
        try {
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
            await(40_000, "The real unavailable verifier must leave an active unconfirmed TUN") {
                val s = VpnRuntimeBridge.snapshot(context)
                s.running && s.status == PhantomVpnService.STATUS_DEGRADED && s.connectedSince > 0L &&
                    !s.blocking && s.error.contains("HTTPS через VPN не подтвердился")
            }
            val initial = VpnRuntimeBridge.snapshot(context)
            val route = checkNotNull(SubscriptionRefresh.route(context, initial.status, initial.profileDigest, initial.connectedSince))
            assertRealTunTransfer("outage")
            val beforeTrap = entryPayloads()
            val beforeTls = ownerTlsCount()
            ActivityScenario.launch(MainActivity::class.java).use {
                val yellow = hasText("Связь не подтверждена")
                compose.waitUntil(20_000) { compose.onAllNodes(yellow).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(yellow).assertExists()
                val refresh = hasContentDescription("Обновить подписку ${saved.title}")
                compose.onNode(hasScrollAction()).performScrollToNode(refresh)
                compose.waitUntil(10_000) {
                    compose.onAllNodes(refresh and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNode(refresh and isEnabled()).performTouchInput { click() }
                compose.waitUntil(20_000) {
                    store.read().single { it.id == itemId }.updatedAt > saved.updatedAt
                }
                val result = store.read().single { it.id == itemId }
                assertEquals(saved.customTitle, result.customTitle)
                assertEquals(saved.source, result.source)
                assertEquals("Owner regression fixture", result.servers.single().name)
                assertTrue("Manual UI refresh must not claim verification while HTTPS probes are blocked",
                    VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_DEGRADED)
                assertEquals("UI refresh must not have used the direct origin", beforeTrap, entryPayloads())
                assertEquals("The real UI request must reach the trusted TLS origin", beforeTls + 1, ownerTlsCount())
                fixtureControl("/HandoverRestore", requestId)
                restored = true
                await(75_000, "External verifier recovered but the live TUN did not") {
                    VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_CONNECTED
                }
                val recovered = VpnRuntimeBridge.snapshot(context)
                assertEquals("Healthy TUN need not be replaced to recover verifier", initial.connectedSince, recovered.connectedSince)
                assertEquals(initial.profileDigest, recovered.profileDigest)
                assertTrue(ActiveVpnSubscriptionProxy.isActive(context, route))
                val green = hasText("Подключено")
                compose.onNode(hasScrollAction()).performScrollToNode(green)
                compose.waitUntil(20_000) { compose.onAllNodes(green).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(green).assertExists()
                assertRealTunTransfer("restored")
                println("PH_OWNER_OUTAGE_UI yellow=true refreshPersisted=true greenAfterHttps=true sameSession=true directTrapZero=true")
            }
        } finally {
            if (!restored) runCatching { fixtureControl("/HandoverRestore", requestId) }
            stop()
            prefs.edit().putString("app_route_mode", oldMode).putStringSet("app_route_packages", oldPackages)
                .putString("selected_server_id", oldSelected).putString("pinned_sub_id", oldPinned).commit()
        }
    }

    private fun proveDeniedNative(raw: JSONObject) {
        val (ordinary, strict) = ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        raw.getJSONArray("inbounds").getJSONObject(0).put("protocol", "http").put("listen", "127.0.0.1").put("port", ordinary)
        val config = XrayConfigBuilder.withProxyEgressCheck(raw.toString(), strict, "owner-fixture-proof")
        val core = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(code: Long, message: String): Long = 0
        })
        try {
            core.startLoop(config, 0)
            val before = entryPayloads()
            val beforeTls = ownerTlsCount()
            // Real TLS through the authenticated helper, with the same exact
            // domain-specific platform CA. A CONNECT response alone isn't
            // evidence because Xray can send it before opening the outbound.
            val client = okhttp3.OkHttpClient.Builder()
                .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", strict)))
                .proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null else
                        response.request.newBuilder().header("Proxy-Authorization",
                            okhttp3.Credentials.basic("phantom", "owner-fixture-proof")).build()
                }
                .retryOnConnectionFailure(false).callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build()
            val delivered = runCatching {
                client.newCall(okhttp3.Request.Builder().url(subscriptionUrl).build()).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            assertFalse("Unsafe graph produced successful HTTPS response", delivered)
            assertEquals("Unsafe graph reached real TLS origin", beforeTls, ownerTlsCount())
            assertEquals("Unsafe graph leaked to direct trap", before, entryPayloads())
        } finally {
            core.stopLoop()
        }
    }

    @Test fun nativeUnsafeGraphsCannotLeakSubscription() {
        assertEquals("after", phase)
        stop()
        XrayEnvironment.initialize(context)
        val redirected = provider()
        redirected.getJSONArray("outbounds").getJSONObject(1).put("settings", JSONObject().put("redirect", "10.0.2.2:34304"))
        proveDeniedNative(redirected)
        val reinjected = provider()
        reinjected.getJSONArray("outbounds").put(1, JSONObject().put("tag", "socket-direct").put("protocol", "loopback")
            .put("settings", JSONObject().put("inboundTag", "reinjected")))
        reinjected.getJSONArray("outbounds").put(JSONObject().put("tag", "direct-fallback").put("protocol", "freedom")
            .put("settings", JSONObject().put("redirect", "10.0.2.2:34304")))
        reinjected.put("routing", JSONObject().put("rules", JSONArray()
            .put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("reinjected")).put("outboundTag", "direct-fallback"))
            .put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("client")).put("outboundTag", "proxy"))))
        proveDeniedNative(reinjected)
        val cycle = provider()
        cycle.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings").getJSONObject("sockopt").put("dialerProxy", "proxy")
        proveDeniedNative(cycle)
        println("PH_OWNER_PREFIX_NATIVE_ZERO redirect=true reinject=true cycle=true")
    }

    @Test fun nativeMixedFallbackAndLegacyRemainDenied() {
        assertEquals("after", phase)
        stop()
        XrayEnvironment.initialize(context)
        val balancer = provider()
        // Pinned random fallback requires Observatory. This is native Xray
        // feature wiring, not a proof-policy change. Observe only the proxy;
        // the dangerous direct payload fallback is separate from its dialer.
        balancer.put("observatory", JSONObject().put("subjectSelector", JSONArray().put("proxy"))
            .put("enableConcurrency", true).put("probeURL", "http://127.0.0.1:34301/Observe")
            .put("probeInterval", "10s"))
        balancer.getJSONArray("outbounds").put(JSONObject().put("tag", "mixed-direct").put("protocol", "freedom")
            .put("settings", JSONObject().put("redirect", "10.0.2.2:34304")))

        balancer.getJSONObject("routing")
            .put("rules", JSONArray().put(JSONObject().put("type", "field")
                .put("inboundTag", JSONArray().put("client")).put("balancerTag", "mixed")))
            .put("balancers", JSONArray().put(JSONObject().put("tag", "mixed")
                .put("selector", JSONArray().put("proxy").put("mixed-direct")).put("fallbackTag", "mixed-direct")
                .put("strategy", JSONObject().put("type", "random"))))
        proveDeniedNative(balancer)
        // The pinned Xray parser no longer supports legacy proxySettings; our
        // static proof still rejects it even before native config validation.
        val legacy = provider()
        legacy.getJSONArray("outbounds").getJSONObject(0).put("proxySettings", JSONObject().put("tag", "socket-direct"))
        val (ordinary, strict) = ServerSocket(0).use { a -> ServerSocket(0).use { b -> a.localPort to b.localPort } }
        legacy.getJSONArray("inbounds").getJSONObject(0).put("protocol", "http").put("listen", "127.0.0.1").put("port", ordinary)
        val config = XrayConfigBuilder.withProxyEgressCheck(legacy.toString(), strict, "owner-fixture-proof")
        val core = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(code: Long, message: String): Long = 0
        })
        try {
            val failure = runCatching { core.startLoop(config, 0) }.exceptionOrNull()
            assertNotNull("Native Xray must reject removed legacy proxySettings", failure)
            assertTrue("Unexpected legacy rejection: ${failure?.message}",
                failure?.message.orEmpty().contains("proxySettings", ignoreCase = true))
        } finally { runCatching { core.stopLoop() } }
        println("PH_OWNER_REMAINING_NATIVE_ZERO mixedFallback=true legacyRejected=true")
    }
}
