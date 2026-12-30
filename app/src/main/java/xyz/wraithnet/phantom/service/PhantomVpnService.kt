package xyz.wraithnet.phantom.service

import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.LinkProperties
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import xyz.wraithnet.phantom.data.AppRouting
import xyz.wraithnet.phantom.data.LanRouting
import xyz.wraithnet.phantom.data.FragmentationOptions
import xyz.wraithnet.phantom.data.TrafficBytes
import xyz.wraithnet.phantom.data.VpnDnsSettings
import xyz.wraithnet.phantom.data.ConnectivityProbePlan
import xyz.wraithnet.phantom.data.XrayConfigBuilder
import xyz.wraithnet.phantom.data.VpnProfilePreflight
import xyz.wraithnet.phantom.data.ShareLinkCodec
import xyz.wraithnet.phantom.R
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.BuildConfig

/** Both parts commit together under the service mutex; a later outage cannot earn a reset. */
internal fun interruptedHealthyRetryPeriod(attempts: Int, healthySince: Long, endedAt: Long): Pair<Int, Long> =
    SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(attempts, healthySince, endedAt) to 0L

class PhantomVpnService : VpnService() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val settingsReady = CompletableDeferred<Unit>()
    @Volatile private var destroyed = false
    // Intent commands may launch on different IO threads; the latest tap wins.
    private val commandEpoch = AtomicLong(0)
    private val commandIntentLock = Any()
    @Volatile private var pendingExplicitStartEpoch = 0L
    // Only the default UI process owns and writes phantom_preferences.
    @Volatile private var requestStateKnown = false
    @Volatile private var requested = false
    @Volatile private var lastProfile = ""
    @Volatile private var connectedSince = 0L
    private var vpnInterface: ParcelFileDescriptor? = null
    private var blockingInterface: ParcelFileDescriptor? = null

    private fun persist(requested: Boolean? = null, lastProfile: String? = null,
        running: Boolean? = null, status: String? = null, since: Long? = null) {
        if (!runCatching {
                VpnSettingsBridge.persist(this, requested, lastProfile, running, status, since)
            }.getOrDefault(false)) {
            VpnSettingsBridge.record(this, "storage", "Не удалось сохранить состояние VPN через IPC")
        }
    }

    /** TUN with no native reader: included apps and DNS cannot use physical egress. */
    private fun establishBlockingTun(settings: VpnSettingsBridge.Snapshot): ParcelFileDescriptor? {
        val builder = Builder().setSession(getString(R.string.app_name) + " · переключение")
            .setMtu(1400)
            .addAddress("10.111.0.2", 30)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:1111::2", 64)
            .addRoute("::", 0)
            .addDnsServer("10.111.0.1")
        AppRouting.apply(this, builder, settings.routeMode, settings.applications)
        return builder.establish()
    }
    private var controller: XrayBridge? = null
    @Volatile private var startupXray: XrayBridge? = null
    private var xraySession: Any? = null
    private var xrayCrashAttempts = 0
    private var xrayHealthySince = 0L
    private var singBoxBridge: SingBoxBridge? = null
    @Volatile private var startupBridge: SingBoxBridge? = null
    private var singBoxPassword: String? = null
    private var workerHealthySince = 0L
    private var sessionServerName = ""
    private var sessionShortName = ""
    private var singBoxSession: Any? = null
    private var singBoxPinnedPort: Int? = null
    private var singBoxRaw: String? = null
    private var singBoxResolvedServerIp: String? = null
    @Volatile private var endpointFallbackJob: Job? = null
    private val endpointAttempts = linkedSetOf<String>()
    private var endpointQuietLast: String? = null
    private var endpointHealthySince = 0L
    private var lastTransportVerificationAt: Long? = null
    private var singBoxRecoveryJob: Job? = null
    private var singBoxRecoveryAttempts = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionBytes: TrafficBytes? = null
    private var lastTrafficAt = 0L
    private var trafficJob: Job? = null
    private var reportingToUi = false
    private var stall = TrafficStall()
    private val stallRecovery = StallRecovery()
    private val automaticRates = AutomaticRates()
    private var verificationJob: Job? = null
    private var responseCheckJob: Job? = null
    private var verificationSession: Any? = null
    // Store only in memory while this native session is alive; never persist credentials.
    private data class VerificationTarget(
        val config: String,
        val port: Int,
        val password: String,
        val singBoxPort: Int?,
    )
    private var verificationTarget: VerificationTarget? = null
    private var handoverJob: Job? = null
    private val networkChecks = Channel<Unit>(Channel.CONFLATED)
    // One protected retry per observed physical handover, never per failed URL.
    private var handoverRetryRoute: String? = null
    @Volatile private var watchUntil = 0L
    private var handoverProgress: PhysicalHandoverPolicy.Progress? = null
    private var reconcileJob: Job? = null
    private var reconcileAttempts = 0
    private var pendingRaw = ""
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastPhysicalRoute: String? = null

    @Volatile private var running = false
    @Volatile private var state = STATUS_DISCONNECTED
    @Volatile private var lastStatusError = ""
    @Volatile private var revokedByAndroid = false
    @Volatile private var updateStartDeferred = false

    override fun onCreate() {
        super.onCreate()
        liveService = this
        VpnRuntimeBridge.publish(STATUS_DISCONNECTED)
        ioScope.launch {
            try {
                readColdVpnIntent(
                    read = { VpnSettingsBridge.persisted(this@PhantomVpnService, forResume = true) },
                    current = { !destroyed && !revokedByAndroid && commandEpoch.get() == 0L },
                    wait = { delay(it) },
                ).onSuccess {
                    requestStateKnown = true
                    synchronized(commandIntentLock) { if (commandEpoch.get() == 0L) requested = it.requested }
                    if (lastProfile.isBlank()) lastProfile = it.lastProfile
                }.onFailure {
                    VpnSettingsBridge.record(this@PhantomVpnService, "storage", "Не удалось прочитать состояние VPN")
                }
                // A restarted :vpn process cannot inherit a dead native TUN.
                persist(running = false, status = STATUS_DISCONNECTED, since = 0L)
            } finally { settingsReady.complete(Unit) }
        }
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, notification("Phantom"))
        observePhysicalNetworks()
    }

    /**
     * The app's UID is excluded from TUN. Its Android default network is the
     * same route that the core's outbound sockets use.
     */
    // Android can report losing default before the old Network is actually gone.
    // Keep an overlapping path and all TCP sessions; never treat a DNS refresh
    // or a poor ping as a reason to interrupt an application's UDP association.
    private var mobileFlowJob: Job? = null
    private var missingPhysical: Pair<XrayBridge, String>? = null

    @Suppress("DEPRECATION")
    private fun scheduleMobileFlowHandover(oldId: String?, newId: String?) {
        if (oldId == null || newId == null || oldId == newId) return
        val engine = controller ?: return
        // A rejected replacement changes the command epoch but retains this
        // engine. STOP clears requested, and stopLocked cancels the observer.
        val serial = SystemClock.elapsedRealtimeNanos()
        mobileFlowJob?.cancel()
        mobileFlowJob = ioScope.launch {
            val cm = getSystemService(ConnectivityManager::class.java)
            val signals = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (network.toString() == newId) signals.trySend(Unit)
                }
                override fun onLost(network: Network) {
                    if (network.toString() == oldId) signals.trySend(Unit)
                }
            }
            val request = android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            // Passive callback, not requestNetwork: no radio is brought up or kept alive.
            val registered = runCatching { cm.registerNetworkCallback(request, cb) }.isSuccess
            try {
                val deadline = SystemClock.elapsedRealtime() + PhysicalHandoverPolicy.WATCH_MS
                while (isActive && SystemClock.elapsedRealtime() < deadline) {
                    val finished = mutex.withLock {
                        fun current() = isActive && running && requested && !destroyed && !revokedByAndroid &&
                            engine === controller && SystemClock.elapsedRealtime() < deadline
                        if (!current()) return@withLock true
                        val action = PhysicalHandoverPolicy.observeLoss(
                            newId, lastPhysicalRoute, runCatching { physicalRoute() }.getOrNull()
                        ) { runCatching { cm.allNetworks.none { it.toString() == oldId } }.getOrDefault(false) }
                        if (action == PhysicalHandoverPolicy.Loss.NOTIFY && current() &&
                            runCatching { physicalRoute()?.substringBefore('|') }.getOrNull() == newId) {
                            engine.physicalXhttpHandover(serial)
                            true
                        } else action == PhysicalHandoverPolicy.Loss.STALE
                    }
                    if (finished) return@launch
                    withTimeoutOrNull(if (registered) 2_000L else 500L) { signals.receive() }
                }
            } finally {
                if (registered) runCatching { cm.unregisterNetworkCallback(cb) }
                signals.close()
            }
        }
    }

    private fun physicalRoute(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return null
        val capabilities = cm.getNetworkCapabilities(network) ?: return null
        // NET_CAPABILITY_VALIDATED is Android's external Internet test, not
        // proof the requested VPN server is reachable. Requiring it prevented
        // boot recovery on usable but unvalidated/censored mobile networks.
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
        val links = cm.getLinkProperties(network)
        // A DNS/address update may keep Android's Network ID. Re-resolve the
        // configured endpoint on that real path change as well.
        return listOf(network.toString(), links?.interfaceName.orEmpty(),
            links?.dnsServers?.mapNotNull { it.hostAddress }?.sorted().toString(),
            links?.linkAddresses?.map { it.toString() }?.sorted().toString()).joinToString("|")
    }

    private fun scheduleNetworkCheck() {
        networkChecks.trySend(Unit)
    }

    /** Conflate bursts without cancelling a check waiting for the lifecycle mutex. */
    private fun processNetworkChecks() {
        handoverJob = ioScope.launch {
            settingsReady.await()
            for (ignored in networkChecks) {
                delay(PhysicalHandoverPolicy.SETTLE_MS)
                networkChecks.tryReceive()
                val before = lastPhysicalRoute
                val snapshot = runCatching { physicalRoute() }.getOrNull()
                if (before != snapshot && snapshot != null &&
                    !PhysicalHandoverPolicy.changedNetwork(before, snapshot)) {
                    // Coalesce DNS/address churn, but let a new default preempt the wait.
                    withTimeoutOrNull(PhysicalHandoverPolicy.LINK_SETTLE_MS - PhysicalHandoverPolicy.SETTLE_MS) {
                        while (isActive) {
                            networkChecks.receive()
                            val latest = runCatching { physicalRoute() }.getOrNull()
                            if (latest == null || PhysicalHandoverPolicy.changedNetwork(before, latest)) break
                        }
                    }
                }
                mutex.withLock {
                    if (revokedByAndroid || destroyed ||
                        (pendingExplicitStartEpoch != 0L && pendingExplicitStartEpoch == commandEpoch.get())) return@withLock
                    val route = runCatching { physicalRoute() }.getOrNull()
                    if (route != lastPhysicalRoute) {
                        responseCheckJob?.cancel()
                        automaticRates.clear()
                        stallRecovery.cancel()
                        stall = TrafficStall()
                    }
                    when (PhysicalHandoverPolicy.decide(
                        requested = requested,
                        running = running,
                        currentRoute = route,
                        previousRoute = lastPhysicalRoute,
                    )) {
                        PhysicalHandoverPolicy.Decision.IGNORE -> {
                            if (requested && state == STATUS_DEGRADED && route != null &&
                                verificationJob?.isActive != true)
                                scheduleReconciliation()
                        }
                        PhysicalHandoverPolicy.Decision.NETWORK_LOST -> {
                            // Keep the bounded observer if this same destination comes back.
                            controller?.let { active -> lastPhysicalRoute?.substringBefore('|')?.let { missingPhysical = active to it } }
                            // Fail closed: retain TUN while the physical route is unavailable.
                            interruptHealthyPeriod(SystemClock.elapsedRealtime())
                            lastPhysicalRoute = null
                            handoverRetryRoute = null
                            reconcileJob?.cancel()
                            reconcileJob = null
                            endpointFallbackJob?.cancel()
                            verificationSession = null
                            verificationJob?.cancel()
                            setState(STATUS_DEGRADED, "Нет физического подключения к сети")
                            updateNotification("VPN · ожидание сети")
                        }
                        PhysicalHandoverPolicy.Decision.PRESERVE_TUN -> {
                            val oldNetworkId = lastPhysicalRoute?.substringBefore('|')
                                ?: missingPhysical?.takeIf { it.first === controller }?.second
                            missingPhysical = null
                            scheduleMobileFlowHandover(oldNetworkId, route?.substringBefore('|'))
                            interruptHealthyPeriod(SystemClock.elapsedRealtime())
                            val fast = PhysicalHandoverPolicy.changedNetwork(lastPhysicalRoute, route)
                            lastPhysicalRoute = route
                            handoverRetryRoute = route
                            // Link/DNS churn can also schedule a protected reload.
                            handoverProgress = PhysicalHandoverPolicy.Progress()
                            watchTransition(newRoute = true)
                            endpointFallbackJob?.cancel()
                            endpointFallbackJob = null
                            endpointAttempts.clear()
                            endpointQuietLast = null
                            endpointHealthySince = 0L
                            reconcileAttempts = 0
                            reconcileJob?.cancel()
                            reconcileJob = null
                            // The old HTTPS result cannot prove the new network's egress.
                            setState(STATUS_DEGRADED)
                            updateNotification("VPN · проверка после смены сети")
                            if (singBoxPinnedPort != null && singBoxSession == null) {
                                scheduleSingBoxRecovery()
                            } else {
                                verifyCurrentTunnel(handover = fast)
                            }
                        }
                        PhysicalHandoverPolicy.Decision.BOOTSTRAP -> {
                            if (route == lastPhysicalRoute || xrayCrashAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS)
                                scheduleReconciliation()
                            else {
                                reconcileAttempts = 0
                                val profile = pendingRaw.ifBlank { lastProfile }
                                if (profile.isNotBlank()) restartLocked(profile, commandEpoch.get())
                            }
                        }
                    }
                }
            }
        }
    }

    // Called with the lifecycle mutex. Wake the existing background sampler
    // once, then return to the idle interval without adding a timer or wake lock.
    private fun watchTransition(newRoute: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!newRoute && now < watchUntil) return
        watchUntil = now + PhysicalHandoverPolicy.WATCH_MS
        if (newRoute || !reportingToUi) startTrafficReports(reportingToUi, immediate = true)
    }

    private fun observePhysicalNetworks() {
        processNetworkChecks()
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var validatedWifi: Network? = null

            override fun onAvailable(network: Network) = scheduleNetworkCheck()
            override fun onLost(network: Network) {
                if (network == validatedWifi) validatedWifi = null
                scheduleNetworkCheck()
            }
            override fun onLosing(network: Network, maxMsToLive: Int) = watchWeakLink(network)
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val validated = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (validatedWifi == network && !validated) watchWeakLink(network)
                validatedWifi = if (validated) network else null
                scheduleNetworkCheck()
            }

            // Loss of Android validation is a hint, never permission to switch or restart.
            private fun watchWeakLink(network: Network) {
                ioScope.launch {
                    mutex.withLock {
                        if (running && requested && !destroyed && !revokedByAndroid &&
                            cm.activeNetwork == network) watchTransition()
                    }
                }
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                scheduleNetworkCheck()
        }
        ioScope.launch(Dispatchers.Main.immediate) {
            observeDefaultNetwork(
                register = {
                    cm.registerDefaultNetworkCallback(callback)
                    networkCallback = callback
                },
                current = { isActive && !destroyed && !revokedByAndroid },
                signal = { if (requested) scheduleNetworkCheck() },
                unavailable = {
                    ioScope.launch {
                        VpnSettingsBridge.record(this@PhantomVpnService, "transport",
                            "Android не зарегистрировал наблюдение за сетью. Включена периодическая проверка.")
                    }
                },
                wait = { delay(it) },
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = if (intent?.action == ACTION_TILE_TOGGLE) {
            if (QuickTileCommandPolicy.shouldStop(requested, commandEpoch.get() != 0L,
                    running || blockingInterface != null || isTunnelActive(state), state == STATUS_STARTING,
                    failed = state == STATUS_ERROR, startPending = pendingExplicitStartEpoch != 0L))
                ACTION_STOP else ACTION_START_FROM_TILE
        } else intent?.action
        when (action) {
            ACTION_STOP -> {
                val epoch = synchronized(commandIntentLock) {
                    requestStateKnown = true
                    requested = false
                    pendingExplicitStartEpoch = 0L
                    commandEpoch.incrementAndGet()
                }
                startupBridge?.cancelStartup()
                startupXray?.cancelStartup()
                endpointFallbackJob?.cancel()
                // The network observer stays alive for future explicit STARTs.
                ioScope.launch {
                    settingsReady.await()
                    mutex.withLock {
                        if (epoch != commandEpoch.get()) return@withLock
                        persist(requested = false)
                        pendingRaw = ""
                        lastProfile = ""
                        stopLocked()
                    }
                    if (epoch == commandEpoch.get() &&
                        !requested
                    ) stopSelfResult(startId)
                }
            }
            ACTION_QUERY -> sendStatus(state)
            ACTION_RELOAD, ACTION_APPLY_LAN -> {
                // A delayed settings tap must never reconnect after an explicit STOP.
                if (!requested) {
                    // An in-flight STOP may already be retiring the core. Wait for its
                    // mutex rather than leaving this newer startId owning an idle service.
                    ioScope.launch {
                        mutex.withLock {
                            if (!requested) stopSelfResult(startId)
                        }
                    }
                    return START_NOT_STICKY
                }
                // A delayed settings event must not supersede a user-selected profile while
                // its snapshot is still loading. That START reads the latest settings itself.
                val pending = pendingExplicitStartEpoch
                if (pending != 0L && pending == commandEpoch.get()) {
                    ioScope.launch {
                        mutex.withLock {
                            // If START had already read settings, apply the change to its result.
                            // Otherwise the pending START itself will read the current options.
                            if (pending == commandEpoch.get() && pendingExplicitStartEpoch == 0L &&
                                requested && running) restartLocked(lastProfile, pending)
                        }
                    }
                    return START_STICKY
                }
                val epoch = commandEpoch.incrementAndGet()
                startupBridge?.cancelStartup()
                startupXray?.cancelStartup()
                endpointFallbackJob?.cancel()
                ioScope.launch { settingsReady.await(); mutex.withLock {
                    if (epoch == commandEpoch.get() && requested) {
                        discardSupersededWait()
                        reconcileAttempts = 0
                        xrayCrashAttempts = 0
                        restartLocked(pendingRaw.ifBlank { lastProfile }, epoch)
                    }
                } }
            }
            ACTION_START, ACTION_START_FROM_TILE -> {
                val fromTile = action == ACTION_START_FROM_TILE
                val reference = intent?.getStringExtra(EXTRA_PROFILE_REF)
                // Legacy small commands are accepted for existing internal callers/tests.
                val legacy = intent?.getStringExtra(EXTRA_PROFILE).orEmpty()
                val testDelayMs = if (BuildConfig.DEBUG) (intent?.getLongExtra(EXTRA_TEST_XRAY_START_DELAY_MS, 0L) ?: 0L)
                    .coerceIn(0L, 60_000L) else 0L
                val epoch = synchronized(commandIntentLock) {
                    requestStateKnown = true
                    requested = true
                    commandEpoch.incrementAndGet().also { pendingExplicitStartEpoch = it }
                }
                startupBridge?.cancelStartup()
                startupXray?.cancelStartup()
                endpointFallbackJob?.cancel()
                ioScope.launch {
                    settingsReady.await()
                    val profile = runCatching {
                        if (fromTile) {
                            check(VpnService.prepare(this@PhantomVpnService) == null) { "Разрешите VPN в Phantom" }
                            VpnSettingsBridge.selectedTileProfile(this@PhantomVpnService)
                        } else if (reference != null) VpnProfileSnapshotStore.read(this@PhantomVpnService, reference) else legacy
                    }
                    mutex.withLock {
                        if (epoch != commandEpoch.get() || destroyed) return@withLock
                        try {
                            discardSupersededWait()
                            if (fromTile && profile.getOrNull().isNullOrBlank()) {
                                if (running || blockingInterface != null)
                                    rejectLiveReplacement("Профиль быстрого доступа недоступен")
                                else {
                                    requested = false
                                    persist(requested = false)
                                    setState(STATUS_ERROR, "Откройте Phantom и выберите профиль VPN")
                                    stopSelfResult(startId)
                                }
                                return@withLock
                            }
                            if (profile.isFailure) {
                                if (running || blockingInterface != null)
                                    rejectLiveReplacement("Сохранённый профиль VPN недоступен")
                                else {
                                    requested = false
                                    persist(requested = false)
                                    setState(STATUS_ERROR, "Не удалось прочитать сохранённый профиль VPN")
                                    stopSelfResult(startId)
                                }
                                return@withLock
                            }
                            persist(requested = true)
                            startLocked(profile.getOrThrow().orEmpty(), epoch, testDelayMs)
                        } finally {
                            synchronized(commandIntentLock) {
                                if (pendingExplicitStartEpoch == epoch) pendingExplicitStartEpoch = 0L
                            }
                        }
                    }
                }
            }
            ACTION_UPDATE_RESUME -> {
                // settingsReady re-resolves the encrypted snapshot against the
                // live subscription. A newer manual command always wins.
                ioScope.launch {
                    settingsReady.await()
                    mutex.withLock {
                        if (destroyed || running || revokedByAndroid) return@withLock
                        if (!requested) {
                            stopSelfResult(startId)
                            return@withLock
                        }
                        if (commandEpoch.get() != 0L) return@withLock
                        if (lastProfile.isBlank() || !VpnBootPolicy.authorized(this@PhantomVpnService)) {
                            // Stop callbacks now. A lingering Android network while consent
                            // is still valid must not look like the user's disconnect.
                            updateStartDeferred = lastProfile.isNotBlank() && runCatching {
                                VpnService.prepare(this@PhantomVpnService) == null
                            }.getOrDefault(false)
                            requested = false
                            if (!updateStartDeferred) persist(requested = false)
                            VpnSettingsBridge.record(this@PhantomVpnService, "error",
                                "Не удалось восстановить профиль или разрешение VPN после обновления")
                            stopSelfResult(startId)
                            return@withLock
                        }
                        setState(STATUS_STARTING)
                        updateNotification("Восстановление VPN после обновления")
                        scheduleNetworkCheck()
                    }
                }
            }
            ACTION_BOOT_START -> {
                val epoch = commandEpoch.get()
                ioScope.launch {
                    settingsReady.await()
                    mutex.withLock {
                        if (epoch != commandEpoch.get() || destroyed) return@withLock
                        if (lastProfile.isNotBlank() && VpnService.prepare(this@PhantomVpnService) == null) {
                            requested = true
                            persist(requested = true)
                            setState(STATUS_STARTING)
                            updateNotification("Ожидание сети после включения телефона")
                            scheduleNetworkCheck()
                        } else stopSelfResult(startId)
                    }
                }
            }
            else -> {
                val epoch = commandEpoch.get()
                val systemStart = intent?.action == SERVICE_INTERFACE
                val alwaysOn = Build.VERSION.SDK_INT >= 29 && isAlwaysOn
                ioScope.launch {
                    settingsReady.await()
                    mutex.withLock {
                        if (epoch != commandEpoch.get() || destroyed) return@withLock
                        if (lastProfile.isNotBlank() && (alwaysOn || systemStart || requested) &&
                            VpnService.prepare(this@PhantomVpnService) == null) {
                            requested = true
                            persist(requested = true)
                            scheduleNetworkCheck()
                        } else stopSelfResult(startId)
                    }
                }
            }
        }
        return if (action == ACTION_STOP) START_NOT_STICKY else START_STICKY
    }

    /** Only explicit START may install a new snapshot without rechecking the live collection. */
    private fun restartLocked(raw: String, command: Long, stalled: Boolean = false,
        expectedRoute: String? = null) {
        fun current() = requested && !destroyed && !revokedByAndroid && command == commandEpoch.get()
        if (!current() || raw.isBlank()) return
        val verified = runCatching { VpnSettingsBridge.forRetry(this, raw, stalled) }
        if (!current()) return
        val profile = verified.getOrNull()
        if (profile != null) {
            startLocked(profile, command, expectedRoute = expectedRoute)
            return
        }
        val reason = if (verified.isFailure) "Не удалось проверить сохранённый профиль VPN"
            else "Профиль удалён или изменился. Выберите сервер заново"
        if (running) rejectLiveReplacement(reason)
        else {
            // Preserve a protective TUN. Never start the previous owner or silently drop protection.
            setState(if (blockingInterface == null) STATUS_ERROR else STATUS_DEGRADED, reason)
            updateNotification(reason)
            if (verified.isFailure) scheduleReconciliation()
        }
    }

    private fun startLocked(raw: String, command: Long? = null, testDelayMs: Long = 0L,
        expectedRoute: String? = null) {
        fun commandCurrent() = !destroyed && !revokedByAndroid &&
            (command == null || command == commandEpoch.get())
        if (!commandCurrent()) return
        // Resolve cross-process settings BEFORE touching an existing live tunnel.
        // A dead UI/settings process must not turn a working VPN into an outage.
        val settings = try {
            VpnSettingsBridge.read(this)
        } catch (_: Exception) {
            if (!commandCurrent()) return
            if (running) rejectLiveReplacement("Новые настройки VPN не получены")
            else if (blockingInterface != null) {
                // A current explicit START has already resolved this profile snapshot.
                synchronized(commandIntentLock) {
                    if (commandCurrent() && pendingExplicitStartEpoch != 0L &&
                        pendingExplicitStartEpoch == command && raw.isNotBlank()) {
                        pendingRaw = raw
                        reconcileAttempts = 0
                        xrayCrashAttempts = 0
                    }
                }
                if (!commandCurrent()) return
                setState(STATUS_DEGRADED, "Трафик заблокирован: настройки VPN недоступны")
                scheduleReconciliation(epoch = command ?: commandEpoch.get())
            } else {
                requested = false
                persist(requested = false)
                setState(STATUS_ERROR, "Не удалось получить настройки VPN")
            }
            return
        }
        if (!commandCurrent()) return
        // A malformed replacement profile must NEVER tear down a healthy tunnel.
        // Validate the entire Java-side adapter before stopping the old Xray/TUN.
        val (prepared, tunBuilder) = try {
            val rates = if (settings.smoothAuto && raw == lastProfile && pendingExplicitStartEpoch == 0L &&
                lastPhysicalRoute != null && runCatching { physicalRoute() }.getOrNull() == lastPhysicalRoute)
                automaticRates.estimates(SystemClock.elapsedRealtime()) else emptyMap()
            val profile = VpnProfilePreflight.prepare(raw, settings.dns, settings.fragmentation, settings.smoothAuto, rates)
            // Builder configuration does not establish an interface. Resolve
            // per-app policy now, including removed/empty allowlists, before
            // stopping the old VPN. Never turn an invalid setting into an outage.
            val builder = Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(1400)
                .addAddress("10.111.0.2", 30)
                .addAddress("fd00:1111::2", 64)
            // The user's explicit LAN exception never overrides Android lockdown.
            // On API 26–28 Android itself enforces its system block.
            val allowLan = settings.allowLan &&
                !(Build.VERSION.SDK_INT >= 29 && isLockdownEnabled)
            // DNS has already passed profile preflight and is a numeric address.
            // Keep configured DNS and the VPN's internal ranges inside the TUN.
            LanRouting.routes(allowLan, settings.dns.addresses().map {
                InetAddress.getByName(it)
            }).forEach { builder.addRoute(it.address, it.prefixLength) }
            AppRouting.apply(this, builder, settings.routeMode, settings.applications)
            profile.systemDns.forEach { builder.addDnsServer(it) }
            profile to builder
        } catch (e: Exception) {
            if (!commandCurrent()) return
            val reason = e.message ?: "Некорректный профиль VPN"
            if (running) {
                rejectLiveReplacement(reason)
            } else if (blockingInterface != null) {
                setState(STATUS_DEGRADED, "Трафик заблокирован: " + reason)
                // A rejected explicit START has not committed a new pendingRaw.
                if (command != null && pendingExplicitStartEpoch == command) scheduleReconciliation()
            } else {
                requested = false
                persist(requested = false)
                setState(STATUS_ERROR, reason)
            }
            return
        }
        // STOP/revoke/new START can arrive during settings IPC or preflight.
        // Do not tear down the existing TUN for a superseded command.
        if (!commandCurrent()) return
        val xrayOwner = Any()
        val previous = controller
        val warmSwitch = command != null && previous != null && vpnInterface != null &&
            !prepared.usesSingBox && singBoxBridge == null && running
        val active = XrayBridge(this, alternate = warmSwitch && previous?.alternate == false) {
            onXrayUnexpectedExit(xrayOwner)
        }
        if (warmSwitch) {
            startupXray = active
            try {
                if (!commandCurrent()) { active.stop(); return }
                active.prepare()
            } catch (_: Exception) {
                runCatching { active.stop() }
                if (commandCurrent()) rejectLiveReplacement("Не удалось подготовить новый процесс VPN")
                return
            } finally { if (startupXray === active) startupXray = null }
            if (!commandCurrent()) { runCatching { active.stop() }; return }
        }
        // A newer default can arrive during settings IPC or worker preparation.
        // Leave the live TUN alone until the latest path has been checked.
        val stale = expectedRoute != null && runCatching { physicalRoute() }.getOrNull() != expectedRoute
        if (stale || !commandCurrent()) {
            if (warmSwitch) runCatching { active.stop() }
            if (commandCurrent()) scheduleNetworkCheck()
            return
        }
        // Android establishes the replacement route atomically. Install an
        // unserved catch-all TUN while the old VPN is still alive; only then
        // retire the old native core. No intermediate physical-network window.
        if (vpnInterface != null) {
            val blocker = runCatching { establishBlockingTun(settings) }.getOrNull()
            if (blocker == null) {
                if (warmSwitch) runCatching { active.stop() }
                rejectLiveReplacement("Не удалось защитить трафик при смене сервера")
                return
            }
            runCatching { blockingInterface?.close() }
            blockingInterface = blocker
            // Publish the protected state BEFORE retiring the old core. A
            // concurrent OTA worker must never observe an idle gap here.
            VpnRuntimeBridge.publish(STATUS_DEGRADED, 0L,
                "Переключение VPN: трафик заблокирован", blocking = true)
        }
        // Only a replacement accepted by preflight owns a fresh retry budget.
        // Rejected START must not revive the exhausted previous profile.
        if (command != null && pendingExplicitStartEpoch == command) {
            reconcileAttempts = 0
            xrayCrashAttempts = 0
        }
        pendingRaw = raw
        handoverRetryRoute = null
        lastPhysicalRoute = runCatching { physicalRoute() }.getOrNull()
        val previousClosed = stopLocked(false, preserveBlocking = true)
        // From here the common failure/stop path owns the prepared worker too.
        xraySession = xrayOwner
        controller = active
        sessionServerName = VpnServerLabel.fromRaw(raw)
        sessionShortName = VpnServerLabel.short(sessionServerName)
        // A protected handover is pending, not a connection failure.
        if (blockingInterface != null) setState(STATUS_DEGRADED)
        else setState(STATUS_STARTING)
        updateNotification(if (blockingInterface != null) "VPN · переключение" else "VPN · подключение")
        try {
            check(commandCurrent()) { "Подключение отменено" }
            check(previousClosed) {
                "Предыдущее ядро VPN не завершилось. Подключение остановлено во избежание сбоя"
            }
            val dns = settings.dns
            var singBoxPort: Int? = null
            val baseConfig = if (prepared.usesSingBox) {
                // sing-box handles the native TUIC/AnyTLS transport, while Xray
                // keeps Android TUN and all existing per-app VPN routing.
                val session = Any()
                singBoxSession = session
                val engine = SingBoxBridge(this,
                    onTransportFailure = { onSingBoxTransportFailure(session) }) {
                    onSingBoxUnexpectedExit(session)
                }
                singBoxBridge = engine
                // Validate only local AEAD readiness before Android TUN exists.
                // The first outbound TUIC/AnyTLS dial must happen after the VPN
                // interface and native Xray routing are established.
                startupBridge = engine
                val socksPort = try {
                    if (!commandCurrent()) engine.cancelStartup()
                    engine.start(raw)
                } finally { if (startupBridge === engine) startupBridge = null }
                check(commandCurrent()) { "Подключение отменено" }
                singBoxPort = socksPort
                singBoxPassword = engine.bridgePassword
                XrayConfigBuilder.buildEncryptedBridge(socksPort, engine.bridgePassword)
            } else {
                checkNotNull(prepared.xrayConfig)
            }
            val config = if (prepared.usesSingBox)
                dns.applyToXray(settings.fragmentation.apply(baseConfig)) else baseConfig
            val tun = tunBuilder.establish() ?: error("Android не создал VPN-интерфейс")
            vpnInterface = tun

            check(commandCurrent()) { "Подключение отменено" }
            // Verification and subscription refresh use separate authenticated
            // inbounds. Both are fail-closed to direct payloads; the subscription
            // scope can pass provider direct exceptions through the actual proxy.
            val (subscriptionProxyPort, egressPort) = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { first ->
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { second -> first.localPort to second.localPort }
            }
            val password = UUID.randomUUID().toString()
            val runningConfig = XrayConfigBuilder.withProxyEgressCheck(config, egressPort, password, subscriptionProxyPort)
            check(commandCurrent()) { "Подключение отменено" }
            startupXray = active
            try {
                if (!commandCurrent()) active.cancelStartup()
                active.start(runningConfig, tun, testDelayMs, prepared.autoTags)
            } finally { if (startupXray === active) startupXray = null }

            // HTTPS verification must not hold the VPN lifecycle mutex. The
            // TUN and native core are already installed; verification below
            // runs in a cancellable background session after startup returns.
            check(!revokedByAndroid && !destroyed) { "Android закрыл сеанс VPN" }
            check(command == null || command == commandEpoch.get()) {
                "Подключение заменено новым действием"
            }
            stall = TrafficStall()
            sessionBytes = null
            lastTrafficAt = SystemClock.elapsedRealtime()
            running = true
            singBoxRaw = if (singBoxPort != null) raw else null
            singBoxPinnedPort = singBoxPort
            singBoxRecoveryAttempts = 0
            ActiveVpnSubscriptionProxy.publish(subscriptionProxyPort, password, raw, egressPort)
            lastProfile = raw
            connectedSince = SystemClock.elapsedRealtime()
            persist(lastProfile = raw, running = true, since = connectedSince)
            configureWakeLock(settings.keepActive)
            // Keep the snapshot taken before startup: a network change during
            // native startup must still be observed after the mutex is released.
            scheduleNetworkCheck()
            setState(STATUS_DEGRADED)
            updateNotification("VPN · проверка соединения")
            startTrafficReports(settings.uiVisible)
            verificationTarget = VerificationTarget(
                runningConfig, egressPort, password, singBoxPort)
            verifyCurrentTunnel(handover = expectedRoute != null)
            runCatching { blockingInterface?.close() }
            blockingInterface = null
            VpnRuntimeBridge.publish(state, connectedSince, lastStatusError,
                serverName = sessionServerName, shortServerName = sessionShortName)
        } catch (e: Exception) {
            if (!revokedByAndroid && !destroyed && requested && vpnInterface != null) {
                // A native failure after the new establish() deactivates the
                // prior blocker. Re-establish one BEFORE closing the new TUN.
                val fresh = runCatching { establishBlockingTun(settings) }.getOrNull()
                runCatching { blockingInterface?.close() }
                if (fresh != null) blockingInterface = fresh
                else {
                    // Android refused a new interface: retain the already
                    // established (but unserved) one as a capturing blocker.
                    blockingInterface = vpnInterface
                    vpnInterface = null
                }
            }
            val protected = blockingInterface != null && !revokedByAndroid
            stopLocked(false, preserveBlocking = protected)
            if (!commandCurrent()) return
            if (revokedByAndroid) setState(STATUS_DISCONNECTED)
            else if (protected) setState(STATUS_DEGRADED,
                "Подключение не удалось; трафик заблокирован: " +
                    (e.message ?: "Ошибка транспорта"))
            else setState(STATUS_ERROR, e.message ?: "Не удалось подключиться")
            updateNotification(if (protected) "VPN · трафик заблокирован" else "Ошибка подключения")
            scheduleReconciliation()
        }
    }



    /** A timer from an older command cannot run, but can occupy the retry
     * slot until its delay expires. Never charge a cancelled native attempt. */
    private fun discardSupersededWait() {
        val wait = reconcileJob ?: return
        reconcileJob = null
        wait.cancel()
        if (!running) reconcileAttempts = (reconcileAttempts - 1).coerceAtLeast(0)
    }

    /** Called under the lifecycle mutex after a rejected START/RELOAD. */
    private fun rejectLiveReplacement(reason: String) {
        sendStatus(state, reason)
        if (!running) {
            if (blockingInterface != null) scheduleReconciliation()
            return
        }
        // The default callback may have arrived while START was pending.
        scheduleNetworkCheck()
        // Both settings IPC failure and profile rejection advance commandEpoch.
        // Re-arm work for the original session; never restart Xray or Android TUN.
        if (singBoxPinnedPort != null && singBoxSession == null) {
            singBoxRecoveryJob?.cancel()
            singBoxRecoveryJob = null
            scheduleSingBoxRecovery()
        } else if (state == STATUS_DEGRADED &&
            runCatching { physicalRoute() }.getOrNull() != null) {
            verifyCurrentTunnel()
        }
    }

    /** A crashed Xray loses only its FD duplicate; retain the coordinator's TUN as a blocker. */
    private fun onXrayUnexpectedExit(owner: Any) {
        val failedAt = SystemClock.elapsedRealtime()
        ioScope.launch {
            mutex.withLock {
                if (destroyed || revokedByAndroid || xraySession !== owner) return@withLock
                reconcileAttempts = 0
                xrayCrashAttempts = SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(
                    xrayCrashAttempts, xrayHealthySince, failedAt) + 1
                xrayHealthySince = 0L
                interruptHealthyPeriod(failedAt)
                vpnInterface?.let { tun ->
                    runCatching { blockingInterface?.close() }
                    blockingInterface = tun
                    vpnInterface = null
                }
                // Retire both workers under the same lock. A late sing-box
                // death must not cancel the full Xray recovery or reset its budget.
                val reason = "Xray завершился; трафик заблокирован"
                VpnRuntimeBridge.publish(STATUS_DEGRADED, 0L, reason, blocking = blockingInterface != null)
                if (!stopLocked(report = false, preserveBlocking = true))
                    xrayCrashAttempts = SingBoxRecoveryPolicy.MAX_ATTEMPTS
                if (destroyed || revokedByAndroid || !requested) return@withLock
                setState(STATUS_DEGRADED, reason)
                updateNotification("VPN · восстановление")
                scheduleReconciliation()
            }
        }
    }

    /**
     * Only the current worker may signal its death. Keep the existing Xray
     * TUN and revoke stale HTTPS proof before attempting recovery.
     */
    private fun onSingBoxUnexpectedExit(session: Any) {
        val failedAt = SystemClock.elapsedRealtime()
        ioScope.launch {
            mutex.withLock {
                if (singBoxSession !== session) return@withLock
                interruptHealthyPeriod(failedAt)
                endpointFallbackJob?.cancel()
                reconcileJob?.cancel()
                reconcileJob = null
                reconcileAttempts = 0
                singBoxSession = null
                val oldBridge = singBoxBridge
                singBoxBridge = null
                val retired = runCatching { oldBridge?.stop() }.isSuccess
                if (running && controller != null && vpnInterface != null && !revokedByAndroid) {
                    verificationSession = null
                    verificationJob?.cancel()
                    setState(STATUS_DEGRADED, "Процесс sing-box завершился")
                    updateNotification("VPN · восстановление транспорта")
                    if (retired) scheduleSingBoxRecovery()
                    else {
                        singBoxRecoveryAttempts = SingBoxRecoveryPolicy.MAX_ATTEMPTS
                        releaseRuntimeResources()
                        setState(STATUS_DEGRADED,
                            "Старый sing-box не завершён; требуется ручное переподключение")
                    }
                } else if (!revokedByAndroid) {
                    val protected = blockingInterface != null
                    stopLocked(false, preserveBlocking = protected)
                    if (protected) setState(STATUS_DEGRADED,
                        "Трафик заблокирован: процесс sing-box завершился при запуске")
                    else setState(STATUS_ERROR, "Процесс sing-box завершился при запуске")
                    updateNotification(if (protected) "VPN · трафик заблокирован"
                        else "Ошибка движка VPN")
                }
            }
        }
    }

    /** A native handshake failure is a hint to verify this live exit, never a restart command. */
    private fun onSingBoxTransportFailure(owner: Any) {
        // Capture the epoch at delivery, not at worker creation: a rejected
        // replacement may advance commandEpoch while the same worker stays live.
        val epoch = commandEpoch.get()
        val receivedAt = SystemClock.elapsedRealtime()
        ioScope.launch {
            mutex.withLock {
                val now = SystemClock.elapsedRealtime()
                if (destroyed || revokedByAndroid || !requested || !running ||
                    singBoxSession !== owner || epoch != commandEpoch.get() ||
                    state != STATUS_CONNECTED || controller == null || vpnInterface == null ||
                    verificationJob?.isActive == true || endpointFallbackJob?.isActive == true ||
                    !SingBoxTransportSignalPolicy.intervalElapsed(lastTransportVerificationAt, now)) return@withLock
                lastTransportVerificationAt = now
                android.util.Log.i("PhantomTransport", "verify_transport_signal")
                // A death while the asynchronous probe is pending must not
                // count that unconfirmed interval toward a healthy reset.
                interruptHealthyPeriod(receivedAt)
                // One alternate may have recovered after an earlier failed
                // attempt. Reuse the bounded quiet-candidate path without
                // refilling the fast endpoint burst or any native crash budget.
                verifyCurrentTunnel(quietEndpointCheck = true)
            }
        }
    }

    /** Call under the VPN lifecycle mutex only. */
    private fun scheduleSingBoxRecovery() {
        singBoxRecoveryAttempts = SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(
            singBoxRecoveryAttempts, workerHealthySince, SystemClock.elapsedRealtime())
        workerHealthySince = 0L
        if (singBoxRecoveryJob?.isActive == true) return
        if (singBoxRecoveryAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS) {
            releaseRuntimeResources()
            setState(STATUS_DEGRADED,
                "Автоматическое восстановление остановлено после трёх попыток. Нажмите «Повторить» в уведомлении VPN.")
            updateNotification("VPN · требуется повторное подключение")
            return
        }
        if (singBoxRaw.isNullOrBlank() || singBoxPinnedPort == null ||
            runCatching { physicalRoute() }.getOrNull() == null) return
        val epoch = commandEpoch.get()
        singBoxRecoveryJob = ioScope.launch { recoverSingBox(epoch) }
    }

    private fun canRecoverSingBox(epoch: Long): Boolean = SingBoxRecoveryPolicy.canAttempt(
        running = running,
        requested = requested,
        revoked = revokedByAndroid,
        sameEpoch = epoch == commandEpoch.get(),
        coreAndTunAlive = controller != null && vpnInterface != null,
        workerAbsent = singBoxSession == null,
        hasProfileAndPinnedPort = !singBoxRaw.isNullOrBlank() && singBoxPinnedPort != null,
        hasPhysicalNetwork = runCatching { physicalRoute() }.getOrNull() != null,
        attempts = singBoxRecoveryAttempts,
    )

    /**
     * Bounded recovery on a fresh :singbox Go process and EXACTLY the old
     * local AEAD port. Never destroys Xray or TUN. An explicit command
     * invalidates the epoch and cancels all pending attempts.
     */
    private suspend fun recoverSingBox(epoch: Long) {
        while (true) {
            val nextAttempt = mutex.withLock {
                if (canRecoverSingBox(epoch)) singBoxRecoveryAttempts else null
            } ?: return
            delay(SingBoxRecoveryPolicy.delayBeforeAttemptMs(nextAttempt))
            val outcome = mutex.withLock {
                if (!canRecoverSingBox(epoch)) return@withLock 0
                singBoxRecoveryAttempts++
                val raw = checkNotNull(singBoxRaw)
                val pinnedPort = checkNotNull(singBoxPinnedPort)
                val session = Any()
                val bridge = SingBoxBridge(this@PhantomVpnService,
                    bridgePassword = checkNotNull(singBoxPassword),
                    onTransportFailure = { onSingBoxTransportFailure(session) }) {
                    onSingBoxUnexpectedExit(session)
                }
                singBoxSession = session
                singBoxBridge = bridge
                try {
                    startupBridge = bridge
                    val restoredPort = try { bridge.start(raw, pinnedPort, singBoxResolvedServerIp) }
                        finally { if (startupBridge === bridge) startupBridge = null }
                    check(restoredPort == pinnedPort) {
                        "sing-box изменил порт, закреплённый за Xray"
                    }
                    check(!revokedByAndroid && epoch == commandEpoch.get() &&
                        requested) {
                        "Сеанс VPN заменён новой командой"
                    }
                    setState(STATUS_DEGRADED)
                    updateNotification("VPN · проверка после восстановления")
                    verifyCurrentTunnel()
                    // Release the completed retry owner while still holding
                    // the mutex. A worker that crashes immediately afterwards
                    // must be allowed to schedule its next bounded attempt.
                    singBoxRecoveryJob = null
                    1
                } catch (_: Exception) {
                    if (singBoxSession === session) {
                        singBoxSession = null
                        singBoxBridge = null
                    }
                    val exited = runCatching { bridge.stop() }.isSuccess
                    // Android revoke and queued STOP/RELOAD win even if a native
                    // Binder start finished while the lifecycle mutex was held.
                    if (!running || revokedByAndroid || epoch != commandEpoch.get() ||
                        !requested) return@withLock 0
                    if (!exited) singBoxRecoveryAttempts = SingBoxRecoveryPolicy.MAX_ATTEMPTS
                    val exhausted = singBoxRecoveryAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS
                    if (exhausted) releaseRuntimeResources()
                    setState(STATUS_DEGRADED, if (!exited)
                        "Старый процесс sing-box не завершился; автоматический запуск остановлен"
                    else if (exhausted)
                        "sing-box не восстановлен за три попытки; требуется ручное подключение"
                    else "Повторная попытка восстановления sing-box")
                    updateNotification(if (exhausted) "VPN · восстановление не удалось"
                        else "VPN · повторное восстановление")
                    2
                }
            }
            if (outcome != 2) return
        }
    }

    /** Retry only an unconfirmed/stopped session; never reload a live core because a website failed. */
    private fun scheduleReconciliation(afterHandover: Boolean = false, epoch: Long = commandEpoch.get()) {
        if (destroyed || revokedByAndroid || !requested || epoch != commandEpoch.get() ||
            reconcileJob?.isActive == true || runCatching { physicalRoute() }.getOrNull() == null) return
        val liveCore = running && controller != null && vpnInterface != null &&
            (singBoxPinnedPort == null || singBoxSession != null)
        val wait = if (!liveCore && xrayCrashAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS) null
            else if (afterHandover && liveCore && reconcileAttempts == 0) 2_000L
            else VpnReconnectPolicy.delayMs(reconcileAttempts, epoch, liveCore)
        if (wait == null) {
            setState(if (running || blockingInterface != null) STATUS_DEGRADED else STATUS_ERROR,
                "Автоматические попытки завершены. Нажмите «Повторить» в уведомлении VPN.")
            updateNotification("VPN · требуется повторное подключение")
            return
        }
        val quietOnly = reconcileAttempts >= VpnReconnectPolicy.maxAttempts
        if (quietOnly) {
            setState(STATUS_DEGRADED,
                "Связь с сервером пока не подтверждена. Следующая автоматическая проверка через 15 минут; можно нажать «Повторить».")
            updateNotification("VPN · ожидание восстановления сервера")
        }
        reconcileAttempts = (reconcileAttempts + 1).coerceAtMost(VpnReconnectPolicy.maxAttempts)
        val search = endpointFallbackJob
        reconcileJob = ioScope.launch {
            delay(wait)
            // Do not launch probes in the candidate's final idle sampling window.
            // The search has its own timeout and success cancels this pending retry.
            search?.join()
            mutex.withLock {
                if (reconcileJob !== coroutineContext[Job]) return@withLock
                if (epoch != commandEpoch.get()) {
                    discardSupersededWait()
                    return@withLock
                }
                reconcileJob = null
                if (!isActive || destroyed || revokedByAndroid || !requested || epoch != commandEpoch.get() ||
                    runCatching { physicalRoute() }.getOrNull() == null) return@withLock
                if (quietOnly) {
                    // The 15-minute continuation is verification-only. A core
                    // dying during this wait gets its own crash-budget path;
                    // this task must never become a full START/TUN replacement.
                    // A separately proven alternate endpoint may replace only
                    // sing-box after this live-path verification fails.
                    if (running && controller != null && vpnInterface != null &&
                        (singBoxPinnedPort == null || singBoxSession != null) && state != STATUS_CONNECTED)
                        verifyCurrentTunnel(quietEndpointCheck = true)
                    return@withLock
                }
                if (!running) {
                    if (xrayCrashAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS) return@withLock
                    val raw = pendingRaw.ifBlank { lastProfile }
                    if (raw.isNotBlank()) restartLocked(raw, epoch)
                } else if (singBoxPinnedPort != null && singBoxSession == null) {
                    scheduleSingBoxRecovery()
                } else if (state != STATUS_CONNECTED) {
                    verifyCurrentTunnel()
                }
            }
        }
    }

    /**
     * A silent outbound can still have healthy peers and a slow server can be
     * processing the request. This observation only writes diagnostic history.
     * Do not change the live proof, recovery budget, route or user-visible status.
     */
    private fun checkUploadResponse() {
        val target = verificationTarget ?: return
        val route = lastPhysicalRoute ?: return
        val epoch = commandEpoch.get()
        if (responseCheckJob?.isActive == true || stallRecovery.pending) return
        responseCheckJob = ioScope.launch {
            val checks = runCatching { ConnectivityProbePlan.forConfig(target.config).take(2) }
                .getOrNull()?.takeIf { it.size == 2 } ?: return@launch
            val results = ConnectivityProbeRace.check(checks) { step ->
                measureHttp(target.port, target.password, step.url, step.timeoutMs, step.expectedStatus)
            }
            val confirmed = results.any { (it.getOrNull() ?: -1L) > 0L }
            val current = mutex.withLock {
                isActive && running && requested && !destroyed && !revokedByAndroid &&
                    state == STATUS_CONNECTED && epoch == commandEpoch.get() &&
                    verificationTarget === target && lastPhysicalRoute == route &&
                    runCatching { physicalRoute() }.getOrNull() == route
            }
            if (current) VpnSettingsBridge.record(this@PhantomVpnService, "transport",
                if (confirmed) "После отправки не было входящих данных по тому же маршруту. Контрольный HTTPS через VPN работает."
                else "После отправки не было входящих данных по тому же маршруту. Оба контрольных HTTPS-запроса не прошли.")
        }
    }

    /** Invalidate previous proof and verify through the live TUN's local route. */
    private fun verifyCurrentTunnel(quietEndpointCheck: Boolean = false, handover: Boolean = false) {
        responseCheckJob?.cancel()
        val target = verificationTarget ?: return
        val session = Any()
        verificationSession = session
        scheduleVerification(session, target.config, target.port, target.password,
            target.singBoxPort, commandEpoch.get(), quietEndpointCheck, handover)
    }

    /** Finish an earned healthy window now; degraded time must not extend it. */
    private fun interruptHealthyPeriod(endedAt: Long) {
        val worker = interruptedHealthyRetryPeriod(singBoxRecoveryAttempts, workerHealthySince, endedAt)
        singBoxRecoveryAttempts = worker.first
        workerHealthySince = worker.second
        val xray = interruptedHealthyRetryPeriod(xrayCrashAttempts, xrayHealthySince, endedAt)
        xrayCrashAttempts = xray.first
        xrayHealthySince = xray.second
    }

    /**
     * Probes an authenticated inbound which inherits the Android TUN routing
     * policy. Never hold [mutex] while external websites are unavailable:
     * STOP, profile changes, and worker failure must remain responsive.
     *
     * All outbound failures leave the native TUN installed (fail-closed). A
     * result is published only for the exact live session and command epoch;
     * stale replies after STOP/RELOAD can never resurrect Connected.
     */
    private fun scheduleVerification(
        session: Any,
        config: String,
        port: Int,
        password: String,
        singBoxPort: Int?,
        epoch: Long,
        quietEndpointCheck: Boolean,
        handover: Boolean,
    ) {
        verificationJob?.cancel()
        val verificationRoute = runCatching { physicalRoute() }.getOrNull()
        verificationJob = ioScope.launch {
            val verificationBeganAt = SystemClock.elapsedRealtime()
            val checks = runCatching { ConnectivityProbePlan.forConfig(config) }
                .getOrDefault(emptyList())
            var verified = false
            var checked = 0
            val failures = linkedMapOf<String, Int>()
            val batches = ConnectivityProbePlan.batches(checks, handover)
            for (batch in batches) {
                if (!isActive || revokedByAndroid || epoch != commandEpoch.get()) return@launch
                val outcomes = ConnectivityProbeRace.check(batch) { step ->
                    measureHttp(port, password, step.url, step.timeoutMs,
                        expectedStatus = step.expectedStatus)
                }
                checked += outcomes.size
                if (outcomes.any { (it.getOrNull() ?: -1L) > 0L }) {
                    verified = true
                    break
                }
                for (result in outcomes) {
                    // No URLs, credentials, or arbitrary native exception messages.
                    val failure = when (result.exceptionOrNull()) {
                        is java.net.SocketTimeoutException,
                        is java.io.InterruptedIOException -> "тайм-аут HTTPS"
                        is java.net.UnknownHostException -> "ошибка DNS"
                        is javax.net.ssl.SSLException -> "ошибка TLS"
                        is java.net.ConnectException -> "локальный HTTP-прокси не отвечает"
                        is java.io.IOException -> "обрыв HTTPS-соединения"
                        null -> "неверный ответ контрольного HTTPS-адреса"
                        else -> "ошибка проверки HTTPS"
                    }
                    failures[failure] = (failures[failure] ?: 0) + 1
                }
            }
            if (!isActive || revokedByAndroid || epoch != commandEpoch.get()) return@launch
            // Immediate DNS/TLS failures must not outrun the second traffic sample.
            if (handover && !verified)
                delay(2_000L - (SystemClock.elapsedRealtime() - verificationBeganAt))
            val failure = failures.entries.joinToString { (reason, count) -> "$reason × $count" }
            val diagnosis = if (verified) "" else if (singBoxPort != null) {
                // Native worker health is a separate signal. Avoid another
                // long external probe on the startup critical path.
                val local = LocalBridgeProbe.check(singBoxPort)
                if (!local.ready) "Локальный мост sing-box недоступен: " +
                    (local.reason ?: "не отвечает")
                else "TUIC/AnyTLS и Xray запущены, но HTTPS через VPN не подтвердился " +
                    "($checked проверок; $failure)"
            } else "Xray запущен, но HTTPS через VPN не подтвердился " +
                "($checked проверок; $failure)"
            // The background sampler can be 15 s behind. Sample this worker
            // outside the lifecycle lock, only before an automatic replacement.
            val completeFailure = !verified && checked >= 2 && checked == checks.size
            val candidate = if (!completeFailure) null else mutex.withLock {
                if (verificationSession === session && (handoverRetryRoute != null ||
                        (!quietEndpointCheck && stallRecovery.pending))) controller else null
            }
            val quietPath = candidate != null && run {
                val before = candidate.traffic()?.bytes
                delay(1_500L)
                PhysicalHandoverPolicy.quiet(before, candidate.traffic()?.bytes)
            }
            mutex.withLock {
                if (!VpnVerificationPolicy.canCommit(
                    running = running,
                    revoked = revokedByAndroid,
                    sessionMatches = verificationSession === session,
                    epochMatches = epoch == commandEpoch.get(),
                    jobActive = isActive,
                )) return@withLock
                val currentRoute = runCatching { physicalRoute() }.getOrNull()
                if (verificationRoute != currentRoute || currentRoute != lastPhysicalRoute) {
                    stallRecovery.cancel()
                    scheduleNetworkCheck()
                    return@withLock
                }
                if (quietEndpointCheck) android.util.Log.i("PhantomTransport",
                    if (verified) "egress_verified" else "egress_unconfirmed")
                val recoverStall = stallRecovery.afterRound(
                    now = SystemClock.elapsedRealtime(),
                    allFailed = completeFailure && (quietEndpointCheck || (quietPath && candidate === controller)),
                    eligible = requested && currentRoute != null && currentRoute == lastPhysicalRoute &&
                        handoverRetryRoute == null && pendingExplicitStartEpoch == 0L &&
                        singBoxPort == null && controller != null && vpnInterface != null &&
                        lastProfile.isNotBlank() && !destroyed,
                    quiet = quietEndpointCheck,
                )
                if (!verified) interruptHealthyPeriod(verificationBeganAt)
                setState(VpnTunnelHealth.afterHttpsProbes(verified), diagnosis)
                if (verified) {
                    // A positive proof supersedes even a successful alternate probe.
                    endpointFallbackJob?.cancel()
                    endpointFallbackJob = null
                    handoverRetryRoute = null
                    if (workerHealthySince == 0L) workerHealthySince = SystemClock.elapsedRealtime()
                    if (xrayHealthySince == 0L) xrayHealthySince = SystemClock.elapsedRealtime()
                    if (endpointHealthySince == 0L) endpointHealthySince = SystemClock.elapsedRealtime()
                    reconcileAttempts = 0
                    reconcileJob?.cancel()
                    reconcileJob = null
                }
                updateNotification(if (verified) "VPN подключён" else "VPN · связь не подтверждена")
                if (!verified) {
                    val retry = PhysicalHandoverPolicy.shouldRetry(
                        requested, currentRoute, handoverRetryRoute, epoch == commandEpoch.get())
                    // Useful traffic can survive blocked check sites. Do not retire a
                    // busy tunnel on the shorter deadline. This never marks it verified.
                    val busy = handoverProgress?.busy == true
                    if (retry && handover && !busy && handoverProgress?.observed != true) {
                        // Worker statistics unavailable. Use the normal deadlines once.
                        verifyCurrentTunnel()
                        return@withLock
                    }
                    // Even normal deadlines cannot turn missing statistics into proof of idleness.
                    val idle = !busy && handoverProgress?.observed == true && quietPath && candidate === controller
                    // A previously pinned TUIC peer gets a same-node DNS refresh only
                    // AFTER this live path has failed. Keep the existing Xray and TUN.
                    val refreshPin = retry && singBoxResolvedServerIp != null
                    if (retry && (!idle || refreshPin)) handoverRetryRoute = null
                    if ((retry && idle && !refreshPin && completeFailure) || recoverStall) {
                        handoverRetryRoute = null
                        val raw = lastProfile
                        if (raw.isNotBlank()) {
                            // Reuse the existing protected manual-reload path.
                            // The lifecycle mutex prevents overlapping starts.
                            restartLocked(raw, epoch, stalled = recoverStall && !retry,
                                expectedRoute = currentRoute)
                            return@withLock
                        }
                    }
                    if (completeFailure) scheduleEndpointFallback(refresh = refreshPin, quiet = quietEndpointCheck)
                    scheduleReconciliation(afterHandover = handover)
                }
            }
        }
    }

    /**
     * UDP connect() cannot detect a blackholed QUIC peer. Native TUIC therefore
     * does not fall through its A/AAAA list after a failed QUIC handshake.
     * Probe at most four addresses of this exact hostname in the isolated
     * latency worker, then replace only sing-box after positive HTTPS proof.
     * A long outage permits one alternate per 15-minute quiet tick, with fresh
     * DNS and round-robin selection; it never refills the fast four-address burst.
     * A failed control website alone never retires a potentially healthy core.
     */
    private fun scheduleEndpointFallback(refresh: Boolean = false, quiet: Boolean = false) {
        if (endpointFallbackJob?.isActive == true || !running || !requested || destroyed ||
            singBoxSession == null || singBoxRecoveryJob?.isActive == true) return
        val raw = singBoxRaw ?: return
        val uri = runCatching { ShareLinkCodec.endpointUri(raw) }.getOrNull() ?: return
        val host = uri.host?.removeSurrounding("[", "]") ?: return
        if (!uri.scheme.equals("tuic", true) || ':' in host || host.all { it.isDigit() || it == '.' }) return
        if (endpointHealthySince > 0 && SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(1,
                endpointHealthySince, SystemClock.elapsedRealtime()) == 0) {
            endpointAttempts.clear()
            endpointQuietLast = null
        }
        endpointHealthySince = 0L
        if (!refresh && !quiet && endpointAttempts.size >= EndpointCandidatePolicy.MAX_ATTEMPTS) return
        val target = verificationTarget ?: return
        val currentWorker = singBoxSession ?: return
        val xray = controller ?: return
        val route = runCatching { physicalRoute() }.getOrNull() ?: return
        val network = getSystemService(ConnectivityManager::class.java).physicalNetwork() ?: return
        val epoch = commandEpoch.get()
        fun current() = !destroyed && !revokedByAndroid && requested && running &&
            epoch == commandEpoch.get() && singBoxSession === currentWorker && controller === xray &&
            state == STATUS_DEGRADED && verificationTarget === target && runCatching { physicalRoute() }.getOrNull() == route

        endpointFallbackJob = ioScope.launch {
            withTimeoutOrNull(90_000L) search@ {
                val addresses = runCatching { PhysicalEndpointResolver.resolve(network, host) }
                    .getOrDefault(emptyList())
                if (!isActive) return@search
                val candidates = mutex.withLock {
                    if (!current()) return@withLock emptyList<String?>()
                    if (quiet) return@withLock listOfNotNull(EndpointCandidatePolicy.nextQuiet(
                        addresses, singBoxResolvedServerIp, endpointQuietLast))
                    val addressesToTry = EndpointCandidatePolicy.remaining(addresses,
                        endpointAttempts, singBoxResolvedServerIp)
                    // When a pinned peer stops responding after a network change,
                    // try the original hostname before choosing another address.
                    if (refresh && singBoxResolvedServerIp != null) listOf<String?>(null) + addressesToTry
                    else addressesToTry
                }
                val checks = ConnectivityProbePlan.forEndpointCandidate(target.config)
                for (candidate in candidates) {
                    val mayProbe = mutex.withLock {
                        if (!current()) false
                        else if (candidate == null) true
                        else if (quiet) { endpointQuietLast = candidate; true }
                        else if (candidate in endpointAttempts ||
                            endpointAttempts.size >= EndpointCandidatePolicy.MAX_ATTEMPTS) false
                        else { endpointAttempts.add(candidate); true }
                    }
                    if (!mayProbe || !isActive) return@search
                    var proven = false
                    for (check in checks) {
                        val answer = try { ProfileLatencyClient.measure(this@PhantomVpnService, raw,
                            singBox = true, target = check.url, timeout = check.timeoutMs,
                            resolvedServerIp = candidate, expectedStatus = check.expectedStatus) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        if (!isActive) return@search
                        if (answer != null) { proven = true; break }
                    }
                    if (!proven) continue
                    // A later reconciliation can confirm the original worker while the
                    // candidate is being tested. Never race that proof or trust one URL.
                    mutex.withLock { verificationJob }?.join()
                    if (!isActive || !mutex.withLock { current() }) return@search
                    val replies = ConnectivityProbeRace.check(checks) { step ->
                        measureHttp(target.port, target.password, step.url, step.timeoutMs, step.expectedStatus)
                    }
                    val oldWorks = replies.any { (it.getOrNull() ?: -1L) > 0L }
                    suspend fun counters(): TrafficBytes? {
                        // The normal sampler may own the single stats slot.
                        xray.traffic()?.bytes?.let { return it }
                        delay(250L)
                        return xray.traffic()?.bytes
                    }
                    val before = if (oldWorks) null else counters()
                    if (before != null) delay(1_500L)
                    val after = if (before != null) counters() else null
                    mutex.withLock {
                        if (!isActive || !current()) return@withLock
                        if (oldWorks) {
                            verificationJob?.cancel()
                            verificationSession = null
                            confirmCurrentTunnel()
                        } else if (EndpointCandidatePolicy.mayReplace(
                                replies, verificationJob?.isActive == true, before, after)) {
                            replaceSingBoxEndpoint(candidate, epoch) {
                                isActive && runCatching { physicalRoute() }.getOrNull() == route
                            }
                        }
                    }
                    return@search
                }
            }
        }
    }

    /** Called under mutex after actual HTTPS proof through the current strict egress inbound. */
    private fun confirmCurrentTunnel() {
        handoverRetryRoute = null
        if (workerHealthySince == 0L) workerHealthySince = SystemClock.elapsedRealtime()
        if (xrayHealthySince == 0L) xrayHealthySince = SystemClock.elapsedRealtime()
        if (endpointHealthySince == 0L) endpointHealthySince = SystemClock.elapsedRealtime()
        reconcileAttempts = 0
        reconcileJob?.cancel()
        reconcileJob = null
        setState(STATUS_CONNECTED)
        updateNotification("VPN подключён")
    }

    /** Reuses the exact Xray/TUN and local AEAD key/port; no profile or country switch. */
    private fun replaceSingBoxEndpoint(address: String?, epoch: Long, pathCurrent: () -> Boolean) {
        val raw = singBoxRaw ?: return
        val port = singBoxPinnedPort ?: return
        val key = singBoxPassword ?: return
        val previous = singBoxBridge ?: return
        if (!pathCurrent()) return
        // The replacement starts a fresh verification, or its own crash recovery.
        reconcileJob?.cancel()
        reconcileJob = null
        verificationSession = null
        verificationJob?.cancel()
        setState(STATUS_DEGRADED, "Проверен доступный адрес выбранного сервера; восстанавливаем связь")
        updateNotification("VPN · восстановление связи")
        singBoxSession = null // Ignore the intentional old worker exit.
        singBoxBridge = null
        val session = Any()
        val replacement = SingBoxBridge(this, bridgePassword = key,
            onTransportFailure = { onSingBoxTransportFailure(session) }) { onSingBoxUnexpectedExit(session) }
        try {
            previous.stop()
            check(!destroyed && !revokedByAndroid && requested && epoch == commandEpoch.get() && pathCurrent())
            singBoxSession = session
            singBoxBridge = replacement
            startupBridge = replacement
            val actualPort = try { replacement.start(raw, port, address) }
                finally { if (startupBridge === replacement) startupBridge = null }
            check(actualPort == port && !destroyed && !revokedByAndroid &&
                requested && epoch == commandEpoch.get() && pathCurrent())
            singBoxResolvedServerIp = address
            workerHealthySince = 0L
            android.util.Log.i("PhantomTransport", "endpoint_replaced_same_tun")
            VpnSettingsBridge.record(this, "endpoint", "Выбран подтверждённый адрес той же TUIC-ноды; TUN сохранён")
            verifyCurrentTunnel()
        } catch (_: Exception) {
            if (singBoxSession === session) { singBoxSession = null; singBoxBridge = null }
            val stopped = runCatching { replacement.stop() }.isSuccess
            if (!stopped) singBoxRecoveryAttempts = SingBoxRecoveryPolicy.MAX_ATTEMPTS
            if (!destroyed && !revokedByAndroid && requested && epoch == commandEpoch.get()) {
                setState(STATUS_DEGRADED, "Не удалось заменить адрес сервера; TUN сохранён")
                scheduleSingBoxRecovery()
            }
        }
    }

    /**
     * Tear down the dependency chain in order: isolated sing-box -> Xray -> TUN.
     * The next profile must not begin until the former Go worker has exited.
     */
    private fun stopLocked(report: Boolean = true, preserveBlocking: Boolean = false): Boolean {
        mobileFlowJob?.cancel()
        mobileFlowJob = null
        missingPhysical = null
        automaticRates.clear()
        stallRecovery.cancel()
        handoverProgress = null
        watchUntil = 0L
        handoverRetryRoute = null
        reconcileJob?.cancel()
        reconcileJob = null
        singBoxRecoveryJob?.cancel()
        singBoxRecoveryJob = null
        singBoxRecoveryAttempts = 0
        singBoxRaw = null
        endpointFallbackJob?.cancel()
        endpointFallbackJob = null
        endpointAttempts.clear()
        endpointQuietLast = null
        endpointHealthySince = 0L
        lastTransportVerificationAt = null
        singBoxResolvedServerIp = null
        singBoxPinnedPort = null
        singBoxPassword = null
        workerHealthySince = 0L
        xrayHealthySince = 0L
        sessionServerName = ""
        sessionShortName = ""
        verificationSession = null
        verificationTarget = null
        verificationJob?.cancel()
        verificationJob = null
        if (liveService === this) ActiveVpnSubscriptionProxy.clear()
        running = false
        releaseRuntimeResources()
        singBoxSession = null
        val previousBridge = singBoxBridge
        singBoxBridge = null
        val workerStopped = runCatching { previousBridge?.stop() }.isSuccess
        xraySession = null
        val xrayStopped = runCatching { controller?.stop() }.isSuccess
        controller = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        if (!preserveBlocking) {
            runCatching { blockingInterface?.close() }
            blockingInterface = null
        }
        connectedSince = 0L
        if (liveService === this) persist(running = false, since = 0L)
        if (report) {
            setState(STATUS_DISCONNECTED)
            updateNotification("VPN отключён")
        }
        return workerStopped && xrayStopped
    }

    /** Only the running Xray core is queried; no root access, server API or device-wide counters. */
    private fun startTrafficReports(visible: Boolean, immediate: Boolean = false) {
        // Avoid comparing short foreground samples with long background intervals.
        if (visible != reportingToUi) automaticRates.clear()
        reportingToUi = visible
        trafficJob?.cancel()
        trafficJob = ioScope.launch {
            var sampleNow = immediate
            var lastTransport: String? = null
            var previous: TrafficBytes? = null
            while (isActive) {
                // In the background read counters much less often. No UI
                // broadcasts or extra wake lock, and no probes while idle.
                if (!sampleNow) delay(PhysicalHandoverPolicy.sampleDelay(visible, SystemClock.elapsedRealtime(), watchUntil))
                sampleNow = false
                val worker = mutex.withLock { if (running) controller else null } ?: continue
                val sample = worker.traffic()
                val total = sample?.bytes
                mutex.withLock {
                    if (!isActive || !running || controller !== worker) return@withLock
                    val now = SystemClock.elapsedRealtime()
                    if (handoverRetryRoute != null) handoverProgress?.sample(total)
                    val delta = previous?.let { total?.since(it) }
                    previous = total
                    if (requested && state == STATUS_CONNECTED && pendingExplicitStartEpoch == 0L)
                        automaticRates.record(sample?.rate, now)
                    val xhttpTx = sample?.xhttpTx == true
                    val checkStall = stall.needsCheck(delta, now, xhttpTx)
                    // Large sends may start after the first failed round.
                    stallRecovery.onTraffic(delta, xhttpTx, stall.busy)
                    if ((checkStall || sample?.checkResponse == true) && requested && !destroyed && !revokedByAndroid &&
                        state == STATUS_CONNECTED && pendingExplicitStartEpoch == 0L &&
                        verificationJob?.isActive != true && endpointFallbackJob?.isActive != true &&
                        lastPhysicalRoute != null && runCatching { physicalRoute() }.getOrNull() == lastPhysicalRoute) {
                        if (checkStall) {
                            if (stall.xhttpOnly && singBoxPinnedPort == null) stallRecovery.arm(now)
                            verifyCurrentTunnel(quietEndpointCheck = true)
                        } else checkUploadResponse()
                    }
                    sample?.transport?.takeIf(String::isNotBlank)?.let { lastTransport = it }
                    // Worker sends session totals. Missing/stale replies never erase a good sample.
                    val rate = total?.since(sessionBytes ?: TrafficBytes())?.rate(now - lastTrafficAt)
                    if (total != null && rate != null) {
                        sessionBytes = total
                        lastTrafficAt = now
                    }
                    if (visible) sendBroadcast(
                        Intent(ACTION_TRAFFIC).setPackage(packageName)
                            .putExtra(EXTRA_DOWNLOAD_BYTES, sessionBytes?.download ?: -1L)
                            .putExtra(EXTRA_UPLOAD_BYTES, sessionBytes?.upload ?: -1L)
                            .putExtra(EXTRA_DOWNLOAD_BPS, rate?.downloadBytesPerSecond ?: -1L)
                            .putExtra(EXTRA_UPLOAD_BPS, rate?.uploadBytesPerSecond ?: -1L)
                            .putExtra(EXTRA_CONNECTED_SINCE, connectedSince)
                            .putExtra(EXTRA_TRANSPORT, lastTransport)
                    )
                }
            }
        }
    }

    private fun releaseRuntimeResources() {
        responseCheckJob?.cancel()
        responseCheckJob = null
        trafficJob?.cancel()
        trafficJob = null
        releaseWakeLock()
    }

    private fun configureWakeLock(enabled: Boolean) {
        releaseWakeLock()
        if (!running || !enabled) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:vpn-keep-active").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun setState(next: String, error: String = "") {
        // Persist and publish the real service state BEFORE asking SystemUI to redraw.
        if (destroyed || liveService !== this) return
        state = next
        lastStatusError = error
        persist(status = next)
        VpnRuntimeBridge.publish(next,
            if (isTunnelActive(next)) connectedSince else 0L,
            error, blocking = blockingInterface != null,
            serverName = sessionServerName, shortServerName = sessionShortName)
        VpnSettingsBridge.record(applicationContext, next, error)
        sendStatus(next, error)
        PhantomQuickTileService.notifyStateChanged(applicationContext)
    }

    private fun sendStatus(status: String, error: String = lastStatusError) {
        sendBroadcast(
            Intent(ACTION_STATUS).setPackage(packageName)
                .putExtra(EXTRA_STATUS, status).putExtra(EXTRA_ERROR, error)
                .putExtra(EXTRA_SERVER_NAME, sessionServerName)
                .putExtra(EXTRA_PROFILE_DIGEST, ActiveVpnSubscriptionProxy.currentDigest())
                .putExtra(EXTRA_CONNECTED_SINCE,
                    if (isTunnelActive(status)) connectedSince else 0L)
        )
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Phantom", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 11,
            Intent(this, PhantomVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(listOf(sessionServerName, message).filter(String::isNotBlank).joinToString(" · "))
            .setStyle(Notification.BigTextStyle().bigText(
                listOf(sessionServerName, message).filter(String::isNotBlank).joinToString("\n")))
            .setSmallIcon(R.drawable.ic_stat_phantom)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (running || requested || state == STATUS_STARTING) {
            builder.addAction(Notification.Action.Builder(
                R.drawable.ic_stat_phantom, "Отключить", stop
            ).build())
        }
        if (requested && state != STATUS_CONNECTED && (reconcileAttempts >= VpnReconnectPolicy.maxAttempts ||
                xrayCrashAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS ||
                singBoxRecoveryAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS)) {
            val retry = PendingIntent.getService(this, 12,
                Intent(this, PhantomVpnService::class.java).setAction(ACTION_RELOAD),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(R.drawable.ic_stat_phantom, "Повторить", retry).build())
        }
        return builder.build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(text))
    }

    override fun onRevoke() {
        // Invalidate a blocked startup before Android initiates destruction.
        revokedByAndroid = true
        responseCheckJob?.cancel()
        requested = false
        commandEpoch.incrementAndGet()
        startupBridge?.cancelStartup()
        startupXray?.cancelStartup()
        verificationSession = null
        verificationJob?.cancel()
        singBoxRecoveryJob?.cancel()
        endpointFallbackJob?.cancel()
        handoverJob?.cancel()
        if (liveService === this) {
            VpnRuntimeBridge.publish(STATUS_DISCONNECTED)
            ActiveVpnSubscriptionProxy.clear()
            state = STATUS_DISCONNECTED
            connectedSince = 0L
            sessionServerName = ""
            sessionShortName = ""
            sendStatus(STATUS_DISCONNECTED)
            PhantomQuickTileService.notifyStateChanged(applicationContext)
        }
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Closing the UI is not a VPN stop. If a requested tunnel is waiting
        // for a network, let the existing bounded recovery path reconcile it.
        if (requested && !running && !destroyed && !revokedByAndroid) scheduleNetworkCheck()
    }

    override fun onDestroy() {
        // Never invoke StopLoop/close or wait for the lifecycle owner on Android Main.
        // A late native return cannot commit state after this epoch is invalidated.
        destroyed = true
        commandEpoch.incrementAndGet()
        startupBridge?.cancelStartup()
        startupXray?.cancelStartup()
        ioScope.cancel()
        verificationSession = null
        if (liveService === this) {
            VpnRuntimeBridge.publish(STATUS_DISCONNECTED)
            ActiveVpnSubscriptionProxy.clear()
            state = STATUS_DISCONNECTED
            connectedSince = 0L
            sessionServerName = ""
            sessionShortName = ""
            PhantomQuickTileService.notifyStateChanged(applicationContext)
            sendStatus(STATUS_DISCONNECTED)
        }
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        // This scope survives ioScope cancellation, but has one finite owner/operation.
        CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                stopLocked(report = false)
                if (liveService === this@PhantomVpnService) {
                    val deferred = updateStartDeferred && commandEpoch.get() == 1L
                    persist(requested = requestedOnTeardown(revokedByAndroid, requested, deferred, requestStateKnown),
                        running = false, status = STATUS_DISCONNECTED, since = 0L)
                }
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    companion object {
        @Volatile private var liveService: PhantomVpnService? = null
        /** Passive UI events must not advance the startId of a foreground service stopping asynchronously. */
        internal fun syncRuntimeOptions() {
            val service = liveService ?: return
            service.ioScope.launch {
                service.mutex.withLock {
                    if (!service.running || service.destroyed || service.revokedByAndroid ||
                        (service.singBoxPinnedPort != null && service.singBoxSession == null &&
                            service.singBoxRecoveryAttempts >= SingBoxRecoveryPolicy.MAX_ATTEMPTS)) return@withLock
                    val settings = runCatching { VpnSettingsBridge.read(service) }.getOrNull() ?: return@withLock
                    if (settings.uiVisible != service.reportingToUi || service.trafficJob?.isActive != true)
                        service.startTrafficReports(settings.uiVisible)
                    if (settings.keepActive != (service.wakeLock?.isHeld == true))
                        service.configureWakeLock(settings.keepActive)
                }
            }
        }

        const val ACTION_START = "xyz.wraithnet.phantom.START_VPN"
        const val ACTION_TILE_TOGGLE = "xyz.wraithnet.phantom.TILE_TOGGLE"
        private const val ACTION_START_FROM_TILE = "xyz.wraithnet.phantom.START_FROM_TILE"
        internal const val ACTION_UPDATE_RESUME = "xyz.wraithnet.phantom.UPDATE_RESUME"
        const val ACTION_BOOT_START = "xyz.wraithnet.phantom.BOOT_START_VPN"
        const val ACTION_STOP = "xyz.wraithnet.phantom.STOP_VPN"
        const val ACTION_QUERY = "xyz.wraithnet.phantom.QUERY_VPN"
        const val ACTION_RELOAD = "xyz.wraithnet.phantom.RELOAD_VPN"
        const val ACTION_APPLY_LAN = "xyz.wraithnet.phantom.APPLY_LAN"
        const val ACTION_STATUS = "xyz.wraithnet.phantom.VPN_STATUS"
        const val ACTION_TRAFFIC = "xyz.wraithnet.phantom.VPN_TRAFFIC"
        const val EXTRA_DOWNLOAD_BYTES = "session_download_bytes"
        const val EXTRA_UPLOAD_BYTES = "session_upload_bytes"
        const val EXTRA_DOWNLOAD_BPS = "download_bytes_per_second"
        const val EXTRA_TRANSPORT = "active_transport"
        const val EXTRA_UPLOAD_BPS = "upload_bytes_per_second"
        const val EXTRA_CONNECTED_SINCE = "connected_since_elapsed"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_PROFILE_REF = "profile_ref"
        // Debug-only fault injection; release builds ignore this field completely.
        const val EXTRA_TEST_XRAY_START_DELAY_MS = "test_xray_start_delay_ms"
        const val EXTRA_SERVER_NAME = "active_server_name"
        const val EXTRA_PROFILE_DIGEST = "active_profile_digest"
        const val EXTRA_STATUS = "status"
        const val EXTRA_ERROR = "error"
        const val STATUS_CONNECTED = "connected"
        const val STATUS_DEGRADED = "degraded"
        fun isTunnelActive(status: String): Boolean = VpnTunnelHealth.isActive(status)
        const val STATUS_STARTING = "starting"
        const val STATUS_DISCONNECTED = "disconnected"
        const val STATUS_ERROR = "error"
        private const val CHANNEL_ID = "phantom_vpn"
        private const val NOTIFICATION_ID = 1001
    }
}
