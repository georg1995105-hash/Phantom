package xyz.wraithnet.phantom.service

/** The VPN process owns the requested state; a stale SystemUI snapshot must never toggle it. */
internal object QuickTileCommandPolicy {
    fun shouldStop(requested: Boolean, hasExplicitCommand: Boolean, active: Boolean, starting: Boolean,
        failed: Boolean = false, startPending: Boolean = false): Boolean = when {
        // An unsuccessful start can still request bounded retries, but the tile says Off.
        // One tap should start again, while a second rapid tap must cancel that new START.
        failed && !active && !starting && !startPending -> false
        hasExplicitCommand -> requested
        else -> active || starting
    }

    /** A failed IPC read is not a reason to disable a user-operated tile. */
    fun displayedActive(available: Boolean, running: Boolean, blocking: Boolean, starting: Boolean): Boolean =
        available && (running || blocking || starting)
}
