package xyz.wraithnet.phantom.service

import android.content.Context
import android.content.Intent

/** minSdk 26. The compat wrapper discards the platform's nullable result. */
internal fun startVpnCommand(context: Context, command: Intent) {
    checkNotNull(context.startForegroundService(command)) { "Android отклонил запуск службы VPN" }
}
