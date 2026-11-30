package xyz.wraithnet.phantom.data

import android.content.SharedPreferences

/** SharedPreferences updates its memory map even if its disk commit fails. */
internal object DurablePreferences {
    private val lock = Any()

    /** Null removes only that key. Callers keep their read/modify/write lock. */
    fun write(prefs: SharedPreferences, values: Map<String, Any?>,
        message: String = "Не удалось сохранить настройки") = synchronized(lock) {
        val all = prefs.all
        val previous = values.keys.associateWith { all[it] }
        fun editor(snapshot: Map<String, Any?>) = prefs.edit().apply {
            snapshot.forEach { (key, value) -> when (value) {
                null -> remove(key)
                is String -> putString(key, value)
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is Set<*> -> {
                    require(value.all { it is String })
                    putStringSet(key, value.filterIsInstance<String>().toSet())
                }
                else -> error("Неподдерживаемый тип настройки")
            } }
        }
        try {
            check(editor(values).commit()) { message }
        } catch (failure: Exception) {
            try {
                if (!editor(previous).commit()) failure.addSuppressed(
                    IllegalStateException("Не удалось подтвердить откат настроек"))
            } catch (rollback: Exception) { failure.addSuppressed(rollback) }
            throw failure
        }
    }
}
