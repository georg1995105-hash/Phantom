package xyz.wraithnet.phantom.service

import android.app.Service
import android.content.Intent
import android.os.*
import android.os.Process
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import xyz.wraithnet.phantom.BuildConfig
import xyz.wraithnet.phantom.data.TrafficBytes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The :vpn coordinator owns Android's TUN; this disposable process owns Xray JNI.
 * StopLoop shares a mutex with StartLoop upstream. Terminating this owned process
 * therefore provides a bounded cancellation even when native start/close is stuck.
 * All package processes share the UID excluded by AppRouting from the VPN.
 */
/** Never shares a Go runtime with the outgoing connection. */
class HandoverXrayWorkerService : XrayWorkerService()

open class XrayWorkerService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val statsInFlight = AtomicBoolean(false)
    private val leases = ConcurrentHashMap<String, Int>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var newestPathSerial = 0L
    @Volatile private var owner: String? = null
    @Volatile private var bound = false
    @Volatile private var destroyed = false
    @Volatile private var core: CoreController? = null
    private var transports = XrayTransportCounters(emptyMap())
    // This disposable worker owns one session. Accumulate BEFORE Binder delivery:
    // a late/lost reply must not lose a delta already drained from Xray.
    private var trafficTotal = TrafficBytes()
    private var autoTags = emptySet<String>()
    private var lastStatsAt: Long? = null
    private var tun: ParcelFileDescriptor? = null
    private val orphan = Runnable {
        if (!bound && !destroyed) retire()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = intent?.getStringExtra(SESSION)
        if (session.isNullOrBlank()) { stopSelfResult(startId); return START_NOT_STICKY }
        when (intent?.action) {
            LEASE -> leases[session] = startId
            RELEASE -> {
                release(session)
                if (owner == null && leases.isEmpty()) stopSelfResult(startId)
            }
            else -> stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun submit(action: () -> Unit): Boolean = try {
        if (destroyed) false else { executor.execute(action); true }
    } catch (_: RejectedExecutionException) { false }

    private fun reply(to: Messenger?, what: Int, values: Bundle = Bundle()) {
        runCatching { to?.send(Message.obtain(null, what, Process.myPid(), 0).apply { data = values }) }
    }

    private fun release(session: String) {
        val owns = owner == session || (owner == null && leases.containsKey(session))
        leases.remove(session)
        if (owns) retire()
    }

    private fun retire() {
        destroyed = true
        owner = null
        leases.clear()
        // No native close on Main and no wait behind a native lock. The OS closes
        // this process's duplicate TUN FD and sockets; the coordinator FD survives.
        Process.killProcess(Process.myPid())
    }

    @Suppress("DEPRECATION")
    private val inbox = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            val session = message.data.getString(SESSION).orEmpty()
            val recipient = message.replyTo
            when (message.what) {
                PREPARE -> {
                    // Load JNI and validate assets while the previous TUN is still serving.
                    // No profile, sockets or TUN descriptor are supplied in this phase.
                    if (session.isBlank() || !leases.containsKey(session) || owner != null || destroyed ||
                        !submit {
                            val initialized = runCatching { XrayEnvironment.initialize(this@XrayWorkerService) }
                            reply(recipient, if (initialized.isSuccess) PREPARED else ERROR)
                        }) reply(recipient, ERROR)
                }
                START -> {
                    val config = message.data.getParcelable<ParcelFileDescriptor>(CONFIG)
                    val tunnel = message.data.getParcelable<ParcelFileDescriptor>(TUN)
                    if (session.isBlank() || !leases.containsKey(session) || owner != null ||
                        destroyed || config == null || tunnel == null) {
                        runCatching { config?.close() }; runCatching { tunnel?.close() }
                        reply(recipient, ERROR)
                        return
                    }
                    owner = session
                    autoTags = message.data.getStringArray(AUTO_TAGS)?.toSet().orEmpty()
                    tun = tunnel
                    reply(recipient, STARTING)
                    val testDelay = if (BuildConfig.DEBUG) message.data.getLong(TEST_DELAY).coerceIn(0, 60_000) else 0L
                    if (!submit {
                        try {
                            val json = ParcelFileDescriptor.AutoCloseInputStream(config).bufferedReader().use { reader ->
                                val buffer = CharArray(16 * 1024)
                                val value = StringBuilder()
                                while (true) {
                                    val count = reader.read(buffer)
                                    if (count < 0) break
                                    require(value.length.toLong() + count <= 32L * 1024 * 1024)
                                    value.append(buffer, 0, count)
                                }
                                value.toString()
                            }
                            XrayEnvironment.initialize(this@XrayWorkerService)
                            if (testDelay > 0) Thread.sleep(testDelay)
                            val controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
                                override fun startup() = 0L
                                override fun shutdown() = 0L
                                override fun onEmitStatus(code: Long, message: String) = 0L
                            })
                            transports = XrayTransportCounters.fromConfig(json)
                            core = controller
                            controller.startLoop(json, tunnel.fd)
                            if (!destroyed && owner == session) reply(recipient, STARTED)
                        } catch (_: Exception) {
                            reply(recipient, ERROR)
                            main.postDelayed({ if (owner == session) retire() }, 100L)
                        } catch (_: LinkageError) {
                            reply(recipient, ERROR)
                            main.postDelayed({ if (owner == session) retire() }, 100L)
                        }
                    }) {
                        runCatching { config.close() }; runCatching { tunnel.close() }
                        reply(recipient, ERROR)
                        retire()
                    }
                }
                STOP -> {
                    reply(recipient, STOPPED)
                    if (session.isNotBlank()) release(session)
                }
                PHYSICAL_XHTTP_HANDOVER -> {
                    val serial = message.data.getLong(PATH_SERIAL, -1L)
                    if (session.isNotBlank() && owner == session && !destroyed && serial > newestPathSerial) {
                        newestPathSerial = serial
                        submit {
                            if (owner == session && !destroyed && newestPathSerial == serial) {
                                core?.physicalXHTTPHandover()
                            }
                        }
                    }
                }
                STATS -> {
                    if (owner != session || destroyed || !statsInFlight.compareAndSet(false, true)) {
                        reply(recipient, ERROR)
                    } else if (!submit {
                        try {
                            val report = runCatching { core?.queryAllOutboundTrafficStats() }.getOrNull()
                            val now = SystemClock.elapsedRealtime()
                            val sample = transports.sample(report, now)
                            val delta = sample.delta
                            val previous = lastStatsAt
                            lastStatsAt = if (delta == null) null else now
                            val rate = if (previous != null && report != null && delta != null)
                                AutomaticRates.measure(report, autoTags, delta.download, now - previous) else null
                            val bytes = delta?.let {
                                (trafficTotal + it).also { trafficTotal = it }
                            }
                            reply(recipient, STATS_RESULT, Bundle().apply {
                                if (rate != null) {
                                    putString(RATE_TAG, rate.tag)
                                    putLong(RATE_BYTES, rate.bytesPerSecond)
                                }
                                putLong(DOWNLOAD, bytes?.download ?: -1L)
                                putLong(UPLOAD, bytes?.upload ?: -1L)
                                if (bytes != null && report != null) {
                                    putString(TRANSPORT, transports.stableLabel(report))
                                    putBoolean(CHECK_RESPONSE, sample.checkResponse)
                                    if (delta != null && delta.download == 0L && delta.upload > 0L)
                                        putBoolean(XHTTP_TX, transports.onlyXhttpUpload(report))
                                }
                            })
                        } finally { statsInFlight.set(false) }
                    }) {
                        statsInFlight.set(false)
                        reply(recipient, ERROR)
                    }
                }
            }
        }
    })

    override fun onBind(intent: Intent?): IBinder {
        bound = true
        main.removeCallbacks(orphan)
        return inbox.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        bound = false
        main.postDelayed(orphan, 15_000L)
        return true
    }

    override fun onRebind(intent: Intent?) { bound = true; main.removeCallbacks(orphan) }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
        retire()
    }

    companion object {
        const val LEASE = "xyz.wraithnet.phantom.XRAY_LEASE"
        const val RELEASE = "xyz.wraithnet.phantom.XRAY_RELEASE"
        const val PREPARE = 9
        const val PREPARED = 10
        const val START = 1
        const val STARTING = 2
        const val STARTED = 3
        const val ERROR = 4
        const val STOP = 5
        const val STOPPED = 6
        const val STATS = 7
        const val STATS_RESULT = 8
        const val PHYSICAL_XHTTP_HANDOVER = 11
        const val PATH_SERIAL = "physical_path_serial"
        const val SESSION = "session"
        const val CONFIG = "config_fd"
        const val TUN = "tun_fd"
        const val TEST_DELAY = "test_start_delay"
        const val DOWNLOAD = "download"
        const val UPLOAD = "upload"
        const val TRANSPORT = "transport"
        const val XHTTP_TX = "xhttpTx"
        const val CHECK_RESPONSE = "checkResponse"
        const val AUTO_TAGS = "autoTags"
        const val RATE_TAG = "rateTag"
        const val RATE_BYTES = "rateBytes"
    }
}
