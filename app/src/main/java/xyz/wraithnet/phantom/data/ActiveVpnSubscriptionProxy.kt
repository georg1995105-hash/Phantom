package xyz.wraithnet.phantom.data

import java.security.MessageDigest
import android.content.Context
import xyz.wraithnet.phantom.service.VpnRuntimeBridge

/**
 * Local authenticated HTTP proxy attached to the *running* Xray/TUN session.
 *
 * Phantom excludes its own UID from Android VPN routing to prevent the native
 * core's physical sockets from looping back into TUN. Manual subscription
 * refreshes can nevertheless use the selected node by explicitly dialing this
 * loopback HTTP inbound. Never fall back to a direct request after proxy failure.
 *
 * No subscription URLs or credentials are persisted here.
 */
internal object ActiveVpnSubscriptionProxy {
    data class Route(val port: Int, val password: String, val profileDigest: String)

    private data class Routes(val subscription: Route, val strictEgress: Route)
    @Volatile private var active: Routes? = null

    private fun digest(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun publish(port: Int, password: String, profileRaw: String, egressPort: Int = port) {
        require(port in 1024..65535 && egressPort in 1024..65535 && password.isNotBlank() && profileRaw.isNotBlank())
        val profileDigest = digest(profileRaw)
        active = Routes(Route(port, password, profileDigest), Route(egressPort, password, profileDigest))
    }

    internal fun currentDigest(): String? = active?.subscription?.profileDigest

    fun digestForProfile(profileRaw: String): String = digest(profileRaw)

    internal fun hasRoute(): Boolean = active != null

    internal fun forDigest(profileDigest: String, strictEgress: Boolean = false): Route? =
        active?.let { if (strictEgress) it.strictEgress else it.subscription }
            ?.takeIf { it.profileDigest == profileDigest }

    fun forProfile(context: Context, profileRaw: String): Route? =
        if (profileRaw.isBlank()) null
        else VpnRuntimeBridge.routeForDigest(context, digest(profileRaw))

    fun isActive(context: Context, route: Route): Boolean =
        VpnRuntimeBridge.isActive(context, route)

    fun forProfile(profileRaw: String): Route? {
        if (profileRaw.isBlank()) return null
        return forDigest(digest(profileRaw))
    }

    fun isActive(route: Route): Boolean =
        active?.let { it.subscription == route || it.strictEgress == route } == true

    fun clear() {
        active = null
    }
}
