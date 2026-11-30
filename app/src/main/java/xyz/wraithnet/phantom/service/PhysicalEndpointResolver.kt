package xyz.wraithnet.phantom.service

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Fresh A/AAAA only on an actual failed TUIC path or an underlay change. */
internal object PhysicalEndpointResolver {
    private const val TIMEOUT_MS = 8_000L
    // API 26–28 cannot cancel getAllByName. Bound it to one owned thread with
    // no queued lookups, while the coroutine and STOP remain cancellable.
    private val legacyBusy = AtomicBoolean(false)
    private val legacy = Executors.newSingleThreadExecutor { action ->
        Thread(action, "phantom-endpoint-dns").apply { isDaemon = true }
    }

    suspend fun resolve(network: Network, host: String): List<String> {
        val values = if (Build.VERSION.SDK_INT >= 29) coroutineScope {
            val v4 = async { query(network, host, DnsResolver.TYPE_A) }
            val v6 = async { query(network, host, DnsResolver.TYPE_AAAA) }
            v4.await() + v6.await()
        } else {
            if (!legacyBusy.compareAndSet(false, true)) return emptyList()
            val answer = CompletableDeferred<List<InetAddress>>()
            legacy.execute {
                try { answer.complete(runCatching { network.getAllByName(host).toList() }
                    .getOrDefault(emptyList())) }
                finally { legacyBusy.set(false) }
            }
            withTimeoutOrNull(TIMEOUT_MS) { answer.await() }.orEmpty()
        }
        return values.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct()
    }

    @androidx.annotation.RequiresApi(29)
    private suspend fun query(network: Network, host: String, type: Int): List<InetAddress> {
        val answer = CompletableDeferred<List<InetAddress>>()
        val cancellation = CancellationSignal()
        return try {
            DnsResolver.getInstance().query(network, host, type,
                DnsResolver.FLAG_NO_CACHE_LOOKUP, Executor { it.run() }, cancellation,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(addresses: List<InetAddress>, rcode: Int) {
                        answer.complete(if (rcode == 0) addresses else emptyList())
                    }
                    override fun onError(error: DnsResolver.DnsException) { answer.complete(emptyList()) }
                })
            withTimeoutOrNull(TIMEOUT_MS) { answer.await() }.orEmpty()
        } finally { cancellation.cancel() }
    }
}
