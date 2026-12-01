package xyz.wraithnet.phantom.data

/**
 * The runtime supports two independent backends behind a single Android VPN TUN.
 * Keep the import, chooser and latency UI on the same protocol policy.
 */
object ProtocolSupport {
    val xray = setOf("vless", "vmess", "trojan", "ss", "xray", "json",
        "hysteria", "hysteria2", "hy2")
    val singBox = setOf("tuic", "anytls")
    fun isSupported(scheme: String): Boolean = scheme.lowercase() in xray || scheme.lowercase() in singBox
    // TCP SYN is not a TUIC latency measurement: TUIC uses QUIC over UDP.
    // Preserve the existing TCP server-list pings for every other protocol.
    fun usesNativeLatency(scheme: String): Boolean = scheme.equals("tuic", ignoreCase = true)
    // Do not cold-start another QUIC/Go runtime automatically while users
    // browse server lists. TUIC latency remains available on explicit request.
    // All pre-existing non-TUIC automatic pings keep their original behaviour.
    fun shouldAutoProbe(scheme: String, enableTuic: Boolean): Boolean =
        !usesNativeLatency(scheme) || enableTuic
}

/** The selected profile is scoped to its parent subscription, not only the link index. */
object ProfileSelection {
    /** Identical profiles can belong to different providers; prefer the selected owner. */
    internal fun resolveActive(
        subscriptions: List<Subscription>,
        selected: Pair<Subscription, ServerProfile>?,
        profileDigest: String?,
    ): Pair<Subscription, ServerProfile>? {
        if (profileDigest == null) return null
        fun matches(server: ServerProfile) =
            ActiveVpnSubscriptionProxy.digestForProfile(server.raw) == profileDigest
        selected?.takeIf { matches(it.second) }?.let { return it }
        return subscriptions.firstNotNullOfOrNull { owner ->
            owner.servers.firstOrNull(::matches)?.let { owner to it }
        }
    }

    fun isProviderAutomatic(server: ServerProfile): Boolean =
        server.name.contains("Автовыбор", ignoreCase = true)

    private fun preferred(owner: Subscription): ServerProfile? =
        owner.servers.firstOrNull { it.id == owner.selectedServerId && ProtocolSupport.isSupported(it.scheme) }
            ?: owner.servers.firstOrNull { ProtocolSupport.isSupported(it.scheme) }

    fun resolve(
        subscriptions: List<Subscription>,
        selectedSubscriptionId: String?,
        selectedServerId: String?,
        pinnedSubscriptionId: String?,
    ): Pair<Subscription, ServerProfile>? {
        val owner = subscriptions.firstOrNull { it.id == selectedSubscriptionId }
        owner?.servers?.firstOrNull { it.id == selectedServerId &&
            ProtocolSupport.isSupported(it.scheme) }?.let { return owner to it }
        // If the subscription refreshed and server IDs changed, stay inside
        // the explicitly selected subscription. Never jump to another owner.
        if (owner != null) {
            return preferred(owner)?.let { owner to it }
        }
        // Backward compatibility with 0.2.12, which saved only selected_server_id.
        if (selectedSubscriptionId == null && selectedServerId != null) {
            subscriptions.forEach { sub ->
                sub.servers.firstOrNull { it.id == selectedServerId && ProtocolSupport.isSupported(it.scheme) }
                    ?.let { return sub to it }
            }
        }
        // If a subscription was deleted/refreshed, select a real supported profile.
        val fallbackOrder = subscriptions.sortedByDescending { it.id == pinnedSubscriptionId }
        fallbackOrder.forEach { sub ->
            preferred(sub)?.let { return sub to it }
        }
        return null
    }
}
