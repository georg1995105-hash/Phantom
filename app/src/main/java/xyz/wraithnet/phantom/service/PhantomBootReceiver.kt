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

/** Opt-in boot resume. Never requests VPN permission or steals an active VPN. */
class PhantomBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val replaced = when (intent?.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> true
            Intent.ACTION_BOOT_COMPLETED -> false
            else -> return
        }
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val profile = prefs.getString("vpn_last_profile_ref", null) ?: prefs.getString("vpn_last_profile", null)
        // Android kills the old process when replacing the package. Only a
        // previously established session may resume, independently of boot opt-in.
        val enabled = if (replaced) VpnBootPolicy.resumeUpdate(
            requested = prefs.getBoolean("vpn_requested", false),
            running = prefs.getBoolean("vpn_running", false),
            status = prefs.getString("vpn_status", null),
            since = prefs.getLong("vpn_connected_since_elapsed", 0L),
            now = SystemClock.elapsedRealtime(),
            savedBoot = prefs.getInt(VpnBootPolicy.SESSION_BOOT, -2),
            boot = VpnBootPolicy.bootCount(context)
        ) else prefs.getBoolean(VpnBootPolicy.PREF_KEY, false)
        if (!VpnBootPolicy.mayStart(enabled, !profile.isNullOrBlank(),
                enabled && !profile.isNullOrBlank() && VpnBootPolicy.authorized(context))) return
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, PhantomVpnService::class.java)
                    .setAction(if (replaced) PhantomVpnService.ACTION_UPDATE_RESUME
                        else PhantomVpnService.ACTION_BOOT_START)
            )
        }
        // Vendor power restrictions can refuse background starts. Android's
        // separate Always-on VPN setting is the reliable system-managed option.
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
