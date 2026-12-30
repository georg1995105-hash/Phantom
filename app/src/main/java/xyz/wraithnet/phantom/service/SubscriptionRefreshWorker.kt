package xyz.wraithnet.phantom.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import xyz.wraithnet.phantom.data.SubscriptionQuickImport
import xyz.wraithnet.phantom.data.SubscriptionRefreshQueue
import xyz.wraithnet.phantom.data.SubscriptionFetcher
import xyz.wraithnet.phantom.data.SubscriptionParser
import xyz.wraithnet.phantom.data.SubscriptionMutations
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.SubscriptionRefreshTiming
import xyz.wraithnet.phantom.data.SubscriptionRefresh

/** Network-constrained periodic refresh, even when the UI is not open. */
class SubscriptionRefreshWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = SubscriptionStore(applicationContext)
        val now = System.currentTimeMillis()
        val stored = try { store.read() } catch (_: Exception) { return@withContext Result.retry() }
        val completed = stored.filter {
            SubscriptionQuickImport.isRemote(it.source) &&
                SubscriptionRefreshTiming.isDue(now, it.updatedAt, it.updateIntervalSeconds)
        }.map { old ->
            async {
                try {
                    SubscriptionRefreshQueue.shared.run(old.id, automatic = true) {
                        // A queued request must not contact a removed or replaced provider.
                        if (store.read().none { it.id == old.id && it.source == old.source &&
                                it.updatedAt == old.updatedAt }) return@run
                        val route = SubscriptionRefresh.currentRoute(applicationContext)
                        val downloaded = SubscriptionFetcher.download(applicationContext, old.source,
                            store.deviceId(old.source), old, vpnRoute = route)
                        val parsed = SubscriptionParser.parse(downloaded.body,
                            old.customTitle ?: downloaded.title ?: old.title)
                        val updated = SubscriptionMutations.downloaded(parsed, downloaded, old.source, old)
                        ensureActive()
                        store.update { current ->
                            SubscriptionRefresh.requireCurrent(applicationContext, route)
                            SubscriptionMutations.replaceDownloaded(current, old, updated)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    false
                }
            }
        }.awaitAll()
        if (completed.all { it }) Result.success() else Result.retry()
    }
}
