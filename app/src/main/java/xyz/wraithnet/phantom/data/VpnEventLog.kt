package xyz.wraithnet.phantom.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local bounded diagnostic history. Never stores share links, passwords,
 * subscription URLs, private keys, IP payloads or complete Xray configs.
 */
object VpnEventLog {
    private const val PREFS = "phantom_diagnostics"
    private const val KEY = "recent_events"
    private const val LIMIT = 40

    data class Entry(val timeMillis: Long, val state: String, val reason: String)

    @Synchronized
    fun record(context: Context, state: String, message: String = "") {
        val safeState = when (state) {
            "connected" -> "Подключено"
            "starting" -> "Подключение"
            "disconnected" -> "Отключено"
            "error" -> "Ошибка"
            "ping" -> "Проверка пинга"
            "transport" -> "Проверка связи"
            "degraded" -> "Связь не подтверждена"
            "storage" -> "Хранилище VPN"
            "endpoint" -> "Адрес сервера"
            "update" -> "Загрузка обновления"
            else -> "Событие"
        }
        val safeReason = when (state) {
            "error", "ping", "update", "transport", "storage", "endpoint" -> scrub(message)
            // Native errors may include a provider payload. Only emit fixed categories.
            "degraded" -> when {
                message.startsWith("Нет физического подключения") -> "Нет подключения к сети"
                message.startsWith("Локальный мост") -> "Локальный мост недоступен"
                message.contains("HTTPS через VPN не подтвердился") -> "Контрольные сайты не ответили через прокси"
                message.contains("трафик заблокирован", ignoreCase = true) -> "Трафик заблокирован"
                else -> ""
            }
            else -> ""
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = runCatching {
            JSONArray(prefs.getString(KEY, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val array = JSONArray()
        array.put(JSONObject().put("timestamp", System.currentTimeMillis())
            .put("state", safeState).put("reason", safeReason))
        for (i in 0 until minOf(existing.length(), LIMIT - 1)) {
            array.put(existing.optJSONObject(i))
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    // Only the main process writes this file. The VPN process can flush a stale event list.
    private const val RECOVERY = "phantom_update_diagnostic"

    fun recovery(context: Context, reason: String) {
        context.getSharedPreferences(RECOVERY, Context.MODE_PRIVATE).edit()
            .putLong("time", System.currentTimeMillis()).putString("reason", scrub(reason)).commit()
    }

    @Synchronized
    fun read(context: Context): List<Entry> = runCatching {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "[]") ?: "[]"
        val json = JSONArray(raw)
        val diagnostic = context.getSharedPreferences(RECOVERY, Context.MODE_PRIVATE)
        val last = diagnostic.getString("reason", null)?.let {
            Entry(diagnostic.getLong("time", 0), "Восстановление VPN", it)
        }
        (0 until json.length()).mapNotNull { i ->
            json.optJSONObject(i)?.let {
                Entry(it.optLong("timestamp"), it.optString("state"), it.optString("reason"))
            }
        }.plus(listOfNotNull(last)).sortedByDescending { it.timeMillis }.take(LIMIT)
    }.getOrDefault(emptyList())

    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(RECOVERY, Context.MODE_PRIVATE).edit().clear().apply()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    private fun scrub(message: String): String {
        var text = message.take(400)
        text = text.replace(Regex("""(?i)\b(?:vless|vmess|trojan|hysteria2?|hy2|tuic|anytls|ss)://\S+"""), "[ссылка скрыта]")
        text = text.replace(Regex("""(?i)\b(?:https?|wss?)://\S+"""), "[адрес скрыт]")
        text = text.replace(Regex("""(?i)\b[A-F0-9]{8}(?:-[A-F0-9]{4}){3}-[A-F0-9]{12}\b"""), "[ID скрыт]")
        text = text.replace(Regex("""(?i)(?:password|passwd|secret|token|key)\s*[=:]\s*\S+"""), "[секрет скрыт]")
        return text.take(300)
    }
}
