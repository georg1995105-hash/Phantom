package xyz.wraithnet.phantom.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubscriptionFailureRecoveryTest {
    private class SimulatedDeath : Error()
    private class IsolatedContext(base: Context,
        private val prefix: String = "storage-fault-${UUID.randomUUID()}-") : ContextWrapper(base) {
        var dieAfter: String? = null
        val failNext = AtomicBoolean(false)
        val failSettings = AtomicBoolean(false)
        var rejectSettingsWrites = false
        override fun getNoBackupFilesDir(): File = File(super.getNoBackupFilesDir(), prefix).apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val prefs = super.getSharedPreferences(prefix + name, mode)
            return object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean {
                            val result = editor.commit()
                            if (name == dieAfter && result) {
                                dieAfter = null
                                throw SimulatedDeath()
                            }
                            // Model the dangerous case where the memory map was
                            // changed before disk persistence reports failure.
                            if (name == "phantom_preferences" && failSettings.getAndSet(false)) return false
                            if (name == "phantom_preferences" && rejectSettingsWrites) return false
                            return if (name == "phantom_data" && failNext.compareAndSet(true, false)) false else result
                        }
                    }
                }
            }
        }
    }
    private fun context() = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
    private val password = "test-архив-2026".toCharArray()
    private fun sample() = SubscriptionParser.parse(
        "vless://00000000-0000-0000-0000-000000000001@example.org:443#Saved")

    @Test fun restartOnEitherSideOfTheSettingsCommitIsIdempotent() {
        for (committed in listOf(false, true)) {
            val c = context()
            val old = SubscriptionStore(c)
            val owner = sample()
            old.write(listOf(owner))
            val prefs = c.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            val data = c.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
            val originalId = old.deviceId()
            val incoming = owner.copy(id = "incoming", source = "https://example.invalid/import")
            c.dieAfter = if (committed) "phantom_preferences" else "phantom_data"
            assertThrows(SimulatedDeath::class.java) {
                old.restoreBackup(JSONArray().put(old.backupJson(incoming).put("providerHwid", "provider-device")), "new-device") {
                    put("theme", "LIGHT")
                }
            }
            assertTrue(data.contains("pending_restore_id"))
            c.rejectSettingsWrites = true
            assertThrows(IllegalStateException::class.java) { SubscriptionStore(c).read() }
            assertTrue(data.contains("pending_restore_id"))
            c.rejectSettingsWrites = false
            c.failNext.set(true)
            assertThrows(IllegalStateException::class.java) { SubscriptionStore(c).deviceId() }
            val reopened = SubscriptionStore(c)
            assertEquals(if (committed) "new-device" else originalId, reopened.deviceId())
            assertEquals(if (committed) "LIGHT" else null, prefs.getString("theme", null))
            assertEquals(if (committed) listOf(owner, incoming) else listOf(owner), reopened.read())
            val key = requireNotNull(ProviderIdentity.key(incoming.source))
            assertEquals(if (committed) "provider-device" else null, data.getString(key, null))
            if (committed) assertEquals("provider-device", reopened.deviceId(incoming.source))
            assertEquals(reopened.read(), SubscriptionStore(c).read())
            assertFalse(data.all.keys.any { it.startsWith("restore_stage_") || it == "pending_restore_id" })
        }
    }

    @Test fun diskStateAcrossForcedStop() {
        val phase = InstrumentationRegistry.getArguments().getString("restorePhase")
        org.junit.Assume.assumeTrue(phase == "stage" || phase == "reopen")
        for (committed in listOf(false, true)) {
            val c = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext,
                "cold-restore-$committed-")
            val store = SubscriptionStore(c)
            val data = c.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
            val preferences = c.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
            val source = "https://example.invalid/restart"
            val key = requireNotNull(ProviderIdentity.key(source))
            if (phase == "stage") {
                assertTrue(data.all.isEmpty() && preferences.all.isEmpty())
                val record = store.backupJson(sample().copy(source = source)).put("providerHwid", "cold-id")
                c.dieAfter = if (committed) "phantom_preferences" else "phantom_data"
                assertThrows(SimulatedDeath::class.java) {
                    store.restoreBackup(JSONArray().put(record), null) { put("theme", "LIGHT") }
                }
            } else {
                assertTrue(data.contains("pending_restore_id"))
                assertEquals(if (committed) listOf(source) else emptyList(), store.read().map { it.source })
                assertEquals(if (committed) "LIGHT" else null, preferences.getString("theme", null))
                assertEquals(if (committed) "cold-id" else null, data.getString(key, null))
                assertFalse(data.contains("pending_restore_id"))
                assertEquals(store.read(), SubscriptionStore(c).read())
            }
        }
    }

    @Test fun unconfirmedRollbackRetainsStagingUntilSettingsAreDurable() {
        val c = context()
        val store = SubscriptionStore(c)
        val data = c.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        val before = data.all
        c.rejectSettingsWrites = true
        assertThrows(IllegalStateException::class.java) {
            store.restoreBackup(JSONArray().put(store.backupJson(sample())), null) { put("theme", "LIGHT") }
        }
        assertThrows(IllegalStateException::class.java) { SubscriptionStore(c).read() }
        assertTrue(data.contains("pending_restore_id"))
        c.rejectSettingsWrites = false
        assertTrue(SubscriptionStore(c).read().isEmpty())
        assertEquals(before, data.all)
    }

    @Test fun rejectedSettingsCommitRestoresBothPreferenceMaps() {
        val c = context()
        val store = SubscriptionStore(c)
        val data = c.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        val prefs = c.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val owner = sample()
        store.write(listOf(owner))
        assertTrue(prefs.edit().putString("theme", "FOREST").commit())
        val oldData = data.all
        val oldPrefs = prefs.all
        val incoming = JSONArray().put(store.backupJson(owner.copy(id = "incoming")))
        c.failSettings.set(true)
        assertThrows(IllegalStateException::class.java) {
            PhantomBackup.restore(c, PhantomBackup.Snapshot(incoming, JSONObject().put("theme", "LIGHT"), null))
        }
        assertFalse(c.failSettings.get())
        assertEquals(oldData, data.all)
        assertEquals(oldPrefs, prefs.all)
        assertEquals(listOf(owner), SubscriptionStore(c).read())
    }

    @Test fun legacyOwnersKeepTheirSlotsWhenAnUnrelatedArchiveIsRestored() {
        val c = context()
        val store = SubscriptionStore(c)
        val first = sample()
        val second = first.copy(title = "Other")
        store.write(listOf(first, second))
        val added = sample().copy(source = "https://example.invalid/import")
        store.restoreBackup(JSONArray().put(store.backupJson(added)), null) {}
        val data = c.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        assertTrue(data.edit().putString("subscriptions", "{broken").commit())
        assertEquals(listOf(first, second, added), SubscriptionStore(c).read())
    }

    @Test fun commitFailureDoesNotPublishAnUnconfirmedStoreSnapshot() {
        val context = context()
        val store = SubscriptionStore(context)
        val original = listOf(sample())
        store.write(original)
        context.failNext.set(true)
        assertThrows(IllegalStateException::class.java) {
            store.update { it + sample().copy(title = "Unconfirmed") }
        }
        assertEquals(original, store.read())
        assertEquals(original, SubscriptionStore(context).read())
    }

    @Test fun externalRecoveryQuarantinesBothUnreadableCopiesAndCanRollback() {
        val context = context()
        val prefs = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        prefs.edit().putString("subscriptions", "{broken current")
            .putString("subscriptions_previous", "{broken previous").commit()
        val store = SubscriptionStore(context)
        val incoming = JSONArray().put(store.backupJson(sample()))
        assertThrows(IllegalStateException::class.java) { store.restoreBackup(incoming, null) {} }
        val restored = store.restoreBackup(incoming, "restored-device", recoverUnreadableStore = true) {}
        assertEquals(1, restored.size)
        assertEquals(restored, SubscriptionStore(context).read())
        assertEquals("restored-device", store.deviceId())
        val quarantined = File(context.noBackupFilesDir, "subscription-recovery").listFiles()!!.single()
        val raw = JSONObject(quarantined.readText())
        assertEquals("{broken current", raw.getString("subscriptions"))
        assertEquals("{broken previous", raw.getString("subscriptions_previous"))
        assertThrows(IllegalStateException::class.java) {
            store.restoreBackup(JSONArray().put(store.backupJson(sample())), null) { error("settings failed") }
        }
        assertEquals(restored, store.read())
    }

    @Test fun archiveStreamsRoundTripAndLegacyJsonIsStillReadable() {
        val context = context()
        val store = SubscriptionStore(context)
        store.write(listOf(sample()))
        val archive = ByteArrayOutputStream().also { PhantomBackup.write(context, it, password) }.toByteArray()
        assertEquals(0x50, archive[0].toInt())
        assertThrows(BackupPasswordRequired::class.java) { PhantomBackup.read(ByteArrayInputStream(archive)) }
        val snapshot = PhantomBackup.read(ByteArrayInputStream(archive), password)
        assertEquals(1, snapshot.count)
        val shortReads = object : java.io.FilterInputStream(ByteArrayInputStream(archive)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, minOf(1, length))
        }
        assertEquals(1, PhantomBackup.read(shortReads, password).count)
        assertEquals(sample().servers.single().raw,
            snapshot.subscriptions.getJSONObject(0).getJSONArray("servers").getJSONObject(0).getString("raw"))
        val legacy = PhantomBackup.capture(context).toByteArray()
        assertEquals(1, PhantomBackup.read(ByteArrayInputStream(legacy)).count)
    }

    @Test fun identityMigrationRestoreAndRollbackDoNotRebindExistingProviders() {
        val sender = context()
        val store = SubscriptionStore(sender)
        val old = sample().copy(source = "https://a.example/old", id = "a")
        val fresh = sample().copy(source = "https://b.example/new", id = "b")
        store.write(listOf(old))
        val legacy = store.deviceId()
        assertEquals(legacy, store.deviceId(old.source))
        val id = store.deviceId(fresh.source)
        assertNotEquals(legacy, id)
        assertNotEquals(id, store.deviceId("https://c.example/same"))
        store.write(listOf(old, fresh))
        assertEquals(id, SubscriptionStore(sender).deviceId("https://B.example:443/other/json"))
        val archive = ByteArrayOutputStream().also { PhantomBackup.write(sender, it, password) }.toByteArray()
        val snapshot = PhantomBackup.read(archive.inputStream(), password)
        val receiver = SubscriptionStore(context())
        val local = receiver.deviceId(old.source)
        receiver.write(listOf(old))
        val allocated = receiver.deviceId(fresh.source)
        assertThrows(IllegalStateException::class.java) {
            receiver.restoreBackup(snapshot.subscriptions, snapshot.deviceId) { error("settings failed") }
        }
        assertEquals(allocated, receiver.deviceId(fresh.source))
        receiver.restoreBackup(snapshot.subscriptions, snapshot.deviceId) {}
        assertEquals(id, receiver.deviceId(fresh.source))
        assertEquals(local, receiver.deviceId(old.source))
        val absent = sample().copy(source = "https://missing.example/key", id = "unbound")
        receiver.restoreBackup(JSONArray().put(receiver.backupJson(absent)), null) {}
        assertNotEquals(legacy, receiver.deviceId(absent.source))
    }

    @Test fun mergingBeyondTheArchiveLimitKeepsConfirmedDataAndSettings() {
        val context = context()
        val store = SubscriptionStore(context)
        val saved = sample()
        store.write(listOf(saved))
        val prefs = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        val incoming = JSONArray()
        val servers = store.backupJson(saved).getJSONArray("servers")
        repeat(20_000) { index ->
            incoming.put(JSONObject().put("id", "restored-$index").put("title", "Restored $index")
                .put("source", "https://example.org/$index").put("servers", servers))
        }
        val settingsSaved = AtomicBoolean(false)
        assertThrows(IllegalArgumentException::class.java) {
            store.restoreBackup(incoming, null) { settingsSaved.set(true) }
        }
        assertFalse(settingsSaved.get())
        assertEquals(before, prefs.all)
        assertEquals(listOf(saved), store.read())
    }

    @Test fun explicitRecoveryKeyKeepsPreviousCiphertextReadable() {
        val context = context()
        val cipher = SubscriptionCipher(context)
        val before = cipher.encrypt("previous-secret")
        val restored = cipher.encryptForRecovery("restored-secret")
        assertTrue(restored.startsWith("encrypted:v2:"))
        val restarted = SubscriptionCipher(context)
        assertEquals("previous-secret", restarted.decrypt(before))
        assertEquals("restored-secret", restarted.decrypt(restored))
        assertEquals("next-secret", restarted.decrypt(restarted.encrypt("next-secret")))
    }

    @Test fun androidJsonRejectsDeepInputsBeforeStackOverflow() {
        val nested = "[".repeat(1000) + "0" + "]".repeat(1000)
        assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse(nested) }
        assertThrows(IllegalArgumentException::class.java) { PhantomBackup.parse(nested) }
    }

    @Test fun freshStartPreservesUnreadableRecordsAndDoesNotResetReadableData() {
        val context = context()
        val prefs = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        val store = SubscriptionStore(context)
        val id = store.deviceId()
        prefs.edit().putString("subscriptions", "bad-one").putString("subscriptions_previous", "bad-two").commit()
        val settings = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        settings.edit().putString("vpn_last_profile_ref", "old").putBoolean("connect_on_boot", true).commit()
        store.startFreshAfterFailure()
        assertFalse(settings.contains("vpn_last_profile_ref"))
        assertTrue(settings.getBoolean("connect_on_boot", false))
        assertTrue(SubscriptionStore(context).read().isEmpty())
        assertEquals(id, store.deviceId())
        val raw = JSONObject(File(context.noBackupFilesDir, "subscription-recovery").listFiles()!!.single().readText())
        assertEquals("bad-one", raw.getString("subscriptions"))
        assertEquals("bad-two", raw.getString("subscriptions_previous"))
        val next = listOf(sample())
        store.write(next)
        store.startFreshAfterFailure()
        assertEquals(next, SubscriptionStore(context).read())
    }

    @Test fun largeProtectedCollectionCanChangeCountryAfterRestartAndRejectsTampering() {
        val context = context()
        val store = SubscriptionStore(context)
        val original = sample()
        val server = original.servers.single()
        val list = original.copy(servers = List(200) { server.copy(id = "s$it", name = "Server $it") })
        val plain = JSONArray().put(store.backupJson(list)).toString()
        val protected = SubscriptionCipher(context).protectSnapshot(plain, null, false) {
            throw java.security.ProviderException("Simulated oversized GCM operation")
        }
        val prefs = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        prefs.edit().putString("subscriptions", protected).commit()
        val updated = SubscriptionStore(context).update { it.map { owner -> owner.copy(selectedServerId = "s5") } }
        assertEquals("s5", SubscriptionStore(context).read().single().selectedServerId)
        assertEquals(list.servers, updated.single().servers)
        val index = protected.lastIndexOf(':') + 22
        val changed = protected.replaceRange(index, index + 1, if (protected[index] == 'a') "b" else "a")
        assertThrows(Exception::class.java) { SubscriptionCipher(context).decrypt(changed) }
    }

    @Test fun tvPublishedZipCanBeReopenedAfterLocalPreferencesAreGone() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        val sender = context()
        val subscription = sample()
        SubscriptionStore(sender).write(listOf(subscription))
        val result = TvBackupFiles.export(sender, password)
        assertTrue(result.startsWith("Загрузки/Phantom/"))
        val filename = result.substringBefore(" ·").substringAfterLast('/')
        val resolver = sender.contentResolver
        val downloads = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = resolver.query(downloads, arrayOf("_id"), "_display_name = ?", arrayOf(filename), null)!!.use {
            assertEquals(1, it.count)
            assertTrue(it.moveToFirst())
            android.content.ContentUris.withAppendedId(downloads, it.getLong(0))
        }
        try {
            val fresh = context()
            val manual = TvBackupFiles.importDocument(fresh, uri, password)
            assertEquals(subscription.id, manual.snapshot.subscriptions.getJSONObject(0).getString("id"))
            assertTrue(TvBackupFiles.findNewest(fresh, password).source.endsWith(filename))
            assertEquals(1, PhantomBackup.restore(fresh, manual.snapshot))
            assertEquals(listOf(subscription), SubscriptionStore(fresh).read())
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
