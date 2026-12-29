package xyz.wraithnet.phantom.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import xyz.wraithnet.phantom.service.VpnRuntimeBridge
import xyz.wraithnet.phantom.service.measureHttp
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Borrow the existing authenticated check inbound. No new VPN, profile parse or service start. */
internal object NetworkCheck {
    suspend fun run(
        context: Context,
        digest: String?,
        since: Long,
        direct: Boolean,
        progress: suspend (CheckStep, List<CheckReading>) -> Unit
    ): List<CheckReading> = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: throw CheckInterrupted()
        val network = cm.activeNetwork ?: throw CheckInterrupted()
        val route = if (digest == null) null else
            VpnRuntimeBridge.routeForDigest(context, digest, strictEgress = true) ?: throw CheckInterrupted()

        fun valid(): Boolean {
            if (cm.activeNetwork != network || cm.getNetworkCapabilities(network)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true) return false
            val state = VpnRuntimeBridge.snapshot(context)
            if (!state.available || state.blocking) return false
            if (route == null) return state.status == "disconnected" && state.profileDigest == null
            return state.status == "connected" && state.connectedSince == since &&
                state.profileDigest == digest && ActiveVpnSubscriptionProxy.isActive(context, route)
        }

        // The app UID is outside its own TUN. Only the explicit direct option may use this client.
        val outside by lazy {
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .socketFactory(network.socketFactory)
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
                })
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .callTimeout(CheckPlan.TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                .build()
        }
        CheckPlan.run(CheckPlan.steps(digest != null, direct), ::valid, progress) { step ->
            when (step.path) {
                CheckPath.PROFILE -> {
                    val current = route ?: throw CheckInterrupted()
                    measureHttp(current.port, current.password, step.target.url, CheckPlan.TIMEOUT_MS)
                }
                CheckPath.DIRECT -> {
                    val call = outside.newCall(Request.Builder().url(step.target.url)
                        .header("Connection", "close").build())
                    val start = System.nanoTime()
                    call.readCancellable { response ->
                        if (response.code == 204)
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start).coerceAtLeast(1L)
                        else null
                    }
                }
            }
        }
    }
}
