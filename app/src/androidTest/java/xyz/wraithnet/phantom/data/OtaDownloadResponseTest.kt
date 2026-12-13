package xyz.wraithnet.phantom.data

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
class OtaDownloadResponseTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun part() = File.createTempFile("ota-response-", ".part", context.cacheDir)
    private suspend fun transfer(server: MockWebServer, file: File, size: Long,
        onChunk: (Int, Long) -> Unit = { _, _ -> }): Long {
        val offset = file.length()
        val request = Request.Builder().url(server.url("/asset")).apply {
            OtaDownloadResponse.headers(offset).forEach { (key, value) -> header(key, value) }
        }.build()
        val job = currentCoroutineContext()
        return OkHttpClient().newCall(request).readCancellable { response ->
            OtaDownloadResponse.write(response, file, offset, size, { job.ensureActive() }, onChunk)
        }
    }

    @Test fun exact206ResumesWithoutDownloadingThePrefixAgain() = runBlocking {
        val file = part().apply { writeText("0123") }
        try { MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4-9/10")
                .setBody("456789"))
            assertEquals(6L, transfer(server, file, 10))
            assertEquals("0123456789", file.readText())
            assertEquals("bytes=4-", server.takeRequest().getHeader("Range"))
        } } finally { file.delete() }
    }

    @Test fun ignoredRange200ReplacesInsteadOfAppending() = runBlocking {
        val file = part().apply { writeText("0123") }
        try { MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("0123456789"))
            assertEquals(10L, transfer(server, file, 10))
            assertEquals("0123456789", file.readText())
        } } finally { file.delete() }
    }

    @Test fun mismatched206IsRejectedBeforeTouchingTheSavedPrefix() = runBlocking {
        val file = part().apply { writeText("0123") }
        try { MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3-8/10")
                .setBody("345678"))
            try { transfer(server, file, 10); fail("Mismatched range must fail") }
            catch (_: IllegalArgumentException) { }
            assertEquals("0123", file.readText())
        } } finally { file.delete() }
    }

    @Test fun truncatedBodyRetainsBytesAndTheNextRequestContinuesThem() = runBlocking {
        val file = part().apply { writeText("0123") }
        try { MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setBody("45")
                .setHeader("Content-Range", "bytes 4-9/10").setHeader("Content-Length", 6)
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
            try { transfer(server, file, 10); fail("Truncated body must fail") }
            catch (_: IOException) { }
            assertEquals("012345", file.readText())
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 6-9/10")
                .setBody("6789"))
            assertEquals(4L, transfer(server, file, 10))
            assertEquals("0123456789", file.readText())
            assertEquals("bytes=4-", server.takeRequest().getHeader("Range"))
            assertEquals("bytes=6-", server.takeRequest().getHeader("Range"))
        } } finally { file.delete() }
    }

    @Test fun cancelClosesThePartialWriterBeforeTheNextAttempt() = runBlocking {
        val file = part()
        val chunk = CountDownLatch(1)
        try { MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("01").setHeader("Content-Length", 10))
            val request = async { transfer(server, file, 10) { _, _ -> chunk.countDown() } }
            assertTrue(withContext(Dispatchers.IO) { chunk.await(5, TimeUnit.SECONDS) })
            withTimeout(2000) { request.cancelAndJoin() }
            val saved = file.length()
            assertTrue(saved in 1L..9L)
            server.enqueue(MockResponse().setBody("0123456789"))
            transfer(server, file, 10)
            assertEquals("0123456789", file.readText())
        } } finally { file.delete() }
    }

    @Test fun operationalReadFailureDoesNotDeleteOrRedownloadCachedApk() = runBlocking {
        val isolated = object : ContextWrapper(context) {
            private val root = File(super.getCacheDir(), "ota-cache-test-${UUID.randomUUID()}").apply { mkdirs() }
            override fun getCacheDir(): File = root
        }
        val bytes = ByteArray(2048) { it.toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val release = PhantomRelease("99.0.0", "", digest, bytes.size.toLong(), "")
        val file = File(File(isolated.cacheDir, "updates").apply { mkdirs() }, PhantomUpdates.cacheName(release))
        file.writeBytes(bytes)
        try {
            android.system.Os.chmod(file.absolutePath, 0)
            // Debug builds must fail the signer gate before touching even an unreadable cache.
            assertEquals(false, PhantomUpdates.hasOfficialSigningCertificate(isolated))
            try {
                PhantomUpdates.download(isolated, release, {})
                fail("Debug signature must not authorize an OTA")
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("подпись установленного приложения"))
            }
            assertTrue(file.exists())
            // Exercise the same post-gate cache path independently. A miss would permit a redownload.
            try {
                PhantomUpdates.verifiedCacheHit(isolated, file, release, {}, null)
                fail("Unreadable APK must report the I/O error")
            } catch (_: IOException) { }
            assertTrue("An operational read error must preserve the cache", file.exists())
        } finally {
            if (file.exists()) android.system.Os.chmod(file.absolutePath, 384)
            isolated.cacheDir.deleteRecursively()
        }
    }
}
