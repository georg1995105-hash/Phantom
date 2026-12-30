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
    private data class Upload(val time: Long, val bytes: Long, val xhttp: Boolean)
    private val recent = java.util.ArrayDeque<Upload>()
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
        }
        while (recent.isNotEmpty() && now - recent.first.time > 30_000L)
            sent -= recent.removeFirst().bytes
        val bytes = delta.upload.coerceAtMost(PhysicalHandoverPolicy.TRANSFER_BYTES)
        recent.addLast(Upload(now, bytes, xhttpTx))
        xhttpOnly = recent.all { it.xhttp }
        sent += bytes
        lastUpload = now
        if (busy || now - checkNotNull(firstUpload) < 12_000L || lastCheck?.let { now - it < 90_000L } == true) return false
        lastCheck = now
        return true
    }
}

/**
 * Diagnostic only. One aggregate downlink must not erase a silent upload on
 * another outbound. No per-flow information or provider tag leaves the worker.
 * These hints may request a single HTTPS observation, never a recovery round.
 */
internal class UploadResponseWatch {
    private class Send(val first: Long, var last: Long, var bytes: Long)
    private val pending = mutableMapOf<String, Send>()
    private var lastProbe: Long? = null

    fun sample(deltas: Map<String, TrafficBytes>?, total: TrafficBytes?, now: Long): Boolean {
        if (deltas == null || total == null) {
            pending.clear()
            return false
        }
        // Never diagnose an interval spent asleep or without counter samples.
        pending.entries.removeAll { now - it.value.last !in 0L..45_000L }
        var signal = false
        for ((tag, delta) in deltas) {
            if (delta.download > 0) {
                pending.remove(tag)
                continue
            }
            if (delta.upload <= 0) continue
            val send = pending.getOrPut(tag) { Send(now, now, 0) }
            send.bytes = (send.bytes + delta.upload.coerceAtMost(PhysicalHandoverPolicy.TRANSFER_BYTES))
                .coerceAtMost(PhysicalHandoverPolicy.TRANSFER_BYTES)
            send.last = now
            // The aggregate detector already covers small writes without other downloads.
            if (total.download > 0 && send.bytes < PhysicalHandoverPolicy.TRANSFER_BYTES &&
                now - send.first >= 12_000L) signal = true
        }
        // Wait until writes stop. A large request body need not receive a reply mid-send.
        if (pending.values.any { it.bytes >= PhysicalHandoverPolicy.TRANSFER_BYTES && now - it.last >= 12_000L })
            signal = true
        if (!signal) return false
        pending.clear()
        if (lastProbe?.let { now - it < 90_000L } == true) return false
        lastProbe = now
        return true
    }
}
