package xyz.wraithnet.phantom.service

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import xyz.wraithnet.phantom.data.TrafficBytes
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Session-owned, bounded IPC. No Xray native method is called from the TUN owner. */
internal class XrayBridge(private val context: Context, val alternate: Boolean = false,
                          private val onUnexpectedExit: () -> Unit = {}) {
    private val worker = if (alternate) HandoverXrayWorkerService::class.java else XrayWorkerService::class.java
    private val workerName = context.packageName + if (alternate) ":xray_handover" else ":xray"
    private val session = UUID.randomUUID().toString()
    @Volatile private var peer: Messenger? = null
    @Volatile private var cancelled = false
    @Volatile private var stopping = false
    @Volatile private var waiting: List<CountDownLatch> = emptyList()
    @Volatile var workerPid = -1
        private set
    private var connection: ServiceConnection? = null
    private var bound = false
    private var leased = false

    private fun command(what: Int) = Message.obtain(null, what).apply {
        data = Bundle().apply { putString(XrayWorkerService.SESSION, session) }
    }

    fun physicalXhttpHandover(serial: Long) {
        if (cancelled || stopping || serial <= 0L) return
        // Only a private Messenger for this lease; no external broadcasts or data.
        runCatching {
            peer?.send(command(XrayWorkerService.PHYSICAL_XHTTP_HANDOVER).apply {
                data.putLong(XrayWorkerService.PATH_SERIAL, serial)
            })
        }
    }

    fun cancelStartup() {
        cancelled = true
        waiting.forEach(CountDownLatch::countDown)
        runCatching { peer?.send(command(XrayWorkerService.STOP)) }
    }

    private fun current() { check(!cancelled && !stopping) { "Запуск Xray отменён" } }

    private fun connect(cold: Boolean) {
        check(Looper.myLooper() != Looper.getMainLooper())
        check(connection == null)
        val connected = CountDownLatch(1)
        waiting = listOf(connected)
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (!stopping && !cancelled) peer = Messenger(binder)
                connected.countDown()
            }
            private fun died() {
                peer = null
                connected.countDown()
                waiting.forEach(CountDownLatch::countDown)
                if (!stopping && !cancelled) onUnexpectedExit()
            }
            override fun onServiceDisconnected(name: ComponentName) = died()
            override fun onBindingDied(name: ComponentName) = died()
            override fun onNullBinding(name: ComponentName) = died()
        }
        connection = binding
        try {
            current()
            // A fresh coordinator may inherit an orphan from either slot. During
            // preparation the other slot still carries the user's connection.
            val processNames = if (cold) setOf("${context.packageName}:xray", "${context.packageName}:xray_handover")
                else setOf(workerName)
            for (old in context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
                .filter { it.processName in processNames && it.pid != Process.myPid() }) {
                Process.killProcess(old.pid)
                check(awaitExit(old.pid, 1800L)) { "Предыдущий процесс Xray ещё работает" }
            }
            current()
            check(context.startService(Intent(context, worker)
                .setAction(XrayWorkerService.LEASE).putExtra(XrayWorkerService.SESSION, session)) != null)
            leased = true
            bound = context.bindService(Intent(context, worker), binding,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            check(bound && connected.await(8, TimeUnit.SECONDS)) { "Таймаут запуска процесса Xray" }
            current()
        } catch (error: Exception) {
            runCatching { stop() }
            throw error
        } finally { waiting = emptyList() }
    }

    fun prepare() {
        connect(cold = false)
        val answered = CountDownLatch(1)
        val ready = AtomicBoolean(false)
        waiting = listOf(answered)
        try {
            current()
            val response = Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(message: Message) {
                    if (stopping) return
                    if (message.arg1 > 0 && message.arg1 != Process.myPid()) workerPid = message.arg1
                    ready.set(message.what == XrayWorkerService.PREPARED)
                    answered.countDown()
                }
            })
            requireNotNull(peer).send(command(XrayWorkerService.PREPARE).apply { replyTo = response })
            check(answered.await(5, TimeUnit.SECONDS) && ready.get() && workerPid > 0)
            current()
        } finally { waiting = emptyList() }
    }

    fun start(config: String, tun: ParcelFileDescriptor, testDelayMs: Long = 0,
              autoTags: Set<String> = emptySet()) {
        if (connection == null) connect(cold = true)
        val answered = CountDownLatch(1)
        val ready = AtomicBoolean(false)
        waiting = listOf(answered)
        try {
            current()
            val remote = requireNotNull(peer) { "Процесс Xray недоступен" }
            val response = Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(message: Message) {
                    if (stopping) return
                    if (message.arg1 > 0 && message.arg1 != Process.myPid()) workerPid = message.arg1
                    when (message.what) {
                        XrayWorkerService.STARTED -> { ready.set(true); answered.countDown() }
                        XrayWorkerService.ERROR -> answered.countDown()
                    }
                }
            })
            // Same private read-only/unlinked-file pattern as ProfileLatencyClient.
            val temporary = File.createTempFile("xray-start-", ".json", context.cacheDir)
            val configFd = try {
                temporary.writeText(config)
                ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_ONLY)
            } finally { temporary.delete() }
            configFd.use { source ->
                ParcelFileDescriptor.dup(tun.fileDescriptor).use { duplicate ->
                    remote.send(command(XrayWorkerService.START).apply {
                        data.putParcelable(XrayWorkerService.CONFIG, source)
                        data.putParcelable(XrayWorkerService.TUN, duplicate)
                        data.putLong(XrayWorkerService.TEST_DELAY, testDelayMs)
                        if (autoTags.isNotEmpty())
                            data.putStringArray(XrayWorkerService.AUTO_TAGS, autoTags.toTypedArray())
                        replyTo = response
                    })
                }
            }
            check(answered.await(35, TimeUnit.SECONDS)) { "Таймаут запуска Xray" }
            current()
            check(ready.get() && workerPid > 0 && workerPid != Process.myPid()) { "Не удалось запустить Xray" }
        } catch (error: Exception) {
            runCatching { stop() }
            throw error
        } finally { waiting = emptyList() }
    }

    data class TrafficSample(
        val bytes: TrafficBytes, val transport: String?, val rate: AutomaticRates.Sample? = null,
        val xhttpTx: Boolean = false, val checkResponse: Boolean = false,
    )

    fun traffic(): TrafficSample? {
        val remote = peer ?: return null
        val done = CountDownLatch(1)
        val result = AtomicReference<TrafficSample?>(null)
        val response = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                if (message.what == XrayWorkerService.STATS_RESULT && message.arg1 == workerPid) {
                    val down = message.data.getLong(XrayWorkerService.DOWNLOAD, -1)
                    val up = message.data.getLong(XrayWorkerService.UPLOAD, -1)
                    if (down >= 0 && up >= 0) result.set(TrafficSample(
                        TrafficBytes(down, up), message.data.getString(XrayWorkerService.TRANSPORT),
                        message.data.getString(XrayWorkerService.RATE_TAG)?.let {
                            AutomaticRates.Sample(it, message.data.getLong(XrayWorkerService.RATE_BYTES))
                        }, message.data.getBoolean(XrayWorkerService.XHTTP_TX),
                        message.data.getBoolean(XrayWorkerService.CHECK_RESPONSE)))
                }
                done.countDown()
            }
        })
        return runCatching {
            remote.send(command(XrayWorkerService.STATS).apply { replyTo = response })
            if (done.await(1200, TimeUnit.MILLISECONDS)) result.get() else null
        }.getOrNull()
    }

    fun stop() {
        check(Looper.myLooper() != Looper.getMainLooper())
        stopping = true
        waiting.forEach(CountDownLatch::countDown)
        val previousPid = workerPid
        val remote = peer
        peer = null
        val sent = runCatching { remote?.send(command(XrayWorkerService.STOP)); remote != null }.getOrDefault(false)
        if (leased && (!sent || previousPid <= 0)) runCatching {
            context.startService(Intent(context, worker)
                .setAction(XrayWorkerService.RELEASE).putExtra(XrayWorkerService.SESSION, session))
        }
        leased = false
        if (bound) connection?.let { runCatching { context.unbindService(it) } }
        bound = false
        connection = null
        if (previousPid > 0 && !awaitExit(previousPid, 1200L)) {
            val owned = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
                .any { it.pid == previousPid && it.processName == workerName }
            if (owned) Process.killProcess(previousPid)
            check(awaitExit(previousPid, 1200L)) { "Не удалось завершить старый процесс Xray" }
        }
        workerPid = -1
    }

    private fun alive(pid: Int): Boolean = try { Os.kill(pid, 0); true }
        catch (error: ErrnoException) { error.errno != OsConstants.ESRCH }

    private fun awaitExit(pid: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (alive(pid) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(30)
        return !alive(pid)
    }
}
