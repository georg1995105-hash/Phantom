package xyz.wraithnet.phantom.service

import xyz.wraithnet.phantom.data.TrafficBytes

/**
 * A default-network change is not equivalent to a crashed VPN engine.
 *
 * Android keeps the existing TUN alive. Xray/sing-box are allowed to re-dial
 * their physical sockets on the new default network without destroying that TUN.
 * Initial boot or recovery from a stopped engine still needs a fresh start.
 *
 * A failed verification can authorize one protected reload only after an
 * observed physical change. Ordinary same-network failures remain probe-only.
 */
internal object PhysicalHandoverPolicy {
    enum class Decision { IGNORE, BOOTSTRAP, PRESERVE_TUN, NETWORK_LOST }

    enum class Loss { WAIT, STALE, NOTIFY }

    // Android may report no active network between callbacks, even when the
    // same destination is about to resume. Only a committed replacement
    // supersedes the observer. The caller bounds its lifetime by WATCH_MS.
    inline fun observeLoss(target: String, committed: String?, active: String?, gone: () -> Boolean): Loss =
        when {
            committed == null -> Loss.WAIT
            committed.substringBefore('|') != target -> Loss.STALE
            active?.substringBefore('|') != target -> Loss.WAIT
            !gone() -> Loss.WAIT
            else -> Loss.NOTIFY
        }

    const val SETTLE_MS = 220L
    const val LINK_SETTLE_MS = 1_600L
    const val WATCH_MS = 20_000L

    // The fingerprint starts with Android's network id. A DNS refresh on
    // the same interface does not justify shortening the observer window.
    fun changedNetwork(before: String?, after: String?): Boolean =
        after != null && before?.substringBefore('|') != after.substringBefore('|')

    fun sampleDelay(visible: Boolean, now: Long, watchUntil: Long): Long =
        if (visible || now < watchUntil) 1_500L else 15_000L

    const val TRANSFER_BYTES = 65_536L

    // Two samples wholly on this path. Progress in either direction vetoes a destructive
    // reload, but counters (which include probes) cannot certify VPN health.
    class Progress {
        private var baseline: TrafficBytes? = null
        var observed = false
            private set
        var busy = false
            private set

        fun sample(total: TrafficBytes?) {
            val delta = baseline?.let { total?.since(it) }
            if (delta == null) {
                baseline = total
                observed = false
            } else {
                observed = true
                if (delta.upload >= TRANSFER_BYTES || delta.download >= TRANSFER_BYTES) busy = true
            }
        }
    }

    // Two fresh snapshots after all HTTPS probes have finished. Even a slow
    // ongoing upload must veto a destructive action. Missing data fails safe.
    fun quiet(before: TrafficBytes?, after: TrafficBytes?): Boolean =
        before != null && before == after

    fun shouldRetry(requested: Boolean, currentRoute: String?, pendingRoute: String?,
        epochMatches: Boolean): Boolean = requested && epochMatches &&
        currentRoute != null && currentRoute == pendingRoute

    fun decide(
        requested: Boolean,
        running: Boolean,
        currentRoute: String?,
        previousRoute: String?,
    ): Decision = when {
        !requested -> Decision.IGNORE
        currentRoute == null -> if (running && previousRoute != null) Decision.NETWORK_LOST
            else Decision.IGNORE
        currentRoute == previousRoute && running -> Decision.IGNORE
        running -> Decision.PRESERVE_TUN
        else -> Decision.BOOTSTRAP
    }
}
