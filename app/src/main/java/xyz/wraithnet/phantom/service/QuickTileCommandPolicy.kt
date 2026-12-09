package xyz.wraithnet.phantom.service

/** The VPN process owns the requested state; a stale SystemUI snapshot must never toggle it. */
internal object QuickTileCommandPolicy {
    fun shouldStop(requested: Boolean, hasExplicitCommand: Boolean, active: Boolean, starting: Boolean): Boolean =
        if (hasExplicitCommand) requested else active || starting

    /** A failed IPC read is not a reason to disable a user-operated tile. */
    fun displayedActive(available: Boolean, running: Boolean, blocking: Boolean, starting: Boolean): Boolean =
        available && (running || blocking || starting)
}
