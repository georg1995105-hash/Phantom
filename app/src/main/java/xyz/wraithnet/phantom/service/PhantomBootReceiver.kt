package xyz.wraithnet.phantom.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.wraithnet.phantom.BuildConfig
import xyz.wraithnet.phantom.data.VpnEventLog

/** Opt-in boot resume. Never requests VPN permission or steals an active VPN. */
class PhantomBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val replaced = when (intent?.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> true
            Intent.ACTION_BOOT_COMPLETED -> false
            else -> return
        }
        if (replaced) {
            recoverAfterInstall(context)
            return
        }
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val profile = prefs.getString("vpn_last_profile_ref", null) ?: prefs.getString("vpn_last_profile", null)
        if (!VpnBootPolicy.mayStart(prefs.getBoolean(VpnBootPolicy.PREF_KEY, false),
                !profile.isNullOrBlank(), VpnBootPolicy.authorized(context))) return
        runCatching {
            startVpnCommand(context, Intent(context, PhantomVpnService::class.java)
                .setAction(PhantomVpnService.ACTION_BOOT_START))
        }.onFailure {
            VpnEventLog.record(context, "error",
                "Android не запустил VPN после включения телефона. Откройте Phantom для подключения.")
        }
    }
}

// The Android installer result and the package broadcast are independent entry points.
internal fun BroadcastReceiver.recoverAfterInstall(context: Context) {
    val result = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
        try {
            UpdateRecovery.resume(context.applicationContext, foreground = false)
        } finally {
            result.finish()
        }
    }
}

/** Main process only. Package replacement and the first visible activity can race. */
internal object UpdateRecovery {
    const val VERSION = "vpn_established_version"
    const val ENDED = "vpn_upgrade_end_time"
    const val REF = "vpn_upgrade_profile"

    internal fun endedAtUpdate(ended: Long, installed: Long, now: Long): Boolean =
        ended > 0L && installed > 0L && now - installed in 0L..900_000L &&
            ended - installed in -30_000L..30_000L

    const val ANCHOR = "vpn_session_boot_wall"
    const val TARGET = "vpn_install_target"
    const val STAGED = "vpn_install_time"
    const val PROFILE = "vpn_install_profile"

    internal fun sameBoot(saved: Int, boot: Int, anchor: Long, wall: Long, elapsed: Long): Boolean =
        if (saved >= 0 && boot >= 0) saved == boot
        else anchor > 0 && wall - elapsed - anchor in -2000L..2000L

    internal fun stagedBeforeInstall(staged: Long, installed: Long, now: Long): Boolean =
        staged > 0 && installed - staged in 0L..900_000L && now - installed in 0L..900_000L

    fun stage(context: Context, target: String) {
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val ref = prefs.getString("vpn_last_profile_ref", null) ?: return
        if (!prefs.getBoolean("vpn_requested", false) || !prefs.getBoolean("vpn_running", false) ||
            !VpnTunnelHealth.isActive(prefs.getString("vpn_status", "").orEmpty())) return
        val live = VpnRuntimeBridge.snapshot(context)
        if (!live.available || !live.running || live.blocking || live.connectedSince <= 0L ||
            live.connectedSince != prefs.getLong("vpn_connected_since_elapsed", 0L)) return
        check(prefs.edit().putString(PROFILE, ref).putString(TARGET, target)
            .putLong(STAGED, System.currentTimeMillis()).commit())
    }

    private val gate = Mutex()
    private var dispatchedAt: Long? = null

    internal fun eligible(version: Int, current: Int, foreground: Boolean, since: Long,
                          elapsed: Long, updateAge: Long, knownBoot: Boolean): Boolean {
        if (version > 0) return (version < current || (!foreground && version == current)) && knownBoot
        // Legacy sessions have no version marker. Outside the actual package broadcast
        // require evidence that the tunnel predates this recent installation.
        return !foreground || (knownBoot && updateAge in 0L..900_000L && elapsed - since > updateAge)
    }

