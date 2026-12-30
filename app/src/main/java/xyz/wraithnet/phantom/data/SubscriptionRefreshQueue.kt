package xyz.wraithnet.phantom.data

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** The UI and WorkManager share the app process. Keep a slot for interactive work
 * outside the background pool and never fetch one owner twice concurrently. */
internal class SubscriptionRefreshQueue(parallelism: Int = 2) {
    companion object {
        val shared = SubscriptionRefreshQueue()
    }

    private val slots = Semaphore(parallelism)
    private val active = mutableSetOf<String>()
    private val waiting = mutableMapOf<String, Any>()

    suspend fun run(id: String, automatic: Boolean, refresh: suspend () -> Unit): Boolean {
        val ticket = Any()
        synchronized(active) {
            if (id in active || (automatic && id in waiting)) return false
            if (automatic) waiting[id] = ticket else {
                // A manual refresh preempts only queued work, never an active request.
                waiting.remove(id)
                active.add(id)
            }
        }
        try {
            if (!automatic) {
                refresh()
                return true
            }
            return slots.withPermit {
                synchronized(active) {
                    if (waiting[id] !== ticket) return@withPermit false
                    waiting.remove(id)
                    active.add(id)
                }
                try {
                    refresh()
                    true
                } finally {
                    synchronized(active) { active.remove(id) }
                }
            }
        } finally {
            synchronized(active) {
                if (!automatic) active.remove(id)
                if (waiting[id] === ticket) waiting.remove(id)
            }
        }
    }
}
