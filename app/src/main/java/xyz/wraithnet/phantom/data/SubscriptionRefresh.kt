package xyz.wraithnet.phantom.data

import android.content.Context
import java.net.SocketTimeoutException
import kotlinx.coroutines.withTimeoutOrNull
import xyz.wraithnet.phantom.service.PhantomVpnService
import xyz.wraithnet.phantom.service.VpnRuntimeBridge

internal object SubscriptionRefresh {
    // Primary download, optional JSON negotiation and parsing share one deadline.
    suspend fun <T : Any> withBudget(manual: Boolean, timeoutMs: Long = 15_000L, block: suspend () -> T): T {
        if (!manual) return block()
        return withTimeoutOrNull(timeoutMs) { block() } ?: throw SocketTimeoutException()
    }

    fun currentRoute(context: Context): ActiveVpnSubscriptionProxy.Route? {
        val state = VpnRuntimeBridge.snapshot(context)
        check(state.available && !state.blocking) { "VPN сменился во время обновления" }
        return route(context, state.status, state.profileDigest, state.connectedSince)
    }

    fun requireCurrent(context: Context, expected: ActiveVpnSubscriptionProxy.Route?) {
        check(currentRoute(context) == expected) { "VPN сменился во время обновления" }
    }

    /** The running session owns its credentials even after its subscription rotates.
     * Only a confirmed idle state permits a direct manual download. */
    fun route(context: Context, status: String, digest: String?, since: Long): ActiveVpnSubscriptionProxy.Route? {
        val live = VpnRuntimeBridge.snapshot(context)
        val idle = setOf(PhantomVpnService.STATUS_DISCONNECTED, PhantomVpnService.STATUS_ERROR)
        check(live.available && !live.blocking) { "VPN сменился во время обновления" }
        if (status in idle && live.status in idle && live.profileDigest == null && digest == null) return null
        check(PhantomVpnService.isTunnelActive(status) && live.running &&
            since > 0L && live.connectedSince == since && digest != null && live.profileDigest == digest) {
            "VPN сменился во время обновления"
        }
        val route = VpnRuntimeBridge.routeForDigest(context, digest)
            ?: error("VPN сменился во время обновления")
        // A reconnect can publish new credentials for the same profile.
        val confirmed = VpnRuntimeBridge.snapshot(context)
        check(confirmed.available && !confirmed.blocking && confirmed.running &&
            confirmed.connectedSince == since && confirmed.profileDigest == digest) {
            "VPN сменился во время обновления"
        }
        return route
    }
}
