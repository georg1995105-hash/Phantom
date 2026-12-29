package xyz.wraithnet.phantom

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Bundle
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.service.VpnRuntimeBridge
import xyz.wraithnet.phantom.service.VpnProfileSnapshotStore
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.graphics.toArgb
import xyz.wraithnet.phantom.ui.theme.themeScheme
import xyz.wraithnet.phantom.ui.theme.phantomSystemNavigationColor
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import xyz.wraithnet.phantom.service.SubscriptionRefreshWorker
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import xyz.wraithnet.phantom.service.PhantomVpnService
import xyz.wraithnet.phantom.service.PhantomQuickTileService
import xyz.wraithnet.phantom.service.startVpnCommand
import xyz.wraithnet.phantom.ui.home.HomeScreen
import xyz.wraithnet.phantom.ui.theme.PhantomTheme
import xyz.wraithnet.phantom.ui.theme.PhantomThemeMode

class MainActivity : ComponentActivity() {
    private var pendingProfile: String? = null
    private var statusGeneration = 0L
    private var commandGeneration = 0L
    private val activeProfileDigest = mutableStateOf<String?>(null)
    private val transportSample = mutableStateOf<Pair<Long, String>?>(null)
    private val activeServerName = mutableStateOf("")
    private val vpnStatus = mutableStateOf(PhantomVpnService.STATUS_DISCONNECTED)
    private val vpnError = mutableStateOf("")
    private val downloadBytes = mutableLongStateOf(-1L)
    private val uploadBytes = mutableLongStateOf(-1L)
    private val connectedSinceElapsed = mutableLongStateOf(0L)
    private val refreshVersion = mutableIntStateOf(0)
    private val externalImport = mutableStateOf<String?>(null)

    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val pending = pendingProfile
        pendingProfile = null
        if (pending == null) return@registerForActivityResult
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService(pending)
        } else {
            vpnStatus.value = PhantomVpnService.STATUS_ERROR
            vpnError.value = "Разрешение Android VPN не предоставлено"
        }
    }

    private val vpnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PhantomVpnService.ACTION_TRAFFIC) {
                val since = intent.getLongExtra(PhantomVpnService.EXTRA_CONNECTED_SINCE, 0L)
                val transport = intent.getStringExtra(PhantomVpnService.EXTRA_TRANSPORT)
                // A late sample from the previous core must not overwrite the current session.
                if (since <= 0L || since != connectedSinceElapsed.longValue ||
                    !PhantomVpnService.isTunnelActive(vpnStatus.value)) return
                if (transport != null) transportSample.value = since to transport
                downloadBytes.longValue = intent.getLongExtra(PhantomVpnService.EXTRA_DOWNLOAD_BYTES, -1L)
                uploadBytes.longValue = intent.getLongExtra(PhantomVpnService.EXTRA_UPLOAD_BYTES, -1L)
                return
            }
            if (intent?.action != PhantomVpnService.ACTION_STATUS) return
            statusGeneration++
            vpnStatus.value = intent.getStringExtra(PhantomVpnService.EXTRA_STATUS)
                ?: PhantomVpnService.STATUS_ERROR
            vpnError.value = intent.getStringExtra(PhantomVpnService.EXTRA_ERROR).orEmpty()
            connectedSinceElapsed.longValue = intent.getLongExtra(PhantomVpnService.EXTRA_CONNECTED_SINCE, 0L)
            activeProfileDigest.value = intent.getStringExtra(PhantomVpnService.EXTRA_PROFILE_DIGEST)
            activeServerName.value = intent.getStringExtra(PhantomVpnService.EXTRA_SERVER_NAME).orEmpty()
            if (connectedSinceElapsed.longValue == 0L ||
                !PhantomVpnService.isTunnelActive(vpnStatus.value)) {
                downloadBytes.longValue = -1L
                uploadBytes.longValue = -1L
                transportSample.value = null
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch(Dispatchers.IO) {
            xyz.wraithnet.phantom.data.PersonalOta.retireLegacyChannel(applicationContext)
        }
        enableEdgeToEdge()
        externalImport.value = extractImportedText(intent)
        val refreshWork = PeriodicWorkRequestBuilder<SubscriptionRefreshWorker>(
            1, TimeUnit.HOURS,
        ).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "phantom-subscription-refresh", ExistingPeriodicWorkPolicy.KEEP, refreshWork
        )
        ContextCompat.registerReceiver(
            this, vpnReceiver, IntentFilter(PhantomVpnService.ACTION_STATUS).apply {
                addAction(PhantomVpnService.ACTION_TRAFFIC)
            }, ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        setContent {
            val preferences = remember { getSharedPreferences("phantom_preferences", MODE_PRIVATE) }
            var theme by remember {
                mutableStateOf(
                    PhantomThemeMode.fromStored(preferences.getString("theme", null))
                )
            }
            val lightBars = theme == PhantomThemeMode.LIGHT ||
                (theme == PhantomThemeMode.AUTO && !isSystemInDarkTheme())
            val palette = themeScheme(theme, isSystemInDarkTheme())
            SideEffect {
                if (Build.VERSION.SDK_INT >= 29) {
                    // Blend the Android navigation area into the theme, without hiding Back/Home.
                    window.isNavigationBarContrastEnforced = false
                    window.isStatusBarContrastEnforced = false
                }
                // Android 15 enforces transparent status bars; request the same
                // on older Android so the Compose inset remains visible.
                @Suppress("DEPRECATION")
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                @Suppress("DEPRECATION")
                window.navigationBarColor = palette.phantomSystemNavigationColor().toArgb()
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = lightBars
                    isAppearanceLightNavigationBars = lightBars
                }
            }
            PhantomTheme(mode = theme) {
                HomeScreen(
                    refreshVersion = refreshVersion.intValue,
                    externalImport = externalImport.value,
                    onExternalImportConsumed = { externalImport.value = null },
                    vpnStatus = vpnStatus.value,
                    vpnError = vpnError.value,
                    downloadBytes = downloadBytes.longValue,
                    uploadBytes = uploadBytes.longValue,
                    connectedSinceElapsed = connectedSinceElapsed.longValue,
                    activeProfileDigest = activeProfileDigest.value,
                    activeServerName = activeServerName.value,
                    activeTransport = transportSample.value?.takeIf {
                        it.first == connectedSinceElapsed.longValue && PhantomVpnService.isTunnelActive(vpnStatus.value)
                    }?.second,
                    onStartVpn = ::requestVpn,
                    onStopVpn = ::stopVpnService,
                    onThemeChange = { next ->
                        theme = next
                        preferences.edit().putString("theme", next.name).apply()
                    }
                )
            }
        }
        if (savedInstanceState == null &&
            intent?.action == PhantomQuickTileService.ACTION_CONNECT_FROM_TILE) {
            connectFromQuickTile()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        externalImport.value = extractImportedText(intent)
        if (intent.action == PhantomQuickTileService.ACTION_CONNECT_FROM_TILE) {
            connectFromQuickTile()
        }
    }

    private fun connectFromQuickTile() {
        val generation = ++commandGeneration
        lifecycleScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) { PhantomQuickTileService.selectedProfile(applicationContext) }
                if (generation == commandGeneration && !profile.isNullOrBlank()) requestVpn(profile)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { if (generation == commandGeneration) showCommandError(error) }
        }
    }

    private fun extractImportedText(intent: Intent?): String? {
        if (intent == null) return null
        val raw = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.trim().orEmpty()
        if (raw.isBlank() || raw.length > 500_000) return null
        return raw
    }

    override fun onResume() {
        super.onResume()
        xyz.wraithnet.phantom.service.PhantomUpdateInstallReceiver.setForeground(this, true)
        refreshVersion.intValue++
        val prefs = getSharedPreferences("phantom_preferences", MODE_PRIVATE)
        prefs.edit().putBoolean("ui_visible", true).apply()
        // Query the process that owns the native core. Preferences are not a
        // reliable cross-process status source after a UI or VPN process death.
        val generation = statusGeneration
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                VpnRuntimeBridge.snapshot(applicationContext).also {
                    if (it.running || it.status == PhantomVpnService.STATUS_STARTING)
                        VpnRuntimeBridge.syncOptions(applicationContext)
                }
            }
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (!snapshot.available || (snapshot.status == PhantomVpnService.STATUS_DISCONNECTED && !snapshot.blocking)) {
                lifecycleScope.launch(Dispatchers.IO) {
                    xyz.wraithnet.phantom.service.UpdateRecovery.resume(applicationContext, foreground = true)
                }
            }
            if (!snapshot.available) {
                if (statusGeneration == generation) vpnError.value = "Состояние VPN временно недоступно"
                return@launch
            }
            if (statusGeneration == generation) {
                vpnStatus.value = snapshot.status
                connectedSinceElapsed.longValue = snapshot.connectedSince
                vpnError.value = snapshot.error
                activeProfileDigest.value = snapshot.profileDigest
                activeServerName.value = snapshot.serverName
                if (!snapshot.running) {
                    downloadBytes.longValue = -1L
                    uploadBytes.longValue = -1L
                }
            }
        }
    }

    override fun onPause() {
        xyz.wraithnet.phantom.service.PhantomUpdateInstallReceiver.setForeground(this, false)
        val prefs = getSharedPreferences("phantom_preferences", MODE_PRIVATE)
        prefs.edit().putBoolean("ui_visible", false).apply()
        if (PhantomVpnService.isTunnelActive(vpnStatus.value) || vpnStatus.value == PhantomVpnService.STATUS_STARTING) {
            lifecycleScope.launch(Dispatchers.IO) { VpnRuntimeBridge.syncOptions(applicationContext) }
        }
        super.onPause()
    }

    private fun requestVpn(profile: String) {
        pendingProfile = profile
        val intent = VpnService.prepare(this)
        if (intent == null) {
            startVpnService(profile)
            pendingProfile = null
        } else {
            vpnPermission.launch(intent)
        }
    }

    private fun startVpnService(profile: String) {
        val generation = ++commandGeneration
        statusGeneration++
        val previousStatus = vpnStatus.value
        vpnStatus.value = PhantomVpnService.STATUS_STARTING
        lifecycleScope.launch {
            try {
                val command = withContext(Dispatchers.IO) {
                    VpnProfileSnapshotStore.startIntent(applicationContext, profile)
                }
                // STOP or a newer selection wins even if encrypting a large profile was slow.
                if (generation != commandGeneration) return@launch
                startVpnCommand(this@MainActivity, command)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                if (generation == commandGeneration) {
                    vpnStatus.value = previousStatus
                    showCommandError(error)
                }
            }
        }
    }

    private fun showCommandError(error: Exception) {
        val message = error.message ?: "Не удалось выполнить команду VPN"
        vpnError.value = message
        if (!PhantomVpnService.isTunnelActive(vpnStatus.value)) vpnStatus.value = PhantomVpnService.STATUS_ERROR
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun stopVpnService() {
        commandGeneration++
        statusGeneration++
        pendingProfile = null
        try {
            startService(Intent(this, PhantomVpnService::class.java).setAction(PhantomVpnService.ACTION_STOP))
        } catch (error: Exception) { showCommandError(error) }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(vpnReceiver) }
        super.onDestroy()
    }
}
