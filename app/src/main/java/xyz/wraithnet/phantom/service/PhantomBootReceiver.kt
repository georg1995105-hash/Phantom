package xyz.wraithnet.phantom.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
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
            val result = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    UpdateRecovery.resume(context.applicationContext, foreground = false)
                } finally {
                    result.finish()
                }
            }
            return
        }
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val profile = prefs.getString("vpn_last_profile_ref", null) ?: prefs.getString("vpn_last_profile", null)
        if (!VpnBootPolicy.mayStart(prefs.getBoolean(VpnBootPolicy.PREF_KEY, false),
                !profile.isNullOrBlank(), VpnBootPolicy.authorized(context))) return
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, PhantomVpnService::class.java)
                .setAction(PhantomVpnService.ACTION_BOOT_START))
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
        if (ref.isNullOrBlank() || !prefs.getBoolean("vpn_requested", false)) return@withLock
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
        val installed = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val wall = System.currentTimeMillis()
        if (!eligible(version, BuildConfig.VERSION_CODE, foreground, since, SystemClock.elapsedRealtime(),
                wall - installed, saved >= 0 && saved == boot)) return@withLock
        for (pause in longArrayOf(0L, 350L, 900L, 1800L)) {
            if (pause > 0) delay(pause)
            val now = SystemClock.elapsedRealtime()
            if (!foreground && dispatchedAt?.let { now - it < 4000L } == true) return@withLock
            val reference = prefs.getString("vpn_last_profile_ref", null) ?: prefs.getString("vpn_last_profile", null)
            if (ref != reference || since != prefs.getLong("vpn_connected_since_elapsed", 0L) ||
                !prefs.getBoolean("vpn_requested", false)) return@withLock
            val state = prefs.getString("vpn_status", null)
            val teardown = since == 0L && saved >= 0 && boot == saved &&
                state == PhantomVpnService.STATUS_DISCONNECTED && prefs.getString(REF, null) == ref &&
                endedAtUpdate(prefs.getLong(ENDED, 0L), installed, System.currentTimeMillis())
            if (!teardown && !VpnBootPolicy.resumeUpdate(true, prefs.getBoolean("vpn_running", false),
                    state, since, now, saved, boot)) return@withLock
            if (!VpnBootPolicy.authorized(context)) continue
            if (foreground) {
                val live = VpnRuntimeBridge.snapshot(context)
                if (!live.available || live.blocking || live.status != PhantomVpnService.STATUS_DISCONNECTED)
                    return@withLock
            }
            val started = runCatching {
                ContextCompat.startForegroundService(context, Intent(context, PhantomVpnService::class.java)
                    .setAction(PhantomVpnService.ACTION_UPDATE_RESUME)) != null
            }.getOrDefault(false)
            if (started) {
                dispatchedAt = now
                VpnEventLog.record(context, "update", if (foreground)
                    "Восстановление VPN при открытии после обновления" else "Восстановление VPN после обновления")
                return@withLock
            }
        }
        VpnEventLog.record(context, "error", "После обновления не удалось запустить VPN. Проверьте разрешение и другие VPN.")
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
