package xyz.wraithnet.phantom.service

import java.net.InetSocketAddress
import java.net.Socket

/** Local readiness only. Connected requires a separate authenticated end-to-end egress proof. */
internal object LocalBridgeProbe {
    data class Result(val ready: Boolean, val reason: String)

    fun check(port: Int): Result {
        if (port !in 1024..65535) return Result(false, "неверный порт моста")
        return try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
            Result(true, "")
        } catch (_: Exception) { Result(false, "локальный мост не отвечает") }
    }
}