    suspend fun resume(context: Context, foreground: Boolean) = gate.withLock {
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val ref = prefs.getString("vpn_last_profile_ref", null) ?: prefs.getString("vpn_last_profile", null)
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val installed = info?.lastUpdateTime ?: 0L
        val firstCheck = info != null && installed > info.firstInstallTime &&
            prefs.getLong("vpn_checked_update", 0L) != installed
        if (firstCheck) prefs.edit().putLong("vpn_checked_update", installed).apply()
        fun report(message: String) = VpnEventLog.recovery(context, message)
        if (ref.isNullOrBlank() || !prefs.getBoolean("vpn_requested", false)) {
            if (firstCheck || !foreground) report("Нет активного запроса VPN или сохранённого профиля")
            return@withLock
        }
        val version = prefs.getInt(VERSION, 0)
        if (foreground && version >= BuildConfig.VERSION_CODE) return@withLock
        // An accepted foreground-service request is not proof of a running tunnel.
        // On devices that suppress it, keep the first visible retry alive.
        if (foreground) {
            dispatchedAt?.let { delay((4000L - (SystemClock.elapsedRealtime() - it)).coerceAtLeast(0L)) }
        }
        val since = prefs.getLong("vpn_connected_since_elapsed", 0L)
        val boot = VpnBootPolicy.bootCount(context)
        val saved = prefs.getInt(VpnBootPolicy.SESSION_BOOT, -2)
        val wall = System.currentTimeMillis()
        val same = sameBoot(saved, boot, prefs.getLong(ANCHOR, 0), wall, SystemClock.elapsedRealtime())
        if (!eligible(version, BuildConfig.VERSION_CODE, foreground, since, SystemClock.elapsedRealtime(),
                wall - installed, same)) {
            if (firstCheck || !foreground)
                report("Не подтверждена сессия до обновления или устройство перезагружено")
            return@withLock
        }
        var failure = "Нет разрешения Android или активен другой VPN"
        for (pause in longArrayOf(0L, 350L, 900L, 1800L)) {
            if (pause > 0) delay(pause)
            val now = SystemClock.elapsedRealtime()
            if (!foreground && dispatchedAt?.let { now - it < 4000L } == true) return@withLock
            val reference = prefs.getString("vpn_last_profile_ref", null) ?: prefs.getString("vpn_last_profile", null)
            if (ref != reference || since != prefs.getLong("vpn_connected_since_elapsed", 0L) ||
                !prefs.getBoolean("vpn_requested", false)) return@withLock
            val state = prefs.getString("vpn_status", null)
            val staged = same && version in 1 until BuildConfig.VERSION_CODE &&
                prefs.getString(PROFILE, null) == ref && prefs.getString(TARGET, null) == BuildConfig.VERSION_NAME &&
                stagedBeforeInstall(prefs.getLong(STAGED, 0L), installed, System.currentTimeMillis())
            val teardown = since == 0L && same &&
                state == PhantomVpnService.STATUS_DISCONNECTED && prefs.getString(REF, null) == ref &&
                endedAtUpdate(prefs.getLong(ENDED, 0L), installed, System.currentTimeMillis())
            if (!staged && !teardown && !VpnBootPolicy.resumeUpdate(true, prefs.getBoolean("vpn_running", false),
                    state, since, now, if (same) -2 else saved, boot)) {
                if (firstCheck || !foreground) report("Нет подтверждения работающего VPN перед установкой")
                return@withLock
            }
            if (!VpnBootPolicy.authorized(context)) continue
            if (foreground) {
                val live = VpnRuntimeBridge.snapshot(context)
                if (!live.available) {
                    failure = "Сервис VPN не ответил при открытии"
                    continue
                }
                if (live.blocking || live.status != PhantomVpnService.STATUS_DISCONNECTED)
                    return@withLock
            }
            failure = "Android отклонил запуск службы VPN"
            val started = runCatching {
                startVpnCommand(context, Intent(context, PhantomVpnService::class.java)
                    .setAction(PhantomVpnService.ACTION_UPDATE_RESUME))
            }.isSuccess
            if (started) {
                dispatchedAt = now
                report(if (foreground)
                    "Восстановление VPN при открытии после обновления" else "Восстановление VPN после обновления")
                return@withLock
            }
        }
        report(failure)
    }
}

object VpnBootPolicy {
    const val PREF_KEY = "connect_on_boot"

    internal const val SESSION_BOOT = "vpn_session_boot"
    internal fun bootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    @Suppress("DEPRECATION")
    internal fun authorized(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.allNetworks.none {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } && VpnService.prepare(context) == null
    }.getOrDefault(false)

    // Pre-0.3.65 sessions persisted elapsed time but no boot number.
    internal fun resumeUpdate(requested: Boolean, running: Boolean, status: String?,
        since: Long, now: Long, savedBoot: Int, boot: Int): Boolean =
        requested && running && since in 1..now && (savedBoot == -2 || (savedBoot >= 0 && savedBoot == boot)) &&
            status != null && VpnTunnelHealth.isActive(status)

    fun mayStart(enabled: Boolean, hasSavedProfile: Boolean, authorized: Boolean): Boolean =
        enabled && hasSavedProfile && authorized
}
