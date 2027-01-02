package xyz.wraithnet.phantom.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhantomBackupRestoreTest {
    @Test fun actualStoreCaptureClearRestoreKeepsAllProfilesAndPreferences() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val data = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val savedData = data.all
        val savedPrefs = prefs.all
        fun restorePrefs(target: android.content.SharedPreferences, values: Map<String, *>) {
            val edit = target.edit().clear()
            for ((key, value) in values) when (value) {
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
            assertTrue(edit.commit())
        }
        try {
            assertTrue(data.edit().clear().commit())
            assertTrue(prefs.edit().clear().commit())
            val store = SubscriptionStore(context)
            val a = SubscriptionParser.parse(
                "vless://00000000-0000-0000-0000-000000000001@a.example:443#A"
            ).copy(id = "backup-a", source = "https://example.org/sub")
            val b = SubscriptionParser.parse(
                "vless://00000000-0000-0000-0000-000000000002@b.example:443#B"
            ).copy(id = "backup-b")
            store.write(listOf(a, b))
            val original = store.read()
            val deviceId = store.deviceId()
            val favorite = "${a.id}:${a.servers.first().id}"
            assertTrue(prefs.edit().putString("selected_subscription_id", a.id)
                .putString("selected_server_id", a.servers.first().id)
                .putString("pinned_sub_id", a.id)
                .putStringSet("favorite_servers", setOf(favorite))
                .putBoolean("subscription_server_expanded_v1:backup-a", false)
                .putBoolean("auto_tuic_ping", true).putInt("ping_timeout_seconds", 9)
                .putString("theme", "FOREST").putBoolean("auto_apk_updates", false).commit())
            LatencyProbe.configure(context, 9, autoTuic = true, smoothAuto = true)
            assertTrue(xyz.wraithnet.phantom.service.VpnSettingsBridge.read(context).smoothAuto)
            val archive = PhantomBackup.parse(PhantomBackup.capture(context))
            assertEquals(2, archive.serverCount)
            assertTrue(data.edit().clear().commit())
            assertTrue(prefs.edit().clear().putBoolean("auto_apk_updates", true).commit())
            assertEquals(2, PhantomBackup.restore(context, archive))
            assertEquals(original, SubscriptionStore(context).read())
            assertEquals(deviceId, store.deviceId())
            assertEquals(a.id, prefs.getString("selected_subscription_id", null))
            assertEquals(a.servers.first().id, prefs.getString("selected_server_id", null))
            assertEquals(setOf(favorite), prefs.getStringSet("favorite_servers", emptySet()))
            assertFalse(prefs.getBoolean("subscription_server_expanded_v1:backup-a", true))
            assertTrue(prefs.getBoolean("auto_tuic_ping", false))
            assertTrue(xyz.wraithnet.phantom.service.VpnSettingsBridge.read(context).smoothAuto)
            assertEquals(9, prefs.getInt("ping_timeout_seconds", 0))
            assertFalse(prefs.getBoolean("auto_apk_updates", true))

            // Corrupt the active snapshot on the first install, then reopen.
            assertTrue(data.edit().putString("subscriptions", "{broken").commit())
            assertEquals(original, SubscriptionStore(context).read())

            val previousData = data.all
            val previousSettings = prefs.all
            val record = archive.subscriptions.getJSONObject(0)
            val server = record.getJSONArray("servers").getJSONObject(0)
            val raw = server.getString("raw")
            for (bad in listOf(org.json.JSONObject.NULL, 123, org.json.JSONArray())) {
                server.put("raw", bad)
                assertThrows(IllegalArgumentException::class.java) { PhantomBackup.restore(context, archive) }
                assertEquals(previousData, data.all)
                assertEquals(previousSettings, prefs.all)
            }
            server.put("raw", raw)

            // Failure between the two stores must roll back the fallback as well.
            record.put("id", "replacement")
            val incoming = org.json.JSONArray().put(record)
            assertThrows(java.io.IOException::class.java) {
                store.restoreBackup(incoming, null) { throw java.io.IOException("test settings failure") }
            }
            assertEquals(previousData, data.all)
            assertEquals(original, SubscriptionStore(context).read())

            val replacement = original[0].copy(id = "replacement")
            val updated = store.restoreBackup(incoming, null) {}
            assertEquals(listOf(replacement, original[1]), updated)
            assertTrue(data.edit().putString("subscriptions", "{broken").commit())
            assertEquals(updated, SubscriptionStore(context).read())
        } finally {
            restorePrefs(data, savedData)
            restorePrefs(prefs, savedPrefs)
        }
    }
}
