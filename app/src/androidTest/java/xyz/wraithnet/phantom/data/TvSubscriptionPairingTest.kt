package xyz.wraithnet.phantom.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class TvSubscriptionPairingTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun cancellationClosesAnAcceptedPartialPacketWithoutWaitingForTimeout() = runBlocking {
        val old = TvSubscriptionPairing.listen(context)
        val address = android.net.Uri.parse(old.qrCode)
        val receiving = launch(Dispatchers.IO) { old.receive { _, _ -> error("Partial packet must never import") } }
        java.net.Socket(address.getQueryParameter("ip"), address.getQueryParameter("port")!!.toInt()).use { client ->
            client.soTimeout = 2000
            val output = java.io.DataOutputStream(client.getOutputStream())
            output.writeInt(100)
            output.writeByte(1)
            output.flush()
            // Give the receiver a chance to enter readFully after accept. The
            // full-packet body deliberately never arrives.
            delay(150)
            withTimeout(2000) { receiving.cancelAndJoin() }
            try {
                assertEquals(-1, client.getInputStream().read())
            } catch (timeout: java.net.SocketTimeoutException) {
                throw timeout
            } catch (_: java.net.SocketException) { /* reset also proves peer socket closure */ }
        }
        val fresh = TvSubscriptionPairing.listen(context)
        try {
            withTimeout(25_000) {
                val result = async(Dispatchers.IO) { fresh.receive { _, _ -> true } }
                old.close()
                assertTrue(TvSubscriptionPairing.send(context, fresh.qrCode, "https://example.org/sub", "Fresh"))
                assertTrue(result.await())
            }
        } finally { old.close(); fresh.close() }
    }

    @Test fun qrContainsOnlyEphemeralPairingDataNotSubscriptionSecrets() = runBlocking {
        val listener = TvSubscriptionPairing.listen(context)
        try {
            assertTrue(TvSubscriptionPairing.isPairingCode(listener.qrCode))
            assertTrue(listener.qrCode.startsWith("phantom://pair?"))
            assertFalse(listener.qrCode.contains("subscription"))
            assertFalse(listener.qrCode.contains("password"))
            assertFalse(TvSubscriptionPairing.isPairingCode("vless://example.org"))
            assertFalse(TvSubscriptionPairing.isPairingCode("https://example.org"))
        } finally {
            listener.close()
        }
    }

    @Test fun incompletePacketFromAnActivePeerStillReportsAnIoFailure() = runBlocking {
        val listener = TvSubscriptionPairing.listen(context)
        val address = android.net.Uri.parse(listener.qrCode)
        try {
            supervisorScope {
                val receiving = async(Dispatchers.IO) {
                    listener.receive { _, _ -> error("An incomplete packet must never import") }
                }
                java.net.Socket(address.getQueryParameter("ip"),
                    address.getQueryParameter("port")!!.toInt()).use { client ->
                    val output = java.io.DataOutputStream(client.getOutputStream())
                    output.writeInt(100)
                    output.writeByte(1)
                    output.flush()
                    client.shutdownOutput()
                    val failure = withTimeout(2000) {
                        try { receiving.await(); null } catch (error: IOException) { error }
                    }
                    assertNotNull("A peer EOF must not become cancellation or successful import", failure)
                }
            }
        } finally { listener.close() }
    }

    @Test fun selectedSubscriptionIsEncryptedTransferredAndAcknowledgedAfterSave() = runBlocking {
        val listener = TvSubscriptionPairing.listen(context)
        val secret = "https://example.org/subscription?token=TOP_PRIVATE_PASSWORD"
        val title = "A private test subscription"
        var savedSource: String? = null
        var savedTitle: String? = null
        try {
            assertFalse(listener.qrCode.contains("TOP_PRIVATE_PASSWORD"))
            withTimeout(25_000L) {
                val receiving = async(Dispatchers.IO) {
                    listener.receive { source, name ->
                        savedSource = source
                        savedTitle = name
                        true
                    }
                }
                assertTrue(TvSubscriptionPairing.send(context, listener.qrCode, secret, title))
                assertTrue(receiving.await())
            }
            assertEquals(secret, savedSource)
            assertEquals(title, savedTitle)
        } finally {
            listener.close()
        }
    }

    @Test fun recipientCanRejectImportAndSenderDoesNotReportSuccess() = runBlocking {
        val listener = TvSubscriptionPairing.listen(context)
        try {
            withTimeout(25_000L) {
                val receiving = async(Dispatchers.IO) {
                    listener.receive { _, _ -> false }
                }
                assertFalse(TvSubscriptionPairing.send(context, listener.qrCode,
                    "https://example.org/subscription?key=fake", "test"))
                assertFalse(receiving.await())
            }
        } finally {
            listener.close()
        }
    }
}
