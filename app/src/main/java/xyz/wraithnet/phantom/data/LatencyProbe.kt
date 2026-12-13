package xyz.wraithnet.phantom.data

import android.content.Context
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import xyz.wraithnet.phantom.service.ProfileLatencyClient
import xyz.wraithnet.phantom.service.ProfileTiming
import xyz.wraithnet.phantom.service.TcpPing

internal data class ServerPing(val milliseconds: Long?, val isHysteria: Boolean)

/** A TCP handshake on a shared port says nothing about a QUIC service. */
object LatencyProbe {
    private val tcpSlots = Semaphore(12)
    // Queue before binding. XrayLatencyService can run three measurements at once.
    private val xraySlots = Semaphore(3)
    private const val AUTO_TUIC_PING = "auto_tuic_ping"

    fun autoTuicEnabled(context: Context): Boolean =
        context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            .getBoolean(AUTO_TUIC_PING, false)

    fun setAutoTuicEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            .edit().putBoolean(AUTO_TUIC_PING, value).apply()
    }


    fun timeoutMs(context: Context): Int =
        context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            .getInt("ping_timeout_seconds", 4).coerceIn(2, 12) * 1000

    fun configure(context: Context, seconds: Int, autoTuic: Boolean? = null) {
        require(seconds in 2..12)
        val preferences = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val oldSeconds = preferences.getInt("ping_timeout_seconds", 4)
        val oldAuto = preferences.getBoolean(AUTO_TUIC_PING, false)
        val editor = preferences.edit().putInt("ping_timeout_seconds", seconds)
        autoTuic?.let { editor.putBoolean(AUTO_TUIC_PING, it) }
        if (!editor.commit()) {
            preferences.edit().putInt("ping_timeout_seconds", oldSeconds).putBoolean(AUTO_TUIC_PING, oldAuto).commit()
            error("Не удалось сохранить параметры пинга")
        }
    }

    internal suspend fun measureServer(
        context: Context, server: ServerProfile, target: String = "https://www.gstatic.com/generate_204",
    ): ServerPing {
        val hysteria = withContext(Dispatchers.Default) { hysteriaEntry(server) }
        val elapsed = when {
            hysteria != null -> xraySlots.withPermit {
                checkTraffic(context, hysteria, target, timeoutMs(context).coerceAtLeast(6_000))
            }
            ProtocolSupport.usesNativeLatency(server.scheme) ->
                checkTraffic(context, server, target, timeoutMs(context).coerceAtLeast(6_000))
            else -> measureTcp(context, server)
        }
        return ServerPing(elapsed, hysteria != null)
    }

    /** Test only the advertised primary entry, never its XHTTP fallback, observers or direct routes.
     * The app's live TUN and normal connectivity checks still use the full provider configuration.
     */
    internal fun hysteriaEntry(server: ServerProfile): ServerProfile? {
        if (!server.raw.trimStart().startsWith("{")) {
            return server.takeIf { ProtocolSupport.isHysteria(it.scheme) }
        }
        val root = JSONObject(server.raw)
        val entry = XrayOutboundLabels.configuredEntry(root) ?: return null
        if (!ProtocolSupport.isHysteria(entry.optString("protocol")) &&
            !ProtocolSupport.isHysteria(entry.optJSONObject("streamSettings")?.optString("network").orEmpty())) return null
        // Never bypass an upstream chain by silently removing a required dialer.
        require(!entry.has("proxySettings") &&
            entry.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.optString("dialerProxy").isNullOrBlank())
        val isolated = JSONObject().put("outbounds", JSONArray().put(entry))
        root.optJSONObject("dns")?.optJSONObject("hosts")?.let {
            isolated.put("dns", JSONObject().put("hosts", it))
        }
        return server.copy(raw = isolated.toString())
    }

    private suspend fun measureTcp(context: Context, server: ServerProfile): Long? {
        val peers = withContext(Dispatchers.Default) {
            runCatching { TcpEndpoint.listEntries(server) }.getOrDefault(emptyList())
        }
        val timeout = timeoutMs(context)
        suspend fun connect(peer: TcpEndpoint) = tcpSlots.withPermit { TcpPing.measure(context, peer, timeout) }
        if (peers.size <= 1) return peers.firstOrNull()?.let { connect(it) }
        // Race the provider's actual balancer members. Report the responding socket's RTT.
        return coroutineScope {
            val results = Channel<Long?>(Channel.UNLIMITED)
            val next = AtomicInteger()
            val workers = List(minOf(3, peers.size)) {
                launch {
                    while (true) {
                        val peer = peers.getOrNull(next.getAndIncrement()) ?: break
                        val elapsed = connect(peer)
                        results.send(elapsed)
                        if (elapsed != null) break
                    }
                }
            }
            try {
                repeat(peers.size) { results.receive()?.let { return@coroutineScope it } }
                null
            } finally {
                workers.forEach { it.cancel() }
            }
        }
    }

    /** A real response through the configured core, including its UDP transport or routing graph. */
    internal suspend fun checkTraffic(
        context: Context, server: ServerProfile, target: String, timeout: Int,
    ): Long? = probe(context, server, target, timeout)?.milliseconds

    private suspend fun probe(context: Context, server: ServerProfile, target: String, timeout: Int): ProfileTiming? {
        if (!ProtocolSupport.isSupported(server.scheme)) return null
        return try {
            val singBox = SingBoxBridgeConfig.requiresSingBox(server)
            val payload = if (singBox) server.raw else withContext(Dispatchers.IO) {
                VpnDnsSettings.load(context).applyToXray(
                    FragmentationOptions.load(context).apply(XrayConfigBuilder.build(server))
                )
            }
            ProfileLatencyClient.measure(context, payload, singBox, target, timeout)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }
}
