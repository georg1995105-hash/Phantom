package xyz.wraithnet.phantom.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import xyz.wraithnet.phantom.data.DurablePreferences
import xyz.wraithnet.phantom.data.AppRouting
import xyz.wraithnet.phantom.data.LanRouting
import xyz.wraithnet.phantom.data.FragmentationOptions
import xyz.wraithnet.phantom.data.VpnDnsSettings
import xyz.wraithnet.phantom.data.VpnEventLog
import xyz.wraithnet.phantom.data.VpnResumeProfile
import xyz.wraithnet.phantom.data.ProfileSelection
import xyz.wraithnet.phantom.data.SubscriptionStore

/**
 * One-shot settings snapshot from the default app process.
 *
 * Android SharedPreferences caches are not a reliable cross-process protocol.
 * The VPN must request current UI settings through Binder on every engine start
 * and on keep-awake changes, rather than reading stale copies in :vpn.
 */
internal object VpnSettingsBridge {
    data class Snapshot(
        val dns: VpnDnsSettings,
        val fragmentation: FragmentationOptions,
        val routeMode: String,
        val applications: Set<String>,
        val keepActive: Boolean,
        val uiVisible: Boolean,
        val allowLan: Boolean = false,
        val smoothAuto: Boolean = false,
    )

    private fun uri(context: Context) = Uri.parse("content://${context.packageName}.vpn-settings")

    data class Persisted(val requested: Boolean, val lastProfile: String)

    /** The default app process owns all durable preferences; :vpn never writes them. */
    fun selectedTileProfile(context: Context): String? {
        val data = requireNotNull(context.contentResolver.call(uri(context), "tileProfile", null, null)) {
            "Профиль быстрого доступа недоступен"
        }
        val reference = data.getString("profileRef") ?: return null
        return VpnProfileSnapshotStore.read(context, reference)
    }

    fun persisted(context: Context, forResume: Boolean = false): Persisted {
        val result = requireNotNull(
            context.contentResolver.call(uri(context), if (forResume) "resume" else "persisted", null, null)
        ) { "Состояние VPN недоступно" }
        val reference = result.getString("lastProfileRef").orEmpty()
        return Persisted(result.getBoolean("requested", false),
            if (reference.isBlank()) "" else VpnProfileSnapshotStore.read(context, reference))
    }

    /** Re-check the exact pending profile. Never retry a failed B with the previous A. */
    fun forRetry(context: Context, raw: String, stalled: Boolean = false): String? {
        val reference = VpnProfileSnapshotStore.save(context, raw)
        val reply = requireNotNull(context.contentResolver.call(uri(context), if (stalled) "stallRetry" else "retry", reference, null))
        val current = reply.getString("profileRef") ?: return null
        return if (current == reference) raw else VpnProfileSnapshotStore.read(context, current)
    }

    fun persist(context: Context, requested: Boolean? = null, lastProfile: String? = null,
        running: Boolean? = null, status: String? = null, since: Long? = null): Boolean {
        val fields = Bundle().apply {
            requested?.let { putBoolean("requested", it) }
            lastProfile?.let { putString("lastProfileRef", VpnProfileSnapshotStore.save(context, it)) }
            running?.let { putBoolean("running", it) }
            status?.let { putString("status", it) }
            since?.let { putLong("since", it) }
        }
        return context.contentResolver.call(uri(context), "persist", null, fields)
            ?.getBoolean("saved", false) == true
    }

    /** The app process owns the diagnostic history too. Never flush a stale :vpn copy. */
    fun record(context: Context, state: String, reason: String) {
        runCatching {
            context.contentResolver.call(uri(context), "event", state,
                Bundle().apply { putString("reason", reason.take(400)) })
        }
    }

