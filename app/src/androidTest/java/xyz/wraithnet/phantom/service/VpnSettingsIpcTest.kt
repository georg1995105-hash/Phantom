package xyz.wraithnet.phantom.service

import android.content.Context
import xyz.wraithnet.phantom.data.DurablePreferences
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.VpnResumeProfile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The only durable writer is VpnSettingsProvider in the app process. */
@RunWith(AndroidJUnit4::class)
class VpnSettingsIpcTest {
    @Test fun resumeFollowsTheSameServerAcrossRefreshAndStopsAfterDeletion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val before = (VpnResumeProfile.cleared.keys + "vpn_requested").associateWith { prefs.all[it] }
        val store = SubscriptionStore(context)
        val original = store.read()
        val server = ServerProfile("resume-server", "FI", "vless", raw = "vless://fixture@old.invalid:443")
        val owner = Subscription("resume-owner", "Resume", "https://resume.invalid", listOf(server))
        val fresh = server.copy(raw = "vless://fixture@new.invalid:443")
        try {
            store.write(original + owner)
            assertTrue(VpnSettingsBridge.persist(context, requested = true, lastProfile = server.raw))
            assertEquals(owner.id, prefs.getString(VpnResumeProfile.OWNER, null))
            store.write(original + owner.copy(servers = listOf(fresh)))
            assertEquals(fresh.raw, VpnSettingsBridge.persisted(context, forResume = true).lastProfile)
            assertEquals(fresh.raw, VpnSettingsBridge.forRetry(context, server.raw))
            assertNull(VpnSettingsBridge.forRetry(context, "vless://fixture@missing.invalid:443"))
            store.write(original)
            assertNull(VpnSettingsBridge.forRetry(context, server.raw))
            assertFalse(prefs.contains("vpn_last_profile_ref"))
            val deleted = VpnSettingsBridge.persisted(context, forResume = true)
            assertFalse(deleted.requested)
            assertTrue(deleted.lastProfile.isEmpty())
        } finally {
            store.write(original)
            DurablePreferences.write(prefs, before)
        }
    }

    @Test fun runtimeWritesPreserveUnrelatedSettingsAndRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val names = listOf("vpn_requested", "vpn_last_profile", "vpn_last_profile_ref", "vpn_running",
            "vpn_status", "vpn_connected_since_elapsed", "vpn_last_profile_owner", "vpn_last_profile_key")
        val original = names.associateWith { key -> prefs.all[key] }
        val existed = names.associateWith(prefs::contains)
        try {
            assertTrue(VpnSettingsBridge.persist(context,
                requested = true, lastProfile = "vless://test@vpn.example:443",
                running = true, status = "degraded", since = 1234L))
            val snapshot = VpnSettingsBridge.persisted(context)
            assertTrue(snapshot.requested)
            assertEquals("vless://test@vpn.example:443", snapshot.lastProfile)
            assertEquals("degraded", prefs.getString("vpn_status", null))
            assertEquals(1234L, prefs.getLong("vpn_connected_since_elapsed", -1))
            // A partial runtime event must not overwrite a profile or UI setting.
            assertTrue(VpnSettingsBridge.persist(context, running = false, since = 0L))
            assertNull("Legacy plaintext must be removed after encrypted commit", prefs.getString("vpn_last_profile", null))
            assertEquals("vless://test@vpn.example:443", VpnSettingsBridge.persisted(context).lastProfile)
            assertNotNull(prefs.getString("vpn_last_profile_ref", null))
            assertFalse(prefs.getBoolean("vpn_running", true))
            assertEquals(0L, prefs.getLong("vpn_connected_since_elapsed", -1L))
        } finally {
            val edit = prefs.edit()
            for (key in names) {
                if (existed[key] != true) edit.remove(key)
                else when (val value = original[key]) {
                    is Boolean -> edit.putBoolean(key, value)
                    is Long -> edit.putLong(key, value)
                    is String -> edit.putString(key, value)
                    else -> edit.remove(key)
                }
            }
            assertTrue(edit.commit())
        }
    }
}
