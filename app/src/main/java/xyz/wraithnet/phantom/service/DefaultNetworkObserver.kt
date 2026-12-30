package xyz.wraithnet.phantom.service

/**
 * One owner on the service main thread, including unregister on destruction.
 * A failed registration can otherwise strand an offline boot forever. Back off
 * quickly and use passive checks until Android accepts callbacks again.
 */
internal suspend fun observeDefaultNetwork(
    register: () -> Unit,
    current: () -> Boolean,
    signal: () -> Unit,
    unavailable: () -> Unit,
    wait: suspend (Long) -> Unit,
) {
    var failure = 0
    val retry = longArrayOf(1_000L, 4_000L, 15_000L)
    while (current()) {
        try {
            register()
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            if (failure < retry.size) {
                wait(retry[failure++])
                if (current()) signal()
            } else {
                if (failure == retry.size) {
                    unavailable()
                    failure++
                }
                // During a persistent failure, re-register once every five minutes.
                repeat(10) {
                    wait(30_000L)
                    if (!current()) return
                    signal()
                }
            }
            continue
        }
        // Re-read the route even if Android doesn't replay an onAvailable event.
        if (failure > 0 && current()) signal()
        return
    }
}
