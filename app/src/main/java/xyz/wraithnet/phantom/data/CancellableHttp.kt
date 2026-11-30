package xyz.wraithnet.phantom.data

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/**
 * Cancellation owns the complete call, including a slow response body. The
 * reader must return a value, never a Response, stream or other borrowed body.
 * Reading on OkHttp's worker also keeps parsing and disk writes off Main.
 */
internal suspend fun <T> Call.readCancellable(read: (Response) -> T): T {
    val readerStarted = AtomicBoolean(false)
    val readerFinished = CompletableDeferred<Unit>()
    try { return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                readerStarted.set(true)
                try {
                    response.use {
                        if (!continuation.isActive) return
                        val result = read(it)
                        continuation.resume(result)
                    }
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                } finally {
                    readerFinished.complete(Unit)
                }
            }
        })
    } } finally {
        // A cancelled continuation resumes promptly, before an OkHttp reader
        // necessarily exits. Keep its owner/mutex alive until body/file handles
        // are closed; otherwise a new OTA can race the previous partial writer.
        // Queued calls that never entered the reader own no such resources.
        if (readerStarted.get()) withContext(NonCancellable) { readerFinished.await() }
    }
}
