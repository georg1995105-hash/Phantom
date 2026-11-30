package xyz.wraithnet.phantom.service

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class ProfileProbeCancellationTest {
    @Test fun cancelledVpnVerificationClosesAStalledHttpSocket() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 4_000
            val requested = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val closed = AtomicBoolean(false)
            val server = Thread {
                try {
                    listener.accept().use { socket ->
                        socket.soTimeout = 4_000
                        val input = socket.getInputStream()
                        val headers = StringBuilder()
                        while (!headers.endsWith("\r\n\r\n") && headers.length < 8192) {
                            val next = input.read()
                            check(next >= 0)
                            headers.append(next.toChar())
                        }
                        requested.countDown()
                        // Deliberately never send HTTP headers; the caller must cancel
                        // the actual socket instead of waiting its 30-second deadline.
                        closed.set(runCatching { input.read() == -1 }
                            .getOrElse { it is java.net.SocketException })
                    }
                } finally { finished.countDown() }
            }.apply { isDaemon = true; start() }
            val pending = launch(Dispatchers.IO) {
                runCatching { measureHttp(listener.localPort, "fixture-only", "http://127.0.0.1/probe", 30_000) }
            }
            try {
                assertTrue("Proxy did not receive the request", requested.await(4, TimeUnit.SECONDS))
                val at = SystemClock.elapsedRealtime()
                pending.cancelAndJoin()
                assertTrue("Cancelled probe kept its HTTP request alive", finished.await(2, TimeUnit.SECONDS))
                assertTrue("Proxy did not observe socket EOF after cancellation", closed.get())
                assertTrue("Cancellation waited for the network timeout", SystemClock.elapsedRealtime() - at < 2_000)
            } finally {
                pending.cancelAndJoin()
                server.join(300)
            }
        }
    }
}
