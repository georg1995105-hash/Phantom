package xyz.wraithnet.phantom.data

import org.json.JSONObject

internal object SubscriptionPicks {
    fun select(current: List<Subscription>, owner: Subscription, server: ServerProfile): List<Subscription> {
        val index = current.indexOfFirst { it.id == owner.id && it.source == owner.source }
        require(index >= 0 && current[index].servers.any { it.id == server.id && it.raw == server.raw }) {
            "Список серверов изменился. Выберите сервер ещё раз."
        }
        if (current[index].selectedServerId == server.id) return current
        return current.toMutableList().apply { set(index, current[index].copy(selectedServerId = server.id)) }
    }

    fun encode(items: List<Subscription>): String = JSONObject().apply {
        items.forEach { item -> item.selectedServerId?.let { put(item.id, it) } }
    }.toString()

    fun applyTo(items: List<Subscription>, json: String): List<Subscription> {
        val saved = JSONObject(json)
        return items.map { item ->
            val id = saved.optString(item.id)
            if (id.isEmpty() || id == item.selectedServerId || item.servers.none { it.id == id }) item
            else item.copy(selectedServerId = id)
        }
    }
}
