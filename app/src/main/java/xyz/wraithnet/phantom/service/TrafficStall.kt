package xyz.wraithnet.phantom.service

import xyz.wraithnet.phantom.data.TrafficBytes

/** An idle tunnel or one lost packet is not an outage. Only request a live
 * HTTPS check after sustained one-way activity. Never authorise a restart. */
internal class TrafficStall {
    private var firstUpload: Long? = null
    private var lastUpload = 0L
    private var lastCheck: Long? = null

    // A server may legitimately send nothing until it has the complete request.
    // Count small writes across samples, including while a probe is pending.
    private val recent = java.util.ArrayDeque<Pair<Long, Long>>()
    private var sent = 0L
    val busy get() = sent >= PhysicalHandoverPolicy.TRANSFER_BYTES

    var xhttpOnly = false
        private set

    fun needsCheck(delta: TrafficBytes?, now: Long, xhttpTx: Boolean = false): Boolean {
        if (delta == null || delta.download > 0 || delta.upload == 0L) {
            firstUpload = null
            recent.clear()
            sent = 0L
            xhttpOnly = false
            return false
        }
        if (firstUpload == null || now - lastUpload > 30_000L) {
            firstUpload = now
            recent.clear()
            sent = 0L
            xhttpOnly = true
        }
        xhttpOnly = xhttpOnly && xhttpTx
        while (recent.isNotEmpty() && now - recent.first.first > 30_000L)
            sent -= recent.removeFirst().second
        val bytes = delta.upload.coerceAtMost(PhysicalHandoverPolicy.TRANSFER_BYTES)
        recent.addLast(now to bytes)
        sent += bytes
        lastUpload = now
        if (busy || now - checkNotNull(firstUpload) < 12_000L || lastCheck?.let { now - it < 90_000L } == true) return false
        lastCheck = now
        return true
    }
}
