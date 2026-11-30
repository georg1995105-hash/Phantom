package xyz.wraithnet.phantom.service

import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real production warn-level native log -> private owner IPC, with no debug logging. */
@RunWith(AndroidJUnit4::class)
class SingBoxTransportObserverAndroidTest {
    @Test fun nativeTuicHandshakeFailureReachesOnlyItsCurrentOwner() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val assets = instrumentation.context.assets
        assertTrue("The isolated blackhole peer is required", "peers.json" in assets.list("").orEmpty())
        val peers = JSONObject(assets.open("peers.json").bufferedReader().use { it.readText() })
        assertTrue("The deliberate TUIC blackhole fixture is required", peers.has("tuic-fallback-v4"))
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "appops set ${context.packageName} ACTIVATE_VPN allow")).use { it.readBytes() }
        assertNull(VpnService.prepare(context))
        val called = CountDownLatch(1)
        val count = AtomicInteger()
        val bridge = SingBoxBridge(context, onTransportFailure = {
            count.incrementAndGet()
            called.countDown()
        })
        try {
            val port = bridge.start(peers.getString("tuic-fallback-v4"), resolvedServerIp = "192.0.2.201")
            Socket("127.0.0.1", port).use { socket ->
                socket.getOutputStream().write(AeadBridgeFixture.tcp(bridge.bridgePassword, 34301,
                    payload = "GET /EndpointFallback HTTP/1.1\r\nHost: fixture\r\nConnection: close\r\n\r\n".toByteArray()))
                socket.getOutputStream().flush()
                assertTrue("Production warn-level libbox did not signal its failed TUIC handshake",
                    called.await(23, TimeUnit.SECONDS))
            }
            assertEquals("One handshake should cause one bounded owner signal", 1, count.get())
        } finally { bridge.stop() }
        instrumentation.waitForIdleSync()
        assertEquals("A retired worker delivered a late failure", 1, count.get())
    }
}
