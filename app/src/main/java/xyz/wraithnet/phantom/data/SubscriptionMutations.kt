package xyz.wraithnet.phantom.data

import java.util.UUID

/**
 * Apply a downloaded subscription to its ORIGINAL owner, never by server name
 * or position in a combined list. Remote responses cannot resurrect a deleted
 * subscription, overwrite a replaced URL or reset user title/interval edits.
 */
object SubscriptionMutations {
    /** Shared metadata policy for initial import, manual refresh and WorkManager. */
    fun downloaded(parsed: Subscription, response: DownloadedSubscription,
        source: String, previous: Subscription? = null): Subscription {
        val sameOwner = previous?.takeIf { it.source == source }
        return parsed.copy(
            id = sameOwner?.id ?: parsed.id,
            source = source,
            title = sameOwner?.customTitle ?: response.title ?: sameOwner?.title ?: parsed.title,
            updatedAt = System.currentTimeMillis(),
            updateIntervalSeconds = sameOwner?.customIntervalSeconds ?: response.updateIntervalSeconds
                ?: sameOwner?.updateIntervalSeconds ?: parsed.updateIntervalSeconds,
            customTitle = sameOwner?.customTitle,
            customIntervalSeconds = sameOwner?.customIntervalSeconds,
            uploadBytes = response.uploadBytes ?: sameOwner?.uploadBytes,
            downloadBytes = response.downloadBytes ?: sameOwner?.downloadBytes,
            totalBytes = response.totalBytes ?: sameOwner?.totalBytes,
            expiresAt = response.expiresAt ?: sameOwner?.expiresAt,
            announcement = response.announcement,
            supportUrl = response.supportUrl,
            webPageUrl = response.webPageUrl,
            accountTitle = response.accountTitle ?: sameOwner?.accountTitle,
        )
    }
    fun replaceDownloaded(
        current: List<Subscription>,
        original: Subscription,
        downloaded: Subscription,
        strict: Boolean = false,
    ): List<Subscription> {
        val ownerIndex = current.indexOfFirst {
            it.id == original.id && it.source == original.source
        }
        if (ownerIndex < 0) {
            require(!strict) {
                "Подписка изменена или удалена во время обновления"
            }
            return current
        }
        val latest = current[ownerIndex]
        // A background response based on an older snapshot cannot overwrite
        // a newer successful refresh of the same subscription.
        if (latest.updatedAt != original.updatedAt) {
            require(!strict) {
                "Подписка уже обновлена другим запросом"
            }
            return current
        }
        val saved = downloaded.copy(
            id = latest.id,
            source = latest.source,
            customTitle = latest.customTitle,
            customIntervalSeconds = latest.customIntervalSeconds,
            selectedServerId = latest.selectedServerId,
            updatedAt = maxOf(downloaded.updatedAt, latest.updatedAt + 1),
            title = latest.customTitle ?: downloaded.title,
            updateIntervalSeconds =
                latest.customIntervalSeconds ?: downloaded.updateIntervalSeconds,
            servers = retainServerIds(
                latest.servers, downloaded.servers, SubscriptionFetcher.usesProviderJson(latest.source) ||
                    downloaded.servers.all { it.scheme == "xray" },
                latest.source == downloaded.source && latest.source.isNotBlank(), latest.selectedServerId,
            ),
        )
        return current.toMutableList().apply { set(ownerIndex, saved) }
    }

    private fun retainServerIds(
        previous: List<ServerProfile>,
        incoming: List<ServerProfile>,
        matchProviderNames: Boolean,
        sameSource: Boolean,
        selectedId: String?,
    ): List<ServerProfile> {
        val previousByContent = previous.groupBy { it.raw }.mapValues { ArrayDeque(it.value) }
        val retained = incoming.map { previousByContent[it.raw]?.removeFirstOrNull()?.id }
        val used = retained.filterNotNull().toMutableSet()
        // The same Phantom VPN profiles have identical remarks in the links
        // and Xray JSON responses. Match only unique names within this owner.
        fun labelKey(item: ServerProfile): Pair<String, String> {
            if (item.scheme == "xray") {
                val (named, identity) = ProviderSubscriptionFormat.jsonIdentity(item)
                if (!named) return "anonymous-json" to identity
                return (if (matchProviderNames) "" else item.scheme) to identity
            }
            return (if (matchProviderNames) "" else item.scheme) to item.name
        }
        val oldByName = previous.groupBy(::labelKey)
        val incomingByName = incoming.groupingBy(::labelKey).eachCount()
        val matched = incoming.mapIndexed { index, profile ->
            retained[index]?.let { return@mapIndexed it }
            val old = oldByName[labelKey(profile)]?.singleOrNull() ?: return@mapIndexed null
            if (incomingByName[labelKey(profile)] != 1) return@mapIndexed null
            // A rotated link keeps its identity only under the same source and
            // explicit, unambiguous label. Host and positional defaults are not labels.
            if (!matchProviderNames && !(sameSource && old.scheme == profile.scheme &&
                    (profile.scheme == "xray" || explicitLabel(old) && explicitLabel(profile)))) return@mapIndexed null
            old.id.takeIf { used.add(it) }
        }
        // Parser IDs contain a 32-bit hash. A collision must not alias a removed route.
        previous.forEach { used.add(it.id) }
        selectedId?.let { used.add(it) }
        return incoming.mapIndexed { index, profile ->
            val id = matched[index] ?: profile.id.takeIf { used.add(it) }
                ?: generateSequence { UUID.randomUUID().toString() }.first { used.add(it) }
            profile.copy(id = id)
        }
    }

    private fun explicitLabel(profile: ServerProfile): Boolean {
        if (profile.name.isBlank() || !profile.raw.startsWith(profile.scheme + "://", ignoreCase = true)) return false
        val label = ShareLinkCodec.fragment(profile.raw)?.takeIf(String::isNotBlank)
            ?: if (profile.scheme == "vmess") runCatching {
                ShareLinkCodec.vmess(profile.raw).optString("ps")
            }.getOrNull() else null
        return profile.name == label
    }
}
