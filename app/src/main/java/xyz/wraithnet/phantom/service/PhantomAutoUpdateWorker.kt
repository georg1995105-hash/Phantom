package xyz.wraithnet.phantom.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import xyz.wraithnet.phantom.data.PhantomUpdates
import xyz.wraithnet.phantom.data.PersonalOta
import xyz.wraithnet.phantom.data.UpdatePromptPolicy
import java.util.concurrent.TimeUnit

/**
 * Background OTA runs only on Wi-Fi/Ethernet; never restarts an active VPN.
 * Android may request confirmation and the install receiver notifies the user.
 */
class PhantomAutoUpdateWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    private fun retryOrFinish(): Result =
        if (UpdatePromptPolicy.canRetry(runAttemptCount)) Result.retry() else Result.success()

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_apk_updates", true)) return Result.success()
        if (PersonalOta.standalone && !PersonalOta.enrolled(ctx)) return Result.success()
        val manager = ctx.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return retryOrFinish()
        val caps = manager.getNetworkCapabilities(network) ?: return retryOrFinish()
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return Result.success()
        // Installing an APK kills its running process; wait for VPN to be idle.
        if (!PhantomUpdates.automaticInstallAllowed(ctx)) return Result.success()
        // A differently signed legacy/CI APK cannot be upgraded in-place.
        // Do not repeatedly transfer a huge installer that Android must reject.
        if (PhantomUpdates.hasOfficialSigningCertificate(ctx) != true) {
            return Result.success()
        }
        return try {
            val next = PhantomUpdates.check(ctx) ?: return Result.success()
            // Opening the system installer is an automatic update prompt too.
            // Respect the same daily limit as the in-app offer.
            if (!UpdatePromptPolicy.shouldShow(System.currentTimeMillis(),
                    prefs.getLong(UpdatePromptPolicy.LAST_SHOWN, 0L))) return Result.success()
            if (Build.VERSION.SDK_INT < 31 ||
                !ctx.packageManager.canRequestPackageInstalls()) return Result.success()
            val apk = PhantomUpdates.download(ctx, next, onProgress = { })
            // Recheck automatic installation after the download.
            if (!PhantomUpdates.automaticInstallAllowed(ctx) ||
                !prefs.getBoolean("auto_apk_updates", true) ||
                !PhantomUpdates.channelAllows(next)) return Result.success()
            if (PhantomUpdates.openInstaller(ctx, apk, next, allowPermissionPrompt = false, requireIdleVpn = true)) {
                prefs.edit().putLong(UpdatePromptPolicy.LAST_SHOWN, System.currentTimeMillis()).apply()
                Result.success()
            } else retryOrFinish()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // Disk capacity, invalid signatures and incompatible archives do
            // not improve by repeatedly downloading. Retry only transient IO,
            // with a bounded budget; the normal periodic check remains intact.
            if (PhantomUpdates.transientUpdateFailure(error)) retryOrFinish() else Result.success()
        }
    }

    companion object {
        private const val NAME = "phantom_auto_apk_update"
        fun schedule(context: Context) {
            val work = WorkManager.getInstance(context)
            val enabled = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
                .getBoolean("auto_apk_updates", true)
            if (!enabled) {
                work.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<PhantomAutoUpdateWorker>(8, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED).build())
                .build()
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
