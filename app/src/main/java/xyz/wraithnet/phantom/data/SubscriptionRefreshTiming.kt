package xyz.wraithnet.phantom.data

/** Shared interval arithmetic for the foreground and persistent worker. */
internal object SubscriptionRefreshTiming {
    private const val MIN_INTERVAL_SECONDS = 900L

    // The provider header is in hours. Ignore invalid or overflowing values;
    // the existing merge policy then retains the user's or provider's last value.
    fun providerIntervalSeconds(value: String?): Long? =
        value?.trim()?.toLongOrNull()
            ?.takeIf { it in 0L..(Long.MAX_VALUE / 3600L) }
            ?.times(3600L)

    fun isDue(nowMillis: Long, updatedAtMillis: Long, intervalSeconds: Long): Boolean {
        val now = nowMillis.coerceAtLeast(0L)
        val updatedAt = updatedAtMillis.coerceAtLeast(0L)
        if (now < updatedAt) return false
        // Epoch timestamps are nonnegative. Subtract first and divide rather
        // than multiplying an arbitrary provider/backup interval into overflow.
        return (now - updatedAt) / 1000L >= intervalSeconds.coerceAtLeast(MIN_INTERVAL_SECONDS)
    }
}
