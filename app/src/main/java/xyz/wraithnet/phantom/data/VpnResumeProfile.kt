package xyz.wraithnet.phantom.data

/** A remembered Android VPN belongs to one subscription, not to the current UI selection. */
internal object VpnResumeProfile {
    const val OWNER = "vpn_last_profile_owner"
    const val KEY = "vpn_last_profile_key"
    val cleared = mapOf("vpn_last_profile_ref" to null, "vpn_last_profile" to null,
        OWNER to null, KEY to null)

    // The source may contain credentials. Bind to it without storing it in preferences.
    fun key(owner: Subscription, server: ServerProfile): String =
        ActiveVpnSubscriptionProxy.digestForProfile(owner.source) + ":" + server.id

    fun match(items: List<Subscription>, raw: String, preferred: Pair<Subscription, ServerProfile>? = null):
        Pair<Subscription, ServerProfile>? {
        if (preferred != null && preferred.second.raw == raw) return preferred
        // Legacy snapshots have no owner. Never guess between two subscriptions.
        return items.asSequence().flatMap { owner ->
            owner.servers.asSequence().filter { it.raw == raw }.map { owner to it }
        }.singleOrNull()
    }

    fun resolve(items: List<Subscription>, raw: String, ownerId: String?, binding: String?): ServerProfile? {
        val candidate = if (ownerId == null && binding == null) {
            match(items, raw)?.second
        } else {
            // Provider refresh keeps the same owner/server IDs when an endpoint changes.
            // A missing ID, replaced source or partial binding cannot select another server.
            val owner = items.singleOrNull { it.id == ownerId } ?: return null
            val prefix = ActiveVpnSubscriptionProxy.digestForProfile(owner.source) + ":"
            if (binding == null || !binding.startsWith(prefix)) return null
            val serverId = binding.removePrefix(prefix)
            owner.servers.singleOrNull { it.id == serverId }
        }
        return candidate?.takeIf { ProtocolSupport.isSupported(it.scheme) && it.raw.isNotBlank() }
    }

    fun shouldStopOnDelete(deleting: String, activeOwner: String?, activeDigest: String?,
        savedOwner: String?, savedDigest: String?, pendingOwner: String?): Boolean {
        if (activeDigest == null && pendingOwner != null) return pendingOwner == deleting
        val actual = if (savedOwner != null && (activeDigest == null || activeDigest == savedDigest))
            savedOwner else activeOwner
        return actual == deleting || pendingOwner == deleting
    }
}
