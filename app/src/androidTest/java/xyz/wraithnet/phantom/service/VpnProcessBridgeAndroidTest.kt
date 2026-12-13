package xyz.wraithnet.phantom.service

import android.content.Context
import android.content.ComponentName
import android.content.pm.ServiceInfo
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.ServerProfile
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VpnProcessBridgeAndroidTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun vpnAndSettingsProvidersHaveIsolatedPrivateProcesses() {
        val pm = context.packageManager
        val vpn = requireNotNull(pm.resolveContentProvider(
            "${context.packageName}.vpn-runtime", PackageManager.GET_META_DATA))
        val settings = requireNotNull(pm.resolveContentProvider(
            "${context.packageName}.vpn-settings", PackageManager.GET_META_DATA))
        assertFalse(vpn.exported)
        assertFalse(settings.exported)
        assertEquals("${context.packageName}:vpn", vpn.processName)
        assertEquals(context.packageName, settings.processName)
        val service = pm.getServiceInfo(android.content.ComponentName(
            context, PhantomVpnService::class.java), PackageManager.GET_META_DATA)
        assertEquals("${context.packageName}:vpn", service.processName)
        val xray = pm.getServiceInfo(android.content.ComponentName(
            context, XrayWorkerService::class.java), PackageManager.GET_META_DATA)
        assertFalse(xray.exported)
        assertEquals("${context.packageName}:xray", xray.processName)
        assertEquals("Worker must share the application UID excluded from its TUN",
            context.applicationInfo.uid, xray.applicationInfo.uid)
    }

    @Test fun tileFallbackIsPrivateAndTaskRemovalDoesNotStopVpn() {
        val pm = context.packageManager
        val fallback = pm.getActivityInfo(ComponentName(context, PhantomTileActionActivity::class.java), 0)
        assertFalse(fallback.exported)
        val vpn = pm.getServiceInfo(ComponentName(context, PhantomVpnService::class.java), 0)
        assertEquals(0, vpn.flags and ServiceInfo.FLAG_STOP_WITH_TASK)
        val tile = pm.getServiceInfo(ComponentName(context, PhantomQuickTileService::class.java), PackageManager.GET_META_DATA)
        assertFalse(tile.metaData.getBoolean("android.service.quicksettings.ACTIVE_TILE", false))
        assertTrue(tile.metaData.getBoolean("android.service.quicksettings.TOGGLEABLE_TILE", false))
    }

    @Test fun tileProfileUsesCurrentSelectionAndEncryptedReference() {
        val store = SubscriptionStore(context)
        val original = store.read()
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val keys = listOf("selected_subscription_id", "selected_server_id", "pinned_sub_id") +
            xyz.wraithnet.phantom.data.VpnResumeProfile.cleared.keys
        val previous = keys.associateWith { prefs.getString(it, null) }
        val one = ServerProfile(id = "tile-a", name = "A", scheme = "vless", raw = "vless://fixture-a@invalid.test:443")
        val two = one.copy(id = "tile-b", name = "B", raw = "vless://fixture-b@invalid.test:443")
        try {
            store.write(listOf(Subscription(id = "tile-sub", title = "Tile test", source = "fixture", servers = listOf(one, two))))
            assertTrue(prefs.edit().putString("selected_subscription_id", "tile-sub").putString("selected_server_id", "tile-b").remove("pinned_sub_id").commit())
            assertEquals(two.raw, VpnSettingsBridge.selectedTileProfile(context))
            assertTrue(prefs.edit().putString("selected_server_id", "tile-a").commit())
            assertEquals(one.raw, VpnSettingsBridge.selectedTileProfile(context))
            store.write(emptyList())
            assertNull(VpnSettingsBridge.selectedTileProfile(context))
        } finally {
            store.write(original)
            val edit = prefs.edit()
            previous.forEach { (key, value) -> if (value == null) edit.remove(key) else edit.putString(key, value) }
            assertTrue(edit.commit())
        }
    }

    @Test fun preferenceSnapshotReflectsCurrentMainProcessSettings() {
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val old = prefs.all.toMap()
        try {
            prefs.edit().putString("vpn_dns_mode", "GOOGLE")
                .putBoolean("fragmentation_enabled", true)
                .putString("fragment_lengths", "80-120")
                .putString("fragment_delays", "3-10")
                .putString("app_route_mode", "exclude")
                .putStringSet("app_route_packages", setOf("com.example.synthetic"))
                .putBoolean("keep_active", true)
                .putBoolean("allow_lan", true)
                .commit()
            val snapshot = VpnSettingsBridge.read(context)
            assertEquals("GOOGLE", snapshot.dns.mode.name)
            assertTrue(snapshot.fragmentation.enabled)
            assertEquals("exclude", snapshot.routeMode)
            assertEquals(setOf("com.example.synthetic"), snapshot.applications)
            assertTrue(snapshot.keepActive)
            assertTrue(snapshot.allowLan)
            assertTrue(prefs.edit().remove("allow_lan").commit())
            assertFalse(VpnSettingsBridge.read(context).allowLan)
        } finally {
            val editor = prefs.edit().clear()
            for ((key, value) in old) when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
            editor.commit()
        }
    }

    @Test fun unknownProfileCannotObtainProxyPassword() {
        val randomDigest = "0".repeat(64)
        assertNull(VpnRuntimeBridge.routeForDigest(context, randomDigest))
        val current = VpnRuntimeBridge.snapshot(context)
        assertTrue(current.status in setOf(
            PhantomVpnService.STATUS_CONNECTED, PhantomVpnService.STATUS_DEGRADED,
            PhantomVpnService.STATUS_STARTING,
            PhantomVpnService.STATUS_DISCONNECTED, PhantomVpnService.STATUS_ERROR,
        ))
    }
}
