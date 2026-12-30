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

    internal const val SMOOTH_AUTO = "smooth_xhttp_auto"
    fun smoothAutoEnabled(context: Context): Boolean =
        context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            .getBoolean(SMOOTH_AUTO, false)

    internal const val STALL_AUTO = "stall_xhttp_auto"
    fun stallAutoEnabled(context: Context): Boolean =
        context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            .getBoolean(STALL_AUTO, false)

    fun configure(context: Context, seconds: Int, autoTuic: Boolean? = null,
        smoothAuto: Boolean? = null, stallAuto: Boolean? = null) {
        require(seconds in 2..12)
        val preferences = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val changes = mutableMapOf<String, Any>("ping_timeout_seconds" to seconds)
        autoTuic?.let { changes[AUTO_TUIC_PING] = it }
        smoothAuto?.let { changes[SMOOTH_AUTO] = it }
        stallAuto?.let { changes[STALL_AUTO] = it }
        DurablePreferences.write(preferences, changes, "Не удалось сохранить параметры пинга")
    }

    internal suspend fun measureServer(
        context: Context, server: ServerProfile, target: String = "https://www.gstatic.com/generate_204",
    ): ServerPing {
        val (members, hysteria) = withContext(Dispatchers.Default) { udpEntries(server) }
        val elapsed = when {
            members.isNotEmpty() -> firstReply(members) { member ->
                xraySlots.withPermit {
                    checkTraffic(context, member, target, timeoutMs(context).coerceAtLeast(6_000))
                }
            }
            ProtocolSupport.usesNativeLatency(server.scheme) ->
                checkTraffic(context, server, target, timeoutMs(context).coerceAtLeast(6_000))
            else -> measureTcp(context, server)
        }
        return ServerPing(elapsed, hysteria)
    }

    /** Only the primary HY2 pool, without fallback transports or direct routes. */
    internal fun hysteriaEntries(server: ServerProfile): List<ServerProfile> =
        udpEntries(server).let { (members, hy) -> if (hy) members else emptyList() }

    internal fun udpEntries(server: ServerProfile): Pair<List<ServerProfile>, Boolean> {
        if (!server.raw.trimStart().startsWith("{")) {
            val hy = ProtocolSupport.isHysteria(server.scheme)
            val udp = hy || (server.scheme.lowercase() in setOf("vless", "vmess", "trojan") &&
                TcpEndpoint.needsUdpProbe(XrayConfigBuilder.shareOutbound(server)))
            return listOfNotNull(server.takeIf { udp }) to hy
        }
        val root = JSONObject(server.raw)
        val entries = XrayOutboundLabels.configuredEntries(root)
        fun isHy2(entry: JSONObject) = ProtocolSupport.isHysteria(entry.optString("protocol")) ||
            ProtocolSupport.isHysteria(entry.optJSONObject("streamSettings")?.optString("network").orEmpty())
        val first = entries.firstOrNull() ?: return emptyList<ServerProfile>() to false
        val hy = isHy2(first)
        if (!hy && !TcpEndpoint.needsUdpProbe(first)) return emptyList<ServerProfile>() to false
        // Bound native starts even for an untrusted, very large selector. Never
        // detach a required upstream proxy or accept TCP as a QUIC measurement.
        val members = entries.asSequence().filter {
            if (hy) isHy2(it) else TcpEndpoint.needsUdpProbe(it)
        }.filter { entry ->
            !entry.has("proxySettings") &&
                entry.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.optString("dialerProxy").isNullOrBlank()
        }.take(4).map { entry ->
            val isolated = JSONObject().put("outbounds", JSONArray().put(entry))
            root.optJSONObject("dns")?.optJSONObject("hosts")?.let {
                isolated.put("dns", JSONObject().put("hosts", it))
            }
            server.copy(raw = isolated.toString())
        }.toList()
        require(members.isNotEmpty())
        return members to hy
    }

    private suspend fun measureTcp(context: Context, server: ServerProfile): Long? {
        val peers = withContext(Dispatchers.Default) {
            runCatching { TcpEndpoint.listEntries(server) }.getOrDefault(emptyList())
        }
        val timeout = timeoutMs(context)
        return firstReply(peers) { peer -> tcpSlots.withPermit { TcpPing.measure(context, peer, timeout) } }
    }

    private suspend fun <T> firstReply(peers: List<T>, connect: suspend (T) -> Long?): Long? {
        if (peers.size <= 1) return peers.firstOrNull()?.let { connect(it) }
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
