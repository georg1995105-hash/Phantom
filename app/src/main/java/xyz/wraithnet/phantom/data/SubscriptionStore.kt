package xyz.wraithnet.phantom.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class UnreadableSubscriptions(cause: Throwable?) : IllegalStateException(
    "Хранилище подписок повреждено или ключ недоступен. Перезапустите устройство и повторите попытку. Данные не удалены.", cause)

class SubscriptionStore(context: Context) {
    private val recoveryDirectory = java.io.File(context.noBackupFilesDir, "subscription-recovery")
    private val prefs = context.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)

    private val settings = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
    private val cipher = SubscriptionCipher(context)

    companion object {
        // The UI and WorkManager run in the app process. A shared process-wide lock
        // protects their read-modify-write operations and durable rollback snapshot.
        private val lock = Any()
        private const val PICKS = "subscription_picks"
        private const val CURRENT = "subscriptions"
        private const val PREVIOUS = "subscriptions_previous"
        private const val RESTORE_ID = "pending_restore_id"
        private const val COMMITTED_ID = "committed_restore_id"
        private const val STAGED = "restore_stage_"
        private val providerKey = Regex("provider_hwid_[a-zA-Z0-9_-]{43}")
    }

    private fun commitValues(values: Map<String, String?>, message: String) =
        DurablePreferences.write(prefs,
            if (CURRENT in values && PICKS !in values) values + (PICKS to null) else values, message)

    // Only ciphertext and the existing device bindings go into the staging area.
    // The settings file is the commit point. Promotion and cleanup are one disk
    // write, so an interrupted promotion can safely be repeated by any reader.
    private fun recoverPendingLocked() {
        val token = prefs.getString(RESTORE_ID, null) ?: return
        val committed = settings.getString(COMMITTED_ID, null) == token
        // A failed settings commit AND failed rollback may leave the in-memory
        // token older than disk. Wait for a confirmed synchronous write before
        // discarding the only recoverable copy. On failure keep staging intact.
        if (!committed) check(settings.edit().commit()) { "Не удалось подтвердить откат настроек" }
        val update = mutableMapOf<String, String?>(RESTORE_ID to null)
        for ((key, value) in prefs.all) {
            if (!key.startsWith(STAGED)) continue
            val target = key.removePrefix(STAGED)
            check(target == CURRENT || target == PREVIOUS || target == "device_id" || providerKey.matches(target))
            if (committed) update[target] = value as String
            update[key] = null
        }
        check(!committed || (CURRENT in update && PREVIOUS in update))
        commitValues(update, "Не удалось завершить восстановление подписок")
    }

    // Legacy backup identity. Never send this value directly in a request.
    internal fun deviceId(): String = synchronized(lock) {
        recoverPendingLocked()
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            commitValues(mapOf("device_id" to it), "Не удалось сохранить ID устройства")
        }
    }

    fun deviceId(source: String): String = synchronized(lock) {
        recoverPendingLocked()
        val key = requireNotNull(ProviderIdentity.key(source)) { "Некорректный адрес подписки" }
        prefs.getString(key, null)?.let { return@synchronized it }
        // Only origins already in the pre-upgrade collection may retain an old binding.
        val legacy = prefs.getString("device_id", null)?.takeIf {
            readLocked().any { item -> ProviderIdentity.key(item.source) == key }
        }
        val value = legacy ?: UUID.randomUUID().toString()
        commitValues(mapOf(key to value), "Не удалось сохранить ID устройства")
        value
    }

    private fun decode(json: String): List<Subscription> {
        val plain = cipher.decrypt(json)
        // Stored legacy collections may be larger than today's import budget.
        // Bound recursive structure without silently dropping those records.
        JsonInputBudget.validate(plain, maxChars = plain.length, maxStringChars = plain.length,
            maxValues = Int.MAX_VALUE)
        val array = JSONArray(plain)
        return buildList {
            for (i in 0 until array.length()) add(fromJson(array.getJSONObject(i)))
        }
    }

    /** Do not silently turn malformed saved subscriptions into an empty list. */
    private fun readLocked(): List<Subscription> {
        recoverPendingLocked()
        val current = prefs.getString(CURRENT, null)
        val previous = prefs.getString(PREVIOUS, null)
        if (current == null && previous == null) return emptyList()
        val decoded = current?.let { runCatching { decode(it) } }
        if (decoded?.isSuccess == true) {
            val active = requireNotNull(current)
            if (!SubscriptionCipher.isEncrypted(active)) {
                val values = mutableMapOf(CURRENT to cipher.protectSnapshot(active))
                // Preserve an unreadable older snapshot verbatim. It must never
                // prevent protecting a valid current snapshot.
                if (previous != null && !SubscriptionCipher.isEncrypted(previous) &&
                    runCatching { decode(previous) }.isSuccess) {
                    values[PREVIOUS] = cipher.protectSnapshot(previous)
                }
                commitValues(values, "Не удалось защитить сохранённые подписки")
            }
            val base = decoded.getOrThrow()
            val picks = prefs.getString(PICKS, null) ?: return base
            // A damaged optional selection cannot make an authenticated subscription unreadable.
            return runCatching { SubscriptionPicks.applyTo(base, cipher.decrypt(picks)) }.getOrDefault(base)
        }
        val recovered = previous?.let { runCatching { decode(it) } }
        if (recovered?.isSuccess == true) {
            val fallback = requireNotNull(previous)
            val protected = if (SubscriptionCipher.isEncrypted(fallback)) fallback
                else cipher.protectSnapshot(fallback)
            commitValues(mapOf(CURRENT to protected), "Не удалось восстановить предыдущие подписки")
            return recovered.getOrThrow()
        }
        throw UnreadableSubscriptions(decoded?.exceptionOrNull() ?: recovered?.exceptionOrNull())
    }

    fun read(): List<Subscription> = synchronized(lock) { readLocked() }

    internal fun backupSnapshot(): Pair<String, String?> {
        val (records, device, bindings) = backupRecords()
        return JSONArray(records.map { backupJson(it, bindings) }).toString() to device
    }

    internal fun backupRecords() = synchronized(lock) {
        val records = readLocked()
        val legacy = prefs.getString("device_id", null)
        val bindings = records.mapNotNull { ProviderIdentity.key(it.source) }.distinct()
            .associateWith { prefs.getString(it, legacy) }
        Triple(records, legacy, bindings)
    }

    internal fun backupJson(item: Subscription, bindings: Map<String, String?>): JSONObject =
        toJson(item).apply { ProviderIdentity.key(item.source)?.let { put("providerHwid", bindings[it]) } }

    internal fun backupJson(item: Subscription): JSONObject = toJson(item)

    /** Original bytes are kept before the explicitly chosen unreadable-store recovery. */
    private fun quarantine(values: Map<String, String?>) {
        check(recoveryDirectory.isDirectory || recoveryDirectory.mkdirs()) {
            "Не удалось сохранить исходные данные для восстановления"
        }
        val target = java.io.File(recoveryDirectory, "${System.currentTimeMillis()}-${UUID.randomUUID()}.json")
        val atomic = android.util.AtomicFile(target)
        val output = atomic.startWrite()
        try {
            val raw = JSONObject().apply {
                values.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
            }.toString().toByteArray(Charsets.UTF_8)
            output.write(raw)
            atomic.finishWrite(output)
            check(target.readBytes().contentEquals(raw)) { "Не удалось проверить сохранение исходных данных" }
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
    }

    // Explicit confirmation only. A transient failure must never reset a
    // collection that has become readable since the dialog was opened.
    internal fun startFreshAfterFailure() {
        restoreBackup(JSONArray(), null, recoverUnreadableStore = true, onlyIfUnreadable = true) {
            putAll(VpnResumeProfile.cleared + mapOf(
                "selected_server_id" to null, "selected_subscription_id" to null, "pinned_sub_id" to null))
        }
    }

    /** Roll back reported settings/write failures; recovery never deletes existing keys. */
    internal fun restoreBackup(incoming: JSONArray, deviceId: String?,
        recoverUnreadableStore: Boolean = false,
        exportSettings: JSONObject = JSONObject(),
        onlyIfUnreadable: Boolean = false,
        saveSettings: MutableMap<String, Any?>.() -> Unit): List<Subscription> = synchronized(lock) {
        recoverPendingLocked()
        val before = mutableMapOf(CURRENT to prefs.getString(CURRENT, null),
            PREVIOUS to prefs.getString(PREVIOUS, null), "device_id" to prefs.getString("device_id", null))
        before[PICKS] = prefs.getString(PICKS, null)
        var unreadable = false
        val current = try { readLocked() } catch (failure: UnreadableSubscriptions) {
            if (!recoverUnreadableStore) throw failure
            unreadable = true
            emptyList()
        }
        if (onlyIfUnreadable && !unreadable) return@synchronized current
        val merged = PhantomBackup.merge(JSONArray(current.map(::toJson)), incoming)
        PhantomBackup.verifyDeviceId(deviceId)
        // Preserve the local device binding when merging a second backup from another device.
        // On a fresh install an eager first-party lookup may have allocated an unused UUID.
        val existing = current.mapNotNull { ProviderIdentity.key(it.source) }.toSet()
        val bindings = mutableMapOf<String, String>()
        existing.forEach { key -> prefs.getString(key, before["device_id"])?.let { bindings[key] = it } }
        for (index in 0 until incoming.length()) {
            val record = incoming.getJSONObject(index)
            val key = ProviderIdentity.key(record.getString("source")) ?: continue
            if (key !in bindings) {
                val id = record.optString("providerHwid").takeIf(String::isNotBlank) ?: deviceId
                    ?: prefs.getString(key, null) ?: UUID.randomUUID().toString()
                bindings[key] = id
            }
        }
        for (index in 0 until merged.length()) {
            val item = merged.getJSONObject(index)
            val key = ProviderIdentity.key(item.getString("source"))
            if (key != null && key in bindings) {
                val updated = JSONObject(item.toString()).put("providerHwid", bindings[key])
                merged.put(index, updated)
            }
        }
        PhantomBackupArchive.requireExportable(merged, exportSettings, deviceId ?: before["device_id"])
        val decoded = decode(merged.toString())
        // Preserve the exact old bytes before the user-selected recovery creates
        // a separate key. No existing alias is deleted or reset.
        bindings.keys.forEach { key -> before[key] = prefs.getString(key, null) }
        if (unreadable) quarantine(before)
        val encrypted = if (unreadable) cipher.encryptForRecovery(merged.toString())
            else cipher.protectSnapshot(merged.toString())
        check(decode(encrypted) == decoded) { "Не удалось проверить восстановленную копию" }
        val values = mutableMapOf<String, String?>(CURRENT to encrypted)
        // A successful restore commits a new set of owners. Recovery may use
        // earlier profiles only for the same ID and source. New or replaced
        // owners must remain present, including on a previously empty device.
        // merge preserves slots even for legacy records with non-unique IDs.
        val fallback = decoded.mapIndexed { index, restored ->
            current.getOrNull(index)?.takeIf {
                it.id == restored.id && it.source == restored.source
            } ?: restored
        }
        values[PREVIOUS] = if (fallback == decoded) encrypted
            else cipher.protectSnapshot(JSONArray(fallback.map(::toJson)).toString())
        bindings.forEach { (key, id) ->
            values[key] = id
        }
        deviceId?.let { values["device_id"] = it }
        val token = UUID.randomUUID().toString()
        val preferences = mutableMapOf<String, Any?>().apply(saveSettings)
        preferences[COMMITTED_ID] = token
        commitValues(values.mapKeys { STAGED + it.key } + (RESTORE_ID to token),
            "Не удалось сохранить подписки")
        try {
            DurablePreferences.write(settings, preferences)
        } catch (failure: Exception) {
            runCatching { recoverPendingLocked() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        recoverPendingLocked()
        decoded
    }

    fun observeChanges(onChange: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == CURRENT || key == PICKS) onChange()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // A pick changes no server material. Commit just the authenticated selection.
    // The next collection write incorporates it and clears PICKS in the same commit.
    internal fun select(owner: Subscription, server: ServerProfile): List<Subscription> = synchronized(lock) {
        val current = readLocked()
        val updated = SubscriptionPicks.select(current, owner, server)
        if (updated !== current) {
            val encoded = SubscriptionPicks.encode(updated)
            commitValues(mapOf(PICKS to cipher.protectSnapshot(encoded)), "Не удалось сохранить выбор сервера")
        }
        updated
    }

    private fun writeLocked(items: List<Subscription>, previous: List<Subscription>) {
        // Both callers have already authenticated/read the current snapshot under
        // this same lock. Do not decrypt and parse the whole collection again for
        // each country tap, or serialize an unchanged selection at all.
        if (items == previous) return
        val json = JSONArray(items.map(::toJson)).toString()
        val old = prefs.getString(CURRENT, null)
        val oldPlain = old?.let(cipher::decrypt)
        if (oldPlain == json && !prefs.contains(PICKS)) return
        CollectionBudget.requireMutation(previous, items, Utf8Size.of(json),
            oldPlain?.let(Utf8Size::of) ?: 0L)
        val protected = cipher.protectSnapshot(json)
        // The receiving phone/TV may acknowledge the import only after a
        // full reader can reconstruct the collection.
        check(decode(protected).size == items.size) { "Не удалось проверить сохранение подписок" }
        val values = mutableMapOf<String, String?>(CURRENT to protected)
        val owners = items.associate { it.id to it.source }
        val removed = previous.filter { owners[it.id] != it.source }
        if (old != null) {
            // Deletion and URL replacement are final even if CURRENT later becomes
            // unreadable. Keep the prior version of all surviving owners and picks.
            values[PREVIOUS] = if (removed.isNotEmpty() || prefs.contains(PICKS)) {
                val survivors = previous.filter { owners[it.id] == it.source }
                cipher.protectSnapshot(JSONArray(survivors.map(::toJson)).toString())
            } else if (SubscriptionCipher.isEncrypted(old)) old else cipher.protectSnapshot(old)
        }
        commitValues(values, "Не удалось сохранить подписки")
        // A deleted owner is not a valid recovery target. Resume also checks live membership,
        // so an interrupted cleanup or a racing IPC write cannot authorize a stale snapshot.
        if (removed.isNotEmpty()) forgetDeletedProfile(removed)
    }

    private fun forgetDeletedProfile(removed: List<Subscription>) {
        val owner = settings.getString(VpnResumeProfile.OWNER, null)
        val ref = settings.getString("vpn_last_profile_ref", null)
        val legacy = settings.getString("vpn_last_profile", null)
        val forgotten = if (owner != null) removed.any { it.id == owner }
        else removed.any { sub -> sub.servers.any {
            it.raw == legacy || (ref != null && ActiveVpnSubscriptionProxy.digestForProfile(it.raw) == ref)
        } }
        if (forgotten) settings.edit().apply {
            VpnResumeProfile.cleared.keys.forEach { remove(it) }
        }.apply()
    }

    fun write(items: List<Subscription>) = synchronized(lock) {
        writeLocked(items, readLocked())
    }

    fun update(transform: (List<Subscription>) -> List<Subscription>): List<Subscription> =
        synchronized(lock) {
            val current = readLocked()
            val updated = transform(current)
            writeLocked(updated, current)
            updated
        }

    private fun toJson(item: Subscription) = JSONObject().apply {
        put("id", item.id); put("title", item.title); put("source", item.source)
        put("updatedAt", item.updatedAt); put("interval", item.updateIntervalSeconds)
        item.uploadBytes?.let { put("uploadBytes", it) }
        item.downloadBytes?.let { put("downloadBytes", it) }
        item.totalBytes?.let { put("totalBytes", it) }
        item.expiresAt?.let { put("expiresAt", it) }
        item.customTitle?.let { put("customTitle", it) }
        item.customIntervalSeconds?.let { put("customIntervalSeconds", it) }
        item.selectedServerId?.let { put("selectedServerId", it) }
        item.announcement?.let { put("announcement", it) }
        item.supportUrl?.let { put("supportUrl", it) }
        item.webPageUrl?.let { put("webPageUrl", it) }
        item.accountTitle?.let { put("accountTitle", it) }
        put("servers", JSONArray(item.servers.map { server -> JSONObject().apply {
            put("id", server.id); put("name", server.name); put("scheme", server.scheme)
            put("address", server.address); put("port", server.port ?: JSONObject.NULL)
            put("raw", server.raw); put("flag", server.countryFlag)
        } }))
    }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    private fun fromJson(item: JSONObject): Subscription = Subscription(
        id = item.getString("id"), title = item.getString("title"), source = item.getString("source"),
        updatedAt = item.optLong("updatedAt"), updateIntervalSeconds = item.optLong("interval", 3600),
        uploadBytes = item.optLongOrNull("uploadBytes"), downloadBytes = item.optLongOrNull("downloadBytes"),
        totalBytes = item.optLongOrNull("totalBytes"), expiresAt = item.optLongOrNull("expiresAt"),
        customTitle = item.optString("customTitle").takeIf { it.isNotBlank() },
        customIntervalSeconds = item.optLongOrNull("customIntervalSeconds"),
        selectedServerId = item.optString("selectedServerId").takeIf { it.isNotBlank() },
        announcement = item.optString("announcement").takeIf { it.isNotBlank() },
        supportUrl = item.optString("supportUrl").takeIf { it.isNotBlank() },
        webPageUrl = item.optString("webPageUrl").takeIf { it.isNotBlank() },
        accountTitle = item.optString("accountTitle").takeIf { it.isNotBlank() },
        servers = buildList {
            val array = item.optJSONArray("servers") ?: JSONArray()
            for (i in 0 until array.length()) {
                val server = array.getJSONObject(i)
                add(ServerProfile(server.getString("id"), server.getString("name"), server.getString("scheme"),
                    server.optString("address"), server.optInt("port").takeIf { it > 0 }, server.getString("raw"), server.optString("flag")))
            }
        }
    )
}
