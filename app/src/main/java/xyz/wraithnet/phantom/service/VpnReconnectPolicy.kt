package xyz.wraithnet.phantom.service

/** Native starts are finite; a live but unreachable tunnel may be probed infrequently. */
internal object VpnReconnectPolicy {
    private val delays = longArrayOf(15_000L, 45_000L, 120_000L, 300_000L)
    const val LONG_OUTAGE_DELAY_MS = 15 * 60 * 1_000L
    val maxAttempts: Int get() = delays.size
    fun delayMs(attempt: Int, epoch: Long, liveCore: Boolean = false): Long? {
        val base = delays.getOrNull(attempt) ?: if (liveCore && attempt >= delays.size)
            LONG_OUTAGE_DELAY_MS else return null
        return base + (epoch and 511L)
    }
}
