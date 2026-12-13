package xyz.wraithnet.phantom.service

/** Observed payload throughput, not a link capacity estimate. One active pool in RAM only. */
internal class AutomaticRates {
    data class Sample(val tag: String, val bytesPerSecond: Long)

    private data class Observation(val time: Long, val speed: Long)
    private val byTag = mutableMapOf<String, MutableList<Observation>>()
    private var skipFirst = true

    fun clear() {
        byTag.clear()
        // The worker may have counted bytes on both sides of a network handover.
        skipFirst = true
    }

    fun record(sample: Sample?, now: Long) {
        if (sample == null) return
        if (skipFirst) {
            skipFirst = false
            return
        }
        val values = byTag.getOrPut(sample.tag) { mutableListOf() }
        if (values.size == 3) values.removeAt(0)
        values.add(Observation(now, sample.bytesPerSecond))
    }

    /** Three recent active intervals prevent a single large burst from deciding the route. */
    fun estimates(now: Long): Map<String, Long> = buildMap {
        for ((tag, values) in byTag) {
            if (values.size == 3 && now - values.first().time in 0L..300_000L)
                put(tag, values.map { it.speed }.sorted()[1])
        }
    }

    companion object {
        /** Use the same read as the UI. Never consume a second native delta. */
        fun measure(report: String, tags: Set<String>, totalDown: Long, elapsedMs: Long): Sample? {
            if (tags.size != 4 || elapsedMs !in 1_000L..20_000L || totalDown < 256 * 1024L) return null
            for (entry in report.split(';')) {
                val parts = entry.split(',')
                if (parts.size != 3 || parts[1] != "downlink" || parts[0] !in tags) continue
                val bytes = parts[2].toLongOrNull() ?: return null
                // Ignore overlapping transfers on multiple exits, DNS and observer chatter.
                if (bytes in (totalDown - totalDown / 10)..totalDown)
                    return Sample(parts[0], (bytes.toDouble() * 1000 / elapsedMs).toLong())
            }
            return null
        }
    }
}
