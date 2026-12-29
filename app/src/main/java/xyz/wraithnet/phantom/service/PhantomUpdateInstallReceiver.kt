package xyz.wraithnet.phantom.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import xyz.wraithnet.phantom.R
import kotlinx.coroutines.flow.MutableStateFlow
import xyz.wraithnet.phantom.data.PhantomUpdates
import xyz.wraithnet.phantom.data.VpnEventLog

/** OS callback for an already verified self-update. */
class PhantomUpdateInstallReceiver : BroadcastReceiver() {
    private data class Confirmation(val intent: Intent, val sessionId: Int?)

    companion object {
        const val ACTION_RESULT = "xyz.wraithnet.phantom.UPDATE_INSTALL_RESULT"
        internal const val EXTRA_REQUESTED_SESSION_ID = "xyz.wraithnet.phantom.OTA_REQUESTED_SESSION_ID"
        private const val CHANNEL = "phantom_updates"
        @Volatile var isForeground = false
            private set
        private var pendingConfirmation: Confirmation? = null
        private var confirmationDispatched = false
        internal val installError = MutableStateFlow<String?>(null)

        fun setForeground(context: Context, visible: Boolean) {
            isForeground = visible
            if (visible) openPendingConfirmation(context)
        }

        fun openPendingConfirmation(context: Context, force: Boolean = false): Boolean =
            openPendingConfirmation(context, force, sessionId = null)

        internal fun openSessionConfirmation(context: Context, sessionId: Int): Boolean =
            openPendingConfirmation(context, force = true, sessionId = sessionId)

        private fun openPendingConfirmation(context: Context, force: Boolean, sessionId: Int?): Boolean {
            if (!isForeground) return false
            val confirmation = pendingConfirmation ?: return false
            val expected = sessionId ?: PhantomUpdates.recordedInstallerSession(context)
            if (expected != null && confirmation.sessionId != expected) return false
            if (confirmationDispatched && !force) return true
            // Keep the OS-provided intent until a terminal result, so an explicit
            // retry can reopen confirmation without staging another APK.
            val opened = runCatching { context.startActivity(confirmation.intent) }.isSuccess
            if (opened) confirmationDispatched = true
            return opened
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESULT) return
        val platformSessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1).takeIf { it >= 0 }
        val requestedSessionId = intent.getIntExtra(EXTRA_REQUESTED_SESSION_ID, -1).takeIf { it >= 0 }
        synchronized(PhantomUpdates.installerRecordLock) {
            val recordedSessionId = PhantomUpdates.recordedInstallerSession(context)
            if (PhantomUpdates.acceptsInstallerResult(recordedSessionId, platformSessionId, requestedSessionId)) {
                handleResult(context, intent, platformSessionId ?: requestedSessionId)
            }
        }
    }

    private fun handleResult(context: Context, intent: Intent, sessionId: Int?) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                pendingConfirmation = null
                confirmationDispatched = false
                installError.value = null
                val prefs = context.getSharedPreferences("phantom_ota_install", Context.MODE_PRIVATE)
                val started = prefs.getLong("installer_started", 0L)
                if (started > 0) VpnEventLog.record(context, "update",
                    "Установка завершена; ${System.currentTimeMillis() - started} мс с передачей Android и подтверждением пользователя")
                prefs.edit().remove("installer_record").remove("installer_started")
                    .remove("permission_request").apply()
                context.getSystemService(NotificationManager::class.java).cancel(827)
                if (started > 0) recoverAfterInstall(context)
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmation = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (confirmation != null) {
                    confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    pendingConfirmation = Confirmation(confirmation, sessionId)
                    confirmationDispatched = false
                    openPendingConfirmation(context)
                    notifyUser(context, "Подтвердите обновление ${context.getString(R.string.app_name)}", confirmation)
                }
            }
            else -> {
                pendingConfirmation = null
                confirmationDispatched = false
                installError.value = if (status == PackageInstaller.STATUS_FAILURE_STORAGE)
                    "Android не хватило места для установки. Освободите место и повторите установку; APK сохранён."
                else if (status == PackageInstaller.STATUS_FAILURE_ABORTED)
                    "Установка отменена. Проверенный APK сохранён, можно установить позже."
                else "Android не завершил установку (код $status). Можно повторить установку без новой загрузки."
                notifyUser(context, "Не удалось установить обновление ${context.getString(R.string.app_name)}", null)
            }
        }
    }

    private fun notifyUser(context: Context, message: String, confirmation: Intent?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Обновления ${context.getString(R.string.app_name)}", NotificationManager.IMPORTANCE_HIGH)
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val action = confirmation?.let {
            PendingIntent.getActivity(context, 827, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(context, CHANNEL)
        else Notification.Builder(context)
        builder.setSmallIcon(R.drawable.ic_stat_phantom)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(message)
            .setAutoCancel(true)
        if (action != null) builder.setContentIntent(action)
        manager.notify(827, builder.build())
    }
}
