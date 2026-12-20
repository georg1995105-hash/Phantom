package xyz.wraithnet.phantom.service

import xyz.wraithnet.phantom.data.TrafficBytes

/**
 * Armed only by sustained one-way XHTTP traffic in a verified session.
 * The first unsuccessful round requests normal reconciliation. A second
 * failure can request a single protected restart under the service mutex.
 */
internal class StallRecovery {
    private var armedAt: Long? = null
    private var firstFailure: Long? = null
    private var lastAttempt: Long? = null

    fun cancel() {
        armedAt = null
        firstFailure = null
    }

    fun onTraffic(delta: TrafficBytes?, xhttpTx: Boolean, busy: Boolean) {
        if (busy || delta == null || delta.download > 0 || (delta.upload > 0 && !xhttpTx)) cancel()
    }

    val pending get() = armedAt != null

    fun arm(now: Long) {
        cancel()
        // The cooldown survives worker replacement, STOP and network changes.
        if (lastAttempt?.let { now - it < 900_000L } != true) armedAt = now
    }

    fun afterRound(now: Long, allFailed: Boolean, eligible: Boolean, quiet: Boolean): Boolean {
        val start = armedAt ?: return false
        if (!eligible || !allFailed || now - start !in 0L..90_000L) {
            cancel()
            return false
        }
        val first = firstFailure
        if (first == null) {
            if (quiet) firstFailure = now else cancel()
            return false
        }
        cancel()
        // A periodic quiet verification cannot trigger a restart.
        if (quiet || now - first < 15_000L) return false
        lastAttempt = now
        return true
    }
}
