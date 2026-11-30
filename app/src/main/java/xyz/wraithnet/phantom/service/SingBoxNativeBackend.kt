package xyz.wraithnet.phantom.service

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.SystemProxyStatus
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import xyz.wraithnet.phantom.BuildConfig
import xyz.wraithnet.phantom.data.SingBoxBridgeConfig

/**
 * Runs ONLY in :singbox Android process, never in Xray VPN process.
 * Xray still owns the single Android TUN; an authenticated local AEAD bridge forwards TCP/UDP.
 * JNI packages remain isolated at build time to prevent duplicate Dex classes.
 *
 * Never prints raw profiles: the share link includes authentication credentials.
 */
internal class SingBoxNativeBackend(
    private val context: Context,
    postToWorker: (() -> Unit) -> Boolean,
    private val protectSocket: ((Int) -> Boolean)?,
    private val dataDirectory: String,
    private val onTransportFailure: (() -> Unit)? = null,
) {
    constructor(vpn: VpnService, postToWorker: (() -> Unit) -> Boolean,
                onTransportFailure: (() -> Unit)? = null) :
        this(vpn, postToWorker, vpn::protect, "singbox", onTransportFailure)

    @Volatile private var server: CommandServer? = null
    @Volatile private var logOwner: Any? = null
    private var logClient: CommandClient? = null
    val isRunning: Boolean get() = server != null
    private val networkEnvironment = SingBoxNetworkEnvironment(context, postToWorker)
    private var pinnedDnsNetwork: android.net.Network? = null

    companion object {
        private val setupLock = Any()
        @Volatile private var prepared = false

        private fun initialize(context: Context, dataDirectory: String) {
            if (prepared) return
            synchronized(setupLock) {
                if (prepared) return
                val app = context.applicationContext
                val working = app.filesDir.resolve(dataDirectory).apply { mkdirs() }
                val cache = app.cacheDir.resolve(dataDirectory).apply { mkdirs() }
                // The isolated gomobile runtime must have its own Android context.
                sb.Seq.setContext(app)
                Libbox.setup(SetupOptions().apply {
                    basePath = working.absolutePath
                    workingPath = working.absolutePath
                    tempPath = cache.absolutePath
                    // Match the libbox Android client for nested Go/JNI calls (golang/go#68760).
                    fixAndroidStack = BuildConfig.DEBUG ||
                        Build.VERSION.SDK_INT in Build.VERSION_CODES.N..Build.VERSION_CODES.N_MR1 ||
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    debug = false
                    logMaxLines = 200
                    appVersion = BuildConfig.VERSION_CODE.toString()
                    appMarketingVersion = BuildConfig.VERSION_NAME
                })
                prepared = true
            }
        }
    }

    private fun platform(): PlatformInterface {
        val handler = InvocationHandler { _, method, args ->
            when (method.name) {
                // libbox v1.14.4 experimental/libbox/service.go:191-201 always
                // dereferences the result of FindConnectionOwner() if err == nil.
                // Returning null from this Java proxy causes a native Go
                // nil-pointer panic on the FIRST SOCKS5 CONNECT, even though
                // a bare SOCKS5 greeting (older smoke test) succeeds.
                //
                // Xray owns per-app routing. The sing-box bridge deliberately
                // has no OS process-owner lookup. Return an allocated "unknown"
                // owner instead of null (UserId=-1 means unavailable), so Go
                // route/process_cache.go can proceed without a crash.
                "findConnectionOwner" -> ConnectionOwner().apply {
                    userId = -1
                }
                "usePlatformAutoDetectInterfaceControl" -> protectSocket != null
                "autoDetectInterfaceControl" -> {
                    // Outbound QUIC/TLS sockets must bypass the VPN TUN itself.
                    val fd = args?.get(0) as? Int
                        ?: error("libbox: нет файлового дескриптора для защиты")
                    check(protectSocket?.invoke(fd) == true) { "Android не разрешил обход VPN для исходящего сокета" }
                    null
                }
                "startDefaultInterfaceMonitor" -> {
                    networkEnvironment.startDefaultInterfaceMonitor(
                        args?.firstOrNull() as? InterfaceUpdateListener
                            ?: error("libbox: нет слушателя смены сети"))
                    null
                }
                "closeDefaultInterfaceMonitor" -> {
                    (args?.firstOrNull() as? InterfaceUpdateListener)
                        ?.let(networkEnvironment::closeDefaultInterfaceMonitor)
                    null
                }
                "openTun" -> error("sing-box не создаёт второй VPN-интерфейс")
                "getInterfaces" -> networkEnvironment.getInterfaces()
                "underNetworkExtension" -> false
                "includeAllNetworks" -> false
                "usePlatformBridge" -> false
                "usePlatformShell" -> false
                "usePlatformAutoRedirect" -> false
                "localDNSTransport" -> networkEnvironment.localDnsTransport(pinnedDnsNetwork)
                "readWIFIState" -> null
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        }
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java), handler
        ) as PlatformInterface
    }

    private fun callbacks(): CommandServerHandler =
        Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getSystemProxyStatus" -> SystemProxyStatus().apply {
                    available = false
                    enabled = false
                }
                "connectSSHAgent" -> -1
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        } as CommandServerHandler

    /**
     * Subscribe to native events only. CommandLog has no timer/status polling.
     * Native PlatformWriter emits every level even with production `warn`;
     * reject other levels before copying their message across JNI. Debug stays off.
     * Raw messages are classified here and never leave this worker or enter a log.
     */
    private fun startTransportObserver() {
        val callback = onTransportFailure ?: return
        val owner = Any()
        val policy = SingBoxTransportSignalPolicy()
        logOwner = owner
        val handler = Proxy.newProxyInstance(
            CommandClientHandler::class.java.classLoader,
            arrayOf(CommandClientHandler::class.java)
        ) { proxy, method, args ->
            if (method.declaringClass == Any::class.java) return@newProxyInstance when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "PhantomTransportObserver"
                else -> null
            }
            if (logOwner === owner && server != null) {
                when (method.name) {
                    "setDefaultLogLevel" -> {
                        // This is the console level, not a filter on CommandLog.
                        Log.i("PhantomTransport", "observer_ready")
                    }
                    "clearLogs" -> policy.resetHistory()
                    "writeLogs" -> {
                        val batch = args?.firstOrNull() as? LogIterator
                        // SubscribeLog first replays its saved history with Reset=true.
                        // A later reset also must not resurrect an old outage.
                        if (batch != null && policy.beginLiveBatch()) {
                            var remaining = 256
                            while (logOwner === owner && batch.hasNext() && remaining-- > 0) {
                                val entry = batch.next()
                                val level = entry.level
                                val now = SystemClock.elapsedRealtime()
                                if (policy.mayConsume(level, now) && policy.consume(level, entry.message, now)) {
                                    if (logOwner === owner && server != null) {
                                        Log.i("PhantomTransport", "handshake_failure")
                                        callback()
                                    }
                                    break
                                }
                            }
                        }
                    }
                    "disconnected" -> Log.w("PhantomTransport", "observer_disconnected")
                }
            }
            null
        } as CommandClientHandler
        val client = Libbox.newCommandClient(handler, CommandClientOptions().apply {
            addCommand(Libbox.CommandLog)
        })
        logClient = client
        // The service instance and its configured log level must exist before
        // GetDefaultLogLevel in the native client's asynchronous log stream.
        client.connect()
        Log.i("PhantomTransport", "observer_connected")
    }

    private fun stopTransportObserver() {
        // Revoke callbacks before native Disconnect/Close can race a last batch.
        logOwner = null
        val previous = logClient
        logClient = null
        runCatching { previous?.disconnect() }
    }

    fun start(
        raw: String,
        probePassword: String? = null,
        pinned: android.net.Network? = null,
        requestedBridgePort: Int? = null,
        bridgePassword: String? = null,
        resolvedServerIp: String? = null,
    ): Int {
        check(server == null) { "sing-box уже запущен" }
        initialize(context, dataDirectory)
        // Never announce a usable AEAD listener with an empty physical network table.
        val available = networkEnvironment.getInterfaces()
        val hasNext = available.javaClass.methods.first {
            it.name.equals("hasNext", ignoreCase = true)
        }.invoke(available) as Boolean
        check(hasNext) { "Android не обнаружил физическую сеть для TUIC/AnyTLS" }
        // Recovery reclaims the exact bridge port already held by Xray.
        // If it cannot be bound, fail closed instead of changing the route.
        val port = if (requestedBridgePort == null) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        } else {
            require(requestedBridgePort in 1024..65535) { "Неверный порт восстановления sing-box" }
            ServerSocket(requestedBridgePort, 1, InetAddress.getByName("127.0.0.1")).use {
                it.localPort
            }
        }
        pinnedDnsNetwork = pinned
        val config = SingBoxBridgeConfig.fromShareLink(raw, port, probePassword = probePassword,
            autoDetectInterface = protectSocket != null, bridgePassword = bridgePassword,
            resolvedServerIp = resolvedServerIp)
        val current = CommandServer(callbacks(), platform())
        try {
            current.start()
            current.startOrReloadService(config, OverrideOptions())
            server = current
            if (raw.trimStart().startsWith("tuic:", ignoreCase = true)) startTransportObserver()
            return port
        } catch (e: Exception) {
            stopTransportObserver()
            server = null
            runCatching { current.closeService() }
            runCatching { current.close() }
            networkEnvironment.close()
            throw IllegalStateException("Не удалось запустить TUIC/AnyTLS: " +
                (e.message ?: "ошибка ядра"), e)
        }
    }

    fun stop() {
        val current = server ?: return
        stopTransportObserver()
        server = null
        runCatching { current.closeService() }
        runCatching { current.close() }
        networkEnvironment.close()
    }
}

/** Pinned libbox/sing-quic handshake signal, not a generic destination failure. */
internal class SingBoxTransportSignalPolicy {
    private var discardHistory = true
    private var lastSignalAt: Long? = null

    @Synchronized fun resetHistory() { discardHistory = true }
    @Synchronized fun beginLiveBatch(): Boolean {
        if (discardHistory) { discardHistory = false; return false }
        return true
    }

    @Synchronized fun mayConsume(level: Int, now: Long): Boolean =
        !discardHistory && level == ERROR_LEVEL && intervalElapsed(lastSignalAt, now)

    @Synchronized fun consume(level: Int, message: String, now: Long): Boolean {
        if (!mayConsume(level, now) || message.length > 4096 ||
            !message.contains(" using outbound/tuic[proxy]: open connection: ") ||
            message.contains("context canceled") || message.contains("operation was canceled")) return false
        lastSignalAt = now
        return true
    }

    companion object {
        const val ERROR_LEVEL = 2 // sing-box c005f353 log/level.go; warn=3.
        const val MIN_INTERVAL_MS = 60_000L
        fun intervalElapsed(previous: Long?, now: Long): Boolean =
            previous == null || now - previous >= MIN_INTERVAL_MS
    }
}
