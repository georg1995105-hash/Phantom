package xyz.wraithnet.phantom.data

/** One collection contract, not a smaller export-only limit. Never truncate records. */
internal object CollectionBudget {
    const val MAX_SUBSCRIPTIONS = 2000
    const val MAX_SERVERS = 50_000
    const val MAX_SERIALIZED_BYTES = 32L * 1024 * 1024

    fun requireMutation(previous: List<Subscription>, next: List<Subscription>, serializedBytes: Long,
        previousSerializedBytes: Long) {
        require(next.size <= maxOf(MAX_SUBSCRIPTIONS, previous.size)) {
            "Достигнут предел коллекции: $MAX_SUBSCRIPTIONS подписок. Сохраните резервную копию перед добавлением новых."
        }
        val oldCount = previous.sumOf { it.servers.size.toLong() }
        val nextCount = next.sumOf { it.servers.size.toLong() }
        require(nextCount <= maxOf(MAX_SERVERS.toLong(), oldCount)) {
            "Достигнут предел коллекции: $MAX_SERVERS серверов"
        }
        // Existing larger collections stay readable/exportable, and can be
        // reduced. Do not grow them further through repeated imports.
        require(serializedBytes <= maxOf(MAX_SERIALIZED_BYTES, previousSerializedBytes)) {
            "Коллекция слишком большая. Сохраните резервную копию и удалите ненужные подписки."
        }
    }
}
