package xyz.wraithnet.phantom.service

/** A transient failure reading a saved request is not an explicit user stop. */
internal suspend fun <T> readColdVpnIntent(
    read: () -> T, current: () -> Boolean, wait: suspend (Long) -> Unit,
): Result<T> {
    fun attempt(): Result<T> = try {
        Result.success(read())
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
    var loaded = attempt()
    for (pause in longArrayOf(200L, 600L)) {
        if (loaded.isSuccess || loaded.exceptionOrNull() is SecurityException || !current()) break
        wait(pause)
        if (!current()) break
        loaded = attempt()
    }
    return loaded
}

/** null preserves the owner's earlier on/off choice in the provider. */
internal fun requestedOnTeardown(
    revoked: Boolean, requested: Boolean, deferred: Boolean,
    known: Boolean,
): Boolean? = if (revoked || (!requested && !deferred && known)) false else null
