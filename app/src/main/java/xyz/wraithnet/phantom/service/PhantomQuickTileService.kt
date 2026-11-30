package xyz.wraithnet.phantom.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.R
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.QuickTileProfileSelector

/** Android Quick Settings tile. Never starts a tunnel without VPN permission. */
class PhantomQuickTileService : TileService() {
    private var listening = false
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var renderJob: Job? = null
    private var clickGeneration = 0L
    private val phantomIcon by lazy { Icon.createWithResource(this, R.drawable.ic_stat_phantom) }
    private var cachedCountryIcon: Pair<String, Icon>? = null
    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PhantomVpnService.ACTION_STATUS) renderState()
        }
    }

    override fun onTileAdded() {
        super.onTileAdded()
        renderState()
    }

    override fun onStartListening() {
        super.onStartListening()
        if (!listening) {
            ContextCompat.registerReceiver(this, statusReceiver,
                IntentFilter(PhantomVpnService.ACTION_STATUS),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
        }
        renderState()
    }

    override fun onStopListening() {
        if (listening) {
            runCatching { unregisterReceiver(statusReceiver) }
            listening = false
        }
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        renderState()
        if (isLocked) unlockAndRun { toggleVpn() }
        else toggleVpn()
    }

    private fun toggleVpn() {
        val generation = ++clickGeneration
        uiScope.launch {
        val runtime = withContext(Dispatchers.IO) { VpnRuntimeBridge.snapshot(this@PhantomQuickTileService) }
        if (generation != clickGeneration) return@launch
        if (!runtime.available) {
            launchApplication(connect = false)
            return@launch
        }
        if (runtime.running || runtime.blocking || runtime.status == PhantomVpnService.STATUS_STARTING) {
            runCatching {
                startService(Intent(this@PhantomQuickTileService, PhantomVpnService::class.java)
                    .setAction(PhantomVpnService.ACTION_STOP))
            }.onFailure { launchApplication(connect = false) }
            return@launch
        }
        val profile = withContext(Dispatchers.IO) { runCatching { selectedProfile(this@PhantomQuickTileService) }.getOrNull() }
        if (generation != clickGeneration) return@launch
        if (profile.isNullOrBlank()) {
            launchApplication(connect = false)
            return@launch
        }
        val prepared = try {
            VpnService.prepare(this@PhantomQuickTileService)
        } catch (_: Exception) {
            launchApplication(connect = true)
            return@launch
        }
        // A null result normally means permission is granted; if the platform
        // denies starting an FGS from this service, ask the Activity to do it.
        if (prepared != null) {
            launchApplication(connect = true)
            return@launch
        }
        runCatching {
            val command = withContext(Dispatchers.IO) {
                VpnProfileSnapshotStore.startIntent(this@PhantomQuickTileService, profile)
            }
            if (generation == clickGeneration)
                ContextCompat.startForegroundService(this@PhantomQuickTileService, command)
        }.onFailure { launchApplication(connect = true) }
        }
    }

    private fun launchApplication(connect: Boolean) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (connect) intent.action = ACTION_CONNECT_FROM_TILE
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(
                this, if (connect) 502 else 501, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pending)
        } else {
            startLegacyActivity(intent)
        }
    }

    // Android 13 and earlier only: the PendingIntent overload was introduced
    // in API 34. The SDK-34+ branch above always uses the supported overload.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun startLegacyActivity(intent: Intent) {
        check(Build.VERSION.SDK_INT < 34) {
            "Legacy tile activity launch is forbidden on Android 14+"
        }
        startActivityAndCollapse(intent)
    }

    private fun renderState() {
        renderJob?.cancel()
        renderJob = uiScope.launch {
        val snapshot = withContext(Dispatchers.IO) { VpnRuntimeBridge.snapshot(this@PhantomQuickTileService) }
        val tile = qsTile ?: return@launch
        val state = snapshot.status
        val running = snapshot.running
        tile.label = when {
            !snapshot.available -> "Phantom · недоступно"
            state == PhantomVpnService.STATUS_STARTING -> "Подключение…"
            state == PhantomVpnService.STATUS_DEGRADED ->
                snapshot.shortServerName.ifBlank { "Phantom" } + " · проверка"
            state == PhantomVpnService.STATUS_CONNECTED -> snapshot.shortServerName.ifBlank { "Phantom" }
            else -> "Phantom"
        }
        tile.contentDescription = listOf("Phantom", snapshot.serverName, when (state) {
            PhantomVpnService.STATUS_CONNECTED -> "Подключено"
            PhantomVpnService.STATUS_STARTING -> "Подключение"
            PhantomVpnService.STATUS_DEGRADED -> "Связь не подтверждена"
            else -> "Отключено"
        }).filter(String::isNotBlank).joinToString(" · ")
        val country = if (snapshot.available && running && state == PhantomVpnService.STATUS_CONNECTED)
            VpnServerLabel.iconCountryCode(snapshot.shortServerName) else null
        tile.icon = country?.let(::countryIcon) ?: phantomIcon
        tile.state = when {
            !snapshot.available -> Tile.STATE_UNAVAILABLE
            running -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                !snapshot.available -> "Состояние VPN недоступно"
                state == PhantomVpnService.STATUS_DEGRADED -> "Связь не подтверждена"
                running -> "Подключено"
                state == PhantomVpnService.STATUS_STARTING -> "Подключение…"
                else -> "Отключено"
            }
        }
        tile.updateTile()
        }
    }

    /** Compact Android tiles can hide every label; the active country remains visible here. */
    private fun countryIcon(code: String): Icon {
        cachedCountryIcon?.takeIf { it.first == code }?.let { return it.second }
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            textSize = 72f
        }
        val width = paint.measureText(code)
        if (width > 88f) paint.textSize *= 88f / width
        val baseline = 48f - (paint.ascent() + paint.descent()) / 2f
        Canvas(bitmap).drawText(code, 48f, baseline, paint)
        return Icon.createWithBitmap(bitmap).also { cachedCountryIcon = code to it }
    }

    override fun onDestroy() {
        clickGeneration++
        uiScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT_FROM_TILE = "xyz.wraithnet.phantom.CONNECT_FROM_TILE"

        fun selectedProfile(context: Context): String? {
            val preferences = context.getSharedPreferences(
                "phantom_preferences", Context.MODE_PRIVATE
            )
            return QuickTileProfileSelector
                .choose(SubscriptionStore(context).read(), preferences.getString("selected_server_id", null),
                    preferences.getString("selected_subscription_id", null), preferences.getString("pinned_sub_id", null))?.raw
        }

        /** The tile can also be added manually from Android's Edit tiles screen. */
        fun offerToAdd(context: Context, onResult: (String) -> Unit) {
            if (Build.VERSION.SDK_INT < 33) {
                onResult("Откройте редактирование шторки и добавьте плитку Phantom")
                return
            }
            try {
                val manager = context.getSystemService(StatusBarManager::class.java)
                manager.requestAddTileService(
                    ComponentName(context, PhantomQuickTileService::class.java),
                    "Phantom",
                    Icon.createWithResource(context, R.drawable.ic_stat_phantom),
                    context.mainExecutor
                ) { code ->
                    onResult(when (code) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                            "Плитка Phantom добавлена в шторку"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                            "Плитка Phantom уже добавлена"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED ->
                            "Плитка не добавлена. Её можно добавить через редактирование шторки."
                        else -> "Откройте редактирование быстрых настроек и найдите Phantom"
                    })
                }
            } catch (_: Exception) {
                onResult("Не удалось открыть добавление. Добавьте плитку через редактирование шторки.")
            }
        }

        fun notifyStateChanged(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, PhantomQuickTileService::class.java)
                )
            }
        }
    }
}
