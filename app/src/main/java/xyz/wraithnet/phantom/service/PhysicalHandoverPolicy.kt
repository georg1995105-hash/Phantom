package xyz.wraithnet.phantom.service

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
