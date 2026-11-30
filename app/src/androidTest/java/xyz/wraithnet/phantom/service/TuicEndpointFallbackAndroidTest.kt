package xyz.wraithnet.phantom.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections

/** Real platform DNS + QUIC + two native processes + second UID's Android TUN traffic. */
@RunWith(AndroidJUnit4::class)
class TuicEndpointFallbackAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun shell(command: String): ByteArray = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun pid(suffix: String): Int = context.getSystemService(ActivityManager::class.java)
        .runningAppProcesses.orEmpty().firstOrNull {
            it.processName == "${context.packageName}:$suffix"
        }?.pid ?: -1

    private fun tunIndex(): Int = Collections.list(NetworkInterface.getNetworkInterfaces())
        .firstOrNull { it.name.startsWith("tun") && it.isUp }?.index ?: -1

    private fun await(timeoutMs: Long, reason: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(75)
        }
        assertTrue(reason, condition())
    }

    private fun stop() {
        context.startService(Intent(context, PhantomVpnService::class.java).setAction(PhantomVpnService.ACTION_STOP))
        await(8_000, "VPN did not stop") {
            pid("xray") <= 0 && pid("singbox") <= 0 &&
                VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_DISCONNECTED
        }
    }

    private fun blackholePackets(): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress("10.0.2.2", 34301), 2_000)
        socket.soTimeout = 2_000
        socket.getOutputStream().write("GET /EndpointHoleCounts HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray())
        val response = socket.getInputStream().bufferedReader().readText()
        JSONObject(response.substringAfter("\r\n\r\n")).getInt("packets")
    }

    private fun assertTunTraffic() {
        val response = ShellSocketProbe.exchange("198.18.0.1", 34301,
            "GET /EndpointFallback HTTP/1.1\r\nHost: 198.18.0.1:34301\r\nConnection: close\r\n\r\n".toByteArray(),
            timeoutSeconds = 8)
        assertTrue("TCP did not pass through the unchanged Android TUN",
            Regex("HTTP/1\\.[01] 204\\b").containsMatchIn(response.toString(Charsets.US_ASCII)))
        val query = byteArrayOf(0x61, 0x42, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            5) + "entry".toByteArray() + byteArrayOf(7) + "phantom".toByteArray() +
            byteArrayOf(4) + "test".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        val dns = ShellSocketProbe.exchange("198.18.0.1", 34303, query, udp = true, timeoutSeconds = 5)
        assertTrue("UDP DNS did not pass through the unchanged Android TUN", dns.size >= 12)
        assertEquals(0x61, dns[0].toInt() and 255)
        assertEquals(0x42, dns[1].toInt() and 255)
        assertEquals(0x80, dns[2].toInt() and 0x80)
        assertEquals("DNS returned a resolver error", 0, dns[3].toInt() and 15)
        assertEquals(0, dns[6].toInt() and 255)
        assertEquals(1, dns[7].toInt() and 255)
        assertArrayEquals("UDP DNS returned a different answer",
            byteArrayOf(10, 0, 2, 2), dns.takeLast(4).toByteArray())
    }

    private fun verify(case: String, host: String, family6: Boolean) = runBlocking {
        val assets = instrumentation.context.assets
        assumeTrue("Requires disposable CI protocol peers", "peers.json" in assets.list("").orEmpty())
        val peers = JSONObject(assets.open("peers.json").bufferedReader().use { it.readText() })
        // CI provisions both families. Missing IPv6 transport or fixture must
        // remain an explicit failed gate instead of silently turning green.
        assertTrue("Required $case endpoint fixture was not provisioned", peers.has(case))
        val raw = peers.getString(case) + "#Germany-TUIC-Fallback"
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val oldMode = prefs.getString("app_route_mode", null)
        val oldApplications = prefs.getStringSet("app_route_packages", null)?.toSet()
        assertTrue(prefs.edit().putString("app_route_mode", "all").remove("app_route_packages").commit())
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertNull(VpnService.prepare(context))
        assertNotEquals(Process.myUid(), shell("id -u").toString(Charsets.US_ASCII).trim().toInt())
        try {
            stop()
            val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java).physicalNetwork())
            val addresses = PhysicalEndpointResolver.resolve(network, host)
            assertTrue("Actual physical DNS did not return the blackhole A", "192.0.2.201" in addresses)
            assertTrue("Actual physical DNS did not return the live alternate address",
                if (family6) addresses.any { ':' in it } else "192.0.2.200" in addresses)
            val before = blackholePackets()
            context.startForegroundService(VpnProfileSnapshotStore.startIntent(context, raw))
            await(12_000, "Initial native cores/TUN did not start") {
                pid("xray") > 0 && pid("singbox") > 0 && tunIndex() > 0 &&
                    VpnRuntimeBridge.snapshot(context).connectedSince > 0
            }
            val xray = pid("xray")
            val firstWorker = pid("singbox")
            val tun = tunIndex()
            val initial = VpnRuntimeBridge.snapshot(context)
            assertNotEquals("Initial blackholed path was incorrectly declared Connected",
                PhantomVpnService.STATUS_CONNECTED, initial.status)
            val since = initial.connectedSince
            await(100_000, "A blackholed first DNS address prevented automatic same-node recovery") {
                assertEquals("Address recovery replaced the live Xray process", xray, pid("xray"))
                assertEquals("Address recovery replaced the Android TUN", tun, tunIndex())
                VpnRuntimeBridge.snapshot(context).status == PhantomVpnService.STATUS_CONNECTED
            }
            assertTrue("The real first address never received QUIC packets", blackholePackets() > before)
            assertNotEquals("The failing worker was not replaced after alternate proof", firstWorker, pid("singbox"))
            val live = VpnRuntimeBridge.snapshot(context)
            assertEquals("Address fallback reset the session timer", since, live.connectedSince)
            assertEquals("Address fallback selected a different profile",
                ActiveVpnSubscriptionProxy.digestForProfile(raw), live.profileDigest)
            assertEquals("Germany-TUIC-Fallback", live.serverName)
            assertTunTraffic()
        } finally {
            runCatching { stop() }
            assertTrue(prefs.edit().putString("app_route_mode", oldMode)
                .putStringSet("app_route_packages", oldApplications).commit())
        }
    }

    @Test fun blackholedFirstAFindsSecondAWithoutReplacingTun() =
        verify("tuic-fallback-v4", "tuic-v4.phantom.test", false)

    @Test fun blackholedFirstAFindsWorkingAaaaWithoutReplacingTun() =
        verify("tuic-fallback-v6", "tuic-v6.phantom.test", true)
}
