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
                    downloaded.servers.all { it.scheme == "xray" }
            ),
        )
        return current.toMutableList().apply { set(ownerIndex, saved) }
    }

    private fun retainServerIds(
        previous: List<ServerProfile>,
        incoming: List<ServerProfile>,
        matchProviderNames: Boolean,
    ): List<ServerProfile> {
        val previousByContent = previous.groupBy { it.raw }.mapValues { ArrayDeque(it.value) }
        val retained = incoming.map { previousByContent[it.raw]?.removeFirstOrNull()?.id }
        val used = retained.filterNotNull().toMutableSet()
        // The same Phantom VPN profiles have identical remarks in the links
        // and Xray JSON responses. Match only unique names within this owner.
        val oldByName = if (matchProviderNames) previous.groupBy { it.name } else emptyMap()
        val incomingByName = if (matchProviderNames) incoming.groupingBy { it.name }.eachCount() else emptyMap()
        val matched = incoming.mapIndexed { index, profile ->
            retained[index] ?: oldByName[profile.name]?.singleOrNull()?.id
                ?.takeIf { incomingByName[profile.name] == 1 && used.add(it) }
        }
        return incoming.mapIndexed { index, profile ->
            val id = matched[index] ?: if (used.add(profile.id)) profile.id else UUID.randomUUID().toString()
            profile.copy(id = id)
        }
    }
}