    fun read(context: Context): Snapshot {
        val b = requireNotNull(context.contentResolver.call(uri(context), "snapshot", null, null)) {
            "Не удалось получить настройки VPN из процесса приложения"
        }
        val mode = requireNotNull(b.getString("dnsMode"))
        val dns = VpnDnsSettings(
            mode = VpnDnsSettings.Mode.valueOf(mode),
            customPrimary = b.getString("dnsPrimary").orEmpty(),
            customSecondary = b.getString("dnsSecondary").orEmpty(),
        )
        val fragment = FragmentationOptions(
            enabled = b.getBoolean("fragmentEnabled", false),
            lengths = b.getString("fragmentLengths").orEmpty(),
            delays = b.getString("fragmentDelays").orEmpty(),
        )
        val routingMode = b.getString("routeMode").orEmpty()
        require(routingMode in setOf(AppRouting.ALL, AppRouting.ONLY, AppRouting.EXCLUDE)) {
            "Недопустимые настройки маршрутизации приложений"
        }
        return Snapshot(dns, fragment, routingMode,
            b.getStringArrayList("applications").orEmpty().toSet(),
            b.getBoolean("keepActive", false), b.getBoolean("uiVisible", false),
            b.getBoolean("allowLan", false), b.getBoolean("smoothAuto", false))
    }
}

class VpnSettingsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    @Synchronized
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = requireNotNull(context)
        if (method == "event") {
            VpnEventLog.record(context, arg.orEmpty(), extras?.getString("reason").orEmpty())
            return Bundle.EMPTY
        }
        if (method == "tileProfile") {
            // The default process alone selects subscriptions and owns their preferences.
            val raw = PhantomQuickTileService.selectedProfile(context)
            return Bundle().apply {
                if (!raw.isNullOrBlank()) putString("profileRef", VpnProfileSnapshotStore.save(context, raw))
            }
        }
        if (method == "retry" || method == "stallRetry") {
            val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            val reference = requireNotNull(arg)
            val raw = VpnProfileSnapshotStore.read(context, reference)
            val committed = reference == prefs.getString("vpn_last_profile_ref", null)
            val owner = prefs.getString(VpnResumeProfile.OWNER, null).takeIf { committed }
            val key = prefs.getString(VpnResumeProfile.KEY, null).takeIf { committed }
            // Internal standalone sessions (including native peer tests) have no subscription.
            // They may recover in-process only while their committed reference still exists.
            val current = if (committed && owner == null && key == null) raw else {
                val items = SubscriptionStore(context).read()
                val backup = if (method == "stallRetry" && committed &&
                    xyz.wraithnet.phantom.data.LatencyProbe.stallAutoEnabled(context))
                    VpnResumeProfile.stallBackup(items, raw, owner, key) else null
                (backup ?: VpnResumeProfile.resolve(items, raw, owner, key))?.raw
            }
            return Bundle().apply {
                if (current != null) putString("profileRef",
                    if (current == raw) reference else VpnProfileSnapshotStore.save(context, current))
            }
        }
        if (method == "persisted" || method == "resume") {
            val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            var reference = prefs.getString("vpn_last_profile_ref", null)
            val legacy = prefs.getString("vpn_last_profile", null)
            if (reference.isNullOrBlank() && !legacy.isNullOrBlank()) {
                // Migrate only after encrypted bytes were read back successfully.
                // A disk/Keystore failure leaves the old recovery copy untouched.
                reference = VpnProfileSnapshotStore.save(context, legacy)
                DurablePreferences.write(prefs, mapOf("vpn_last_profile_ref" to reference,
                    "vpn_last_profile" to null), "Не удалось защитить последний профиль VPN")
            }
            if (method == "resume" && !reference.isNullOrBlank()) {
                val raw = VpnProfileSnapshotStore.read(context, reference)
                val current = VpnResumeProfile.resolve(SubscriptionStore(context).read(), raw,
                    prefs.getString(VpnResumeProfile.OWNER, null), prefs.getString(VpnResumeProfile.KEY, null))
                reference = when {
                    current == null -> null
                    current.raw == raw -> reference
                    else -> VpnProfileSnapshotStore.save(context, current.raw)
                }
            }
            return Bundle().apply {
                putBoolean("requested", !reference.isNullOrBlank() && prefs.getBoolean("vpn_requested", false))
                putString("lastProfileRef", reference.orEmpty())
            }
        }
        if (method == "persist") {
            val changes = extras ?: return Bundle().apply { putBoolean("saved", false) }
            val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            val values = mutableMapOf<String, Any?>()
            if (changes.containsKey("requested"))
                values["vpn_requested"] = changes.getBoolean("requested")
            val reference = changes.getString("lastProfileRef")
            if (reference != null) {
                val raw = VpnProfileSnapshotStore.read(context, reference)
                val items = SubscriptionStore(context).read()
                val selected = ProfileSelection.resolve(items, prefs.getString("selected_subscription_id", null),
                    prefs.getString("selected_server_id", null), prefs.getString("pinned_sub_id", null))
                val match = VpnResumeProfile.match(items, raw, selected)
                // A live core may restart with its immutable pre-refresh snapshot.
                // Keep its owner binding even when the new endpoint has different raw bytes.
                if (match != null || reference != prefs.getString("vpn_last_profile_ref", null)) {
                    values[VpnResumeProfile.OWNER] = match?.first?.id
                    values[VpnResumeProfile.KEY] = match?.let { VpnResumeProfile.key(it.first, it.second) }
                }
                values["vpn_last_profile_ref"] = reference
                values["vpn_last_profile"] = null
            }
            // Preserve a narrow, profile-bound proof if Android tears down the old
            // service just before replacing the package. Any explicit command wins.
            if (changes.containsKey("requested") || reference != null || changes.getBoolean("running")) {
                values[UpdateRecovery.PROFILE] = null
                values[UpdateRecovery.STAGED] = null
                values[UpdateRecovery.TARGET] = null
                values[UpdateRecovery.ENDED] = null
                values[UpdateRecovery.REF] = null
            } else if (changes.containsKey("running") && prefs.getBoolean("vpn_requested", false) &&
                prefs.getBoolean("vpn_running", false) &&
                VpnTunnelHealth.isActive(prefs.getString("vpn_status", "").orEmpty()) &&
                prefs.getLong("vpn_connected_since_elapsed", 0L) > 0) {
                values[UpdateRecovery.ENDED] = System.currentTimeMillis()
                values[UpdateRecovery.REF] = prefs.getString("vpn_last_profile_ref", null)
            }
            if (changes.containsKey("running")) {
                values["vpn_running"] = changes.getBoolean("running")
                if (changes.getBoolean("running")) {
                    values[VpnBootPolicy.SESSION_BOOT] = VpnBootPolicy.bootCount(context)
                    values[UpdateRecovery.ANCHOR] = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
                    values[UpdateRecovery.VERSION] = xyz.wraithnet.phantom.BuildConfig.VERSION_CODE
                }
            }
            if (changes.containsKey("status"))
                values["vpn_status"] = changes.getString("status")
            if (changes.containsKey("since"))
                values["vpn_connected_since_elapsed"] = changes.getLong("since")
            DurablePreferences.write(prefs, values, "Не удалось сохранить состояние VPN")
            val saved = true
            if (reference != null) runCatching { VpnProfileSnapshotStore.prune(context, reference) }
            return Bundle().apply { putBoolean("saved", saved) }
        }
        if (method != "snapshot") return null
        val dns = VpnDnsSettings.load(context)
        val fragment = FragmentationOptions.load(context)
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        return Bundle().apply {
            putString("dnsMode", dns.mode.name)
            putString("dnsPrimary", dns.customPrimary)
            putString("dnsSecondary", dns.customSecondary)
            putBoolean("fragmentEnabled", fragment.enabled)
            putString("fragmentLengths", fragment.lengths)
            putString("fragmentDelays", fragment.delays)
            putString("routeMode", AppRouting.mode(context))
            putStringArrayList("applications", ArrayList(AppRouting.packages(context)))
            putBoolean("keepActive", prefs.getBoolean("keep_active", false))
            putBoolean("uiVisible", prefs.getBoolean("ui_visible", false))
            putBoolean("allowLan", prefs.getBoolean(LanRouting.PREF_KEY, false))
            putBoolean("smoothAuto", prefs.getBoolean(xyz.wraithnet.phantom.data.LatencyProbe.SMOOTH_AUTO, false))
        }
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<String>?): Int = 0
}
