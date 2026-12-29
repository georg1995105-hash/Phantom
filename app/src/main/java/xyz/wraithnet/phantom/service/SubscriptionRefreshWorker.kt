package xyz.wraithnet.phantom.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.data.Subscription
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
        val replacements = mutableMapOf<String, Pair<Subscription, Subscription>>()
        var failure = false
        val stored = try { store.read() } catch (_: Exception) { return@withContext Result.retry() }
        val route = try { SubscriptionRefresh.currentRoute(applicationContext) }
            catch (_: IllegalStateException) { return@withContext Result.retry() }
        for (old in stored) {
            if (!old.source.startsWith("http")) continue
            if (!SubscriptionRefreshTiming.isDue(now, old.updatedAt, old.updateIntervalSeconds)) continue
            try {
                val downloaded = SubscriptionFetcher.download(applicationContext, old.source, store.deviceId(old.source), old, vpnRoute = route)
                val parsed = SubscriptionParser.parse(downloaded.body,
                    old.customTitle ?: downloaded.title ?: old.title)
                replacements[old.id] = old to SubscriptionMutations.downloaded(
                    parsed, downloaded, old.source, old)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = true
            }
        }
        if (replacements.isNotEmpty()) {
            // Reconcile against the latest committed subscriptions in one
            // transaction. Never resurrect a deleted item or overwrite a URL
            // that the user changed while this worker downloaded updates.
            try { store.update { current ->
                SubscriptionRefresh.requireCurrent(applicationContext, route)
                replacements.values.fold(current) { latest, (original, downloaded) ->
                    SubscriptionMutations.replaceDownloaded(latest, original, downloaded)
                }
            } } catch (_: Exception) { failure = true }
        }
        if (failure) Result.retry() else Result.success()
    }
}
