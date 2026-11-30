package xyz.wraithnet.phantom.service

/** Event-driven recovery has a finite quiet window, never a permanent polling loop. */
internal object VpnReconnectPolicy {
    private val delays = longArrayOf(15_000L, 45_000L, 120_000L, 300_000L)
    val maxAttempts: Int get() = delays.size
    fun delayMs(attempt: Int, epoch: Long): Long? = delays.getOrNull(attempt)
        ?.plus((epoch and 511L))
}
