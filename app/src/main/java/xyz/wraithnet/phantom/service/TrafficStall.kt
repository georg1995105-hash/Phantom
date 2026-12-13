package xyz.wraithnet.phantom.service

import xyz.wraithnet.phantom.data.TrafficBytes

/** An idle tunnel or one lost packet is not an outage. Only request a live
 * HTTPS check after sustained one-way activity. Never authorise a restart. */
internal class TrafficStall {
    private var firstUpload: Long? = null
    private var lastUpload = 0L
    private var lastCheck: Long? = null

    var xhttpOnly = false
        private set

    fun needsCheck(delta: TrafficBytes?, now: Long, xhttpTx: Boolean = false): Boolean {
        if (firstUpload == null || now - lastUpload > 30_000L) xhttpOnly = true
        xhttpOnly = xhttpOnly && xhttpTx
        if (delta == null || delta.download > 0 || delta.upload == 0L) {
            firstUpload = null
            xhttpOnly = false
            return false
        }
        if (now - lastUpload > 30_000L) firstUpload = null
        lastUpload = now
        val start = firstUpload ?: now.also { firstUpload = it }
        if (now - start < 12_000L || lastCheck?.let { now - it < 90_000L } == true) return false
        firstUpload = null
        lastCheck = now
        return true
    }
}
