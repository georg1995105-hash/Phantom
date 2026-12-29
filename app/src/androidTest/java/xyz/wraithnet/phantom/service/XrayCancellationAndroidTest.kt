package xyz.wraithnet.phantom.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.BuildConfig
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.SubscriptionStore
import java.net.Socket
import java.util.UUID

/** Fault injection runs only in debug; the same service/TUN/IPC path is used in release. */
@RunWith(AndroidJUnit4::class)
class XrayCancellationAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun pid(): Int = context.getSystemService(ActivityManager::class.java)
        .runningAppProcesses.orEmpty().firstOrNull { it.processName in setOf("${context.packageName}:xray", "${context.packageName}:xray_handover") }?.pid ?: -1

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
        await(6_000, "STOP did not retire Xray and publish disconnected") {
            pid() <= 0 && VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_DISCONNECTED
        }
    }

    private fun start(raw: String, delay: Long = 0) {
        context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw)
            .putExtra(PhantomVpnService.EXTRA_TEST_XRAY_START_DELAY_MS, delay))
    }

    private fun entryPayloads(): Int {
        // App UID is intentionally excluded from its own TUN. This reads only a
        // local fixture counter; the tested packet originates from shell UID.
        return Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("10.0.2.2", 34301), 2_000)
            socket.soTimeout = 2_000
            socket.getOutputStream().write("GET /TcpEntryCounts HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray())
            val response = socket.getInputStream().bufferedReader().readText()
            check(response.startsWith("HTTP/1.0 200") || response.startsWith("HTTP/1.1 200"))
            JSONArray(response.substringAfter("\r\n\r\n")).getInt(1)
        }
    }

    private fun sendPhysicalPacket() {
        ShellSocketProbe.exchange("10.0.2.2", 34304, "guard-probe".toByteArray(), timeoutSeconds = 2)
    }

    private fun assertBlocked() {
        val before = entryPayloads()
        sendPhysicalPacket()
        assertEquals("Included shell UID leaked to the physical network while TUN was unserved", before, entryPayloads())
    }

    private fun assertTunTransfer() {
        // This address has no direct route to the origin. Only the XHTTP fixture
        // rewrites it to the HTTP responder, so HTTP success proves real TUN IO.
        val response = ShellSocketProbe.exchange("198.18.0.1", 34301,
            "GET /XrayCancellation HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n".toByteArray(),
            timeoutSeconds = 8).toString(Charsets.US_ASCII)
        assertTrue("Second UID did not transfer TCP through the Android TUN", Regex("HTTP/1\\.[01] 204\\b").containsMatchIn(response))
    }

    @Test fun stalledNativeStartupCanStopSwitchAndRecoverWithoutPhysicalLeak() {
        assumeTrue(BuildConfig.DEBUG)
        assumeTrue("Requires loopback CI protocol peers", "peers.json" in instrumentation.context.assets.list("").orEmpty())
        val peers = JSONObject(instrumentation.context.assets.open("peers.json").bufferedReader().use { it.readText() })
        val raw = peers.getString("VLESS-XHTTP") + "#Germany-XHTTP-FaultProbe"
        val replacement = ServerProfile("settings-retry", "France-XHTTP-SettingsRetry", "vless",
            raw = raw.substringBefore('#') + "#France-XHTTP-SettingsRetry")
        val owner = Subscription(UUID.randomUUID().toString(), "Settings retry", "https://settings-retry.invalid",
            listOf(replacement))
        val store = SubscriptionStore(context)
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val oldMode = prefs.getString("app_route_mode", null)
        val oldPackages = prefs.getStringSet("app_route_packages", null)?.toSet()
        assertTrue(prefs.edit().putString("app_route_mode", "all").remove("app_route_packages").commit())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull("VPN permission missing", VpnService.prepare(context))
        assertNotEquals("Probe must originate from another Android UID", Process.myUid(), shell("id -u").trim().toInt())
        try {
            stop()
            val before = entryPayloads()
            sendPhysicalPacket()
            assertTrue("Physical fixture was not reachable before VPN", entryPayloads() > before)

            start(raw, 60_000)
            await(10_000, "Fault-injected Xray worker was not created") { pid() > 0 }
            assertBlocked()
            val stoppedAt = SystemClock.elapsedRealtime()
            stop()
            assertTrue("STOP waited for the 60-second native startup", SystemClock.elapsedRealtime() - stoppedAt < 6_000)
            Thread.sleep(700)
            assertEquals("Late startup resurrected VPN after STOP", PhantomVpnService.STATUS_DISCONNECTED,
                VpnRuntimeBridge.snapshot(context).status)

            start(raw, 60_000)
            await(10_000, "Second fault-injected worker did not start") { pid() > 0 }
            val stalledPid = pid()
            assertBlocked()
            val switchedAt = SystemClock.elapsedRealtime()
            start(raw)
            await(25_000, "Profile replacement waited for the stalled old native startup") {
                pid() > 0 && pid() != stalledPid &&
                    VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_CONNECTED
            }
            assertTrue(SystemClock.elapsedRealtime() - switchedAt < 25_000)
            val live = VpnRuntimeBridge.snapshot(context)
            assertEquals("Germany-XHTTP-FaultProbe", live.serverName)
            assertEquals("🇩🇪 Германия", live.shortServerName)
            assertTunTransfer()

            val activePid = pid()
            Process.killProcess(activePid)
            await(4_000, "Worker death failed to invalidate Connected and retain TUN") {
                val current = VpnRuntimeBridge.snapshot(context)
                current.blocking && current.status == PhantomVpnService.STATUS_DEGRADED
            }
            assertBlocked()
            // A rejected replacement must not leave the old recovery timer
            // stale or change the protected session's profile.
            val rejected = java.util.concurrent.CountDownLatch(1)
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, event: Intent?) {
                    if (event?.getStringExtra(PhantomVpnService.EXTRA_ERROR)
                        ?.contains("Сохранённый профиль VPN недоступен") == true) rejected.countDown()
                }
            }
            androidx.core.content.ContextCompat.registerReceiver(context, receiver,
                android.content.IntentFilter(PhantomVpnService.ACTION_STATUS),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                context.startService(Intent(context, PhantomVpnService::class.java)
                    .setAction(PhantomVpnService.ACTION_START)
                    .putExtra(PhantomVpnService.EXTRA_PROFILE_REF, "0".repeat(64)))
                assertTrue("Missing profile not rejected",
                    rejected.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(VpnRuntimeBridge.snapshot(context).blocking)
                assertBlocked()
            } finally {
                context.unregisterReceiver(receiver)
            }
            await(35_000, "Owned Xray process did not recover within the bounded retry window") {
                pid() > 0 && pid() != activePid &&
                    VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_CONNECTED
            }
            assertEquals(live.profileDigest, VpnRuntimeBridge.snapshot(context).profileDigest)
            assertTunTransfer()

            store.update { it + owner }
            val previousPid = pid()
            assertTrue("Xray missing before the second crash", previousPid > 0 && previousPid != Process.myPid())
            Process.killProcess(previousPid)
            await(4_000, "Second Xray death did not retain TUN") {
                VpnRuntimeBridge.snapshot(context).blocking
            }
            val keepActive = prefs.all["keep_active"] as? Boolean
            try {
                assertTrue(prefs.edit().putString("keep_active", "wrong-type-for-test").commit())
                start(replacement.raw)
                await(8_000, "Explicit replacement did not report the settings failure") {
                    val current = VpnRuntimeBridge.snapshot(context)
                    current.blocking && current.error.contains("настройки VPN недоступны")
                }
                assertBlocked()
            } finally {
                val restore = prefs.edit()
                if (keepActive == null) restore.remove("keep_active")
                else restore.putBoolean("keep_active", keepActive)
                assertTrue(restore.commit())
            }
            await(35_000, "Explicit replacement was not retried") {
                val current = VpnRuntimeBridge.snapshot(context)
                current.status == PhantomVpnService.STATUS_CONNECTED && !current.blocking
            }
            val expectedDigest = ActiveVpnSubscriptionProxy.digestForProfile(replacement.raw)
            assertEquals("Retry returned to the previous profile",
                expectedDigest, VpnRuntimeBridge.snapshot(context).profileDigest)
            assertTunTransfer()
        } finally {
            runCatching { stop() }
            store.update { items -> items.filterNot { it.id == owner.id } }
            assertTrue(prefs.edit().putString("app_route_mode", oldMode)
                .putStringSet("app_route_packages", oldPackages).commit())
        }
    }
}
