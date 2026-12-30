package xyz.wraithnet.phantom.service

import xyz.wraithnet.phantom.data.TrafficBytes

/** A bounded search within ONE configured node; it never selects another profile. */
internal object EndpointCandidatePolicy {
    const val MAX_ATTEMPTS = 4

    /** Call only for a proven candidate and the still-current, unconfirmed worker. */
    fun mayReplace(replies: List<Result<Long>>, verifying: Boolean, before: TrafficBytes?, after: TrafficBytes?): Boolean =
        !verifying && replies.size >= 2 && replies.none { (it.getOrNull() ?: -1L) > 0L } &&
            PhysicalHandoverPolicy.quiet(before, after)

    fun ordered(answers: List<String>): List<String> {
        val distinct = answers.distinct()
        val v4 = distinct.filterNot { ':' in it }
        val v6 = distinct.filter { ':' in it }
        // Native prefer_ipv4 normally already tried the first A record. Prefer
        // an alternative, but retain that address because its failure may have
        // been transient. Interleaving keeps AAAA in the small probe budget.
        val rotated4 = if (v4.size > 1) v4.drop(1) + v4.first() else v4
        val families = if (v4.size == 1 && v6.isNotEmpty()) listOf(v6, rotated4)
            else listOf(rotated4, v6)
        return buildList {
            for (index in 0 until maxOf(v4.size, v6.size)) {
                families.forEach { family -> family.getOrNull(index)?.let(::add) }
            }
        }
    }

    fun remaining(answers: List<String>, attempted: Set<String>, active: String?): List<String> =
        ordered(answers).filter { it != active && it !in attempted }
            .take((MAX_ATTEMPTS - attempted.size).coerceAtLeast(0))

    /** Exactly one alternate per quiet tick, including previously failed peers. */
    fun nextQuiet(answers: List<String>, active: String?, previous: String?): String? {
        val candidates = ordered(answers).filter { it != active }
        if (candidates.isEmpty()) return null
        val before = previous?.let { candidates.indexOf(it) } ?: -1
        return candidates[(before + 1) % candidates.size]
    }
}
