package xyz.wraithnet.phantom.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CancellableHttpTest {
    @Test fun cancellationBeforeHeadersCancelsTheRealCall() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val call = OkHttpClient().newCall(Request.Builder().url(server.url("/wait")).build())
            val request = async { call.readCancellable { it.body!!.string() } }
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
            withTimeout(2000) { request.cancelAndJoin() }
            assertTrue(call.isCanceled())
        }
    }

    @Test fun cancellationDuringBodyReadClosesSocketAndReleasesReader() = runBlocking {
        MockWebServer().use { server ->
            // Keep-alive body claims more bytes than arrive. No artificial
            // sleeping server thread is needed to hold the body read open.
            server.enqueue(MockResponse().setBody("a").setHeader("Content-Length", 100))
            val started = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val call = OkHttpClient().newCall(Request.Builder().url(server.url("/slow-body")).build())
            val request = async {
                call.readCancellable {
                    started.countDown()
                    try { it.body!!.string() } finally { finished.countDown() }
                }
            }
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            withTimeout(2000) { request.cancelAndJoin() }
            assertTrue(call.isCanceled())
            assertTrue("Cancellation must release the blocking body reader",
                withContext(Dispatchers.IO) { finished.await(2, TimeUnit.SECONDS) })
        }
    }
}
