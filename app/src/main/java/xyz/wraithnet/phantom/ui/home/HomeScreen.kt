package xyz.wraithnet.phantom.ui.home

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.content.Context
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import xyz.wraithnet.phantom.ui.PhantomCaptureActivity
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import org.json.JSONObject
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.activity.compose.rememberLauncherForActivityResult
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import xyz.wraithnet.phantom.service.PhantomUpdateInstallReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.ActiveVpnSubscriptionProxy
import xyz.wraithnet.phantom.data.SubscriptionFetcher
import xyz.wraithnet.phantom.data.SubscriptionDevicesApi
import xyz.wraithnet.phantom.data.SubscriptionRefreshQueue
import xyz.wraithnet.phantom.data.VpnProfilePreflight
import xyz.wraithnet.phantom.data.SubscriptionRefreshErrors
import xyz.wraithnet.phantom.data.SubscriptionRefresh
import xyz.wraithnet.phantom.data.SubscriptionRefreshTiming
import xyz.wraithnet.phantom.data.LatencyProbe
import xyz.wraithnet.phantom.data.VpnEventLog
import xyz.wraithnet.phantom.service.physicalNetwork
import android.net.ConnectivityManager
import xyz.wraithnet.phantom.service.PhantomAutoUpdateWorker
import xyz.wraithnet.phantom.data.ProtocolSupport
import xyz.wraithnet.phantom.data.ProfileSelection
import xyz.wraithnet.phantom.data.VpnResumeProfile
import xyz.wraithnet.phantom.data.UpdatePromptPolicy
import xyz.wraithnet.phantom.data.PhantomUpdates
import xyz.wraithnet.phantom.data.PersonalOta
import xyz.wraithnet.phantom.data.PhantomRelease
import xyz.wraithnet.phantom.data.CountryFlags
import xyz.wraithnet.phantom.data.ExitNetworkLookup
import xyz.wraithnet.phantom.data.FragmentationOptions
import java.io.File
import xyz.wraithnet.phantom.ui.settings.ComponentsScreen
import xyz.wraithnet.phantom.ui.settings.BackupScreen
import xyz.wraithnet.phantom.ui.settings.AppRoutingScreen
import xyz.wraithnet.phantom.ui.settings.DnsSettingsScreen
import xyz.wraithnet.phantom.service.VpnBootPolicy
import xyz.wraithnet.phantom.ui.settings.DiagnosticsScreen
import xyz.wraithnet.phantom.ui.settings.PingSettingsScreen
import xyz.wraithnet.phantom.ui.settings.ThemeGalleryScreen
import xyz.wraithnet.phantom.service.PhantomQuickTileService
import xyz.wraithnet.phantom.data.SubscriptionParser
import xyz.wraithnet.phantom.data.SubscriptionMutations
import xyz.wraithnet.phantom.data.SubscriptionQuickImport
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.data.UnreadableSubscriptions
import xyz.wraithnet.phantom.service.VpnRuntimeBridge
import xyz.wraithnet.phantom.data.DurablePreferences
import xyz.wraithnet.phantom.data.LanRouting
import xyz.wraithnet.phantom.service.PhantomVpnService
import xyz.wraithnet.phantom.ui.theme.PhantomThemeMode
import xyz.wraithnet.phantom.ui.theme.SettingsIconAccent
import xyz.wraithnet.phantom.ui.theme.phantomPageBrush
import xyz.wraithnet.phantom.ui.theme.phantomPageTop
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import xyz.wraithnet.phantom.data.TvSubscriptionPairing


// A minimized update is an app-level operation, not a child of a modal sheet
// or a particular Activity composition. No Activity is retained by the job.
private object OtaUiState {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val availableUpdate = mutableStateOf<PhantomRelease?>(null)
    val otaChecking = mutableStateOf(false)
    val otaDownload = mutableStateOf(false)
    val otaDownloadJob = mutableStateOf<Job?>(null)
    val otaProgress = mutableIntStateOf(0)
    val otaSpeed = mutableLongStateOf(0L)
    val otaTransferMode = mutableStateOf("")
    val otaFile = mutableStateOf<File?>(null)
    val otaError = mutableStateOf<String?>(null)
    val otaDismissed = mutableStateOf(false)
    val showOtaSheet = mutableStateOf(false)
    val otaMinimized = mutableStateOf(false)
    val otaManuallyRequested = mutableStateOf(false)
    val lastOtaCheck = mutableLongStateOf(0L)
    val lastOtaAttempt = mutableLongStateOf(0L)
    val otaChannelEpoch = mutableIntStateOf(0)
    var handledChannelEpoch = 0
}

private fun isSubscriptionLink(source: String): Boolean =
    SubscriptionQuickImport.isRemote(source)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    refreshVersion: Int = 0,
    externalImport: String? = null,
    onExternalImportConsumed: () -> Unit = {},
    vpnStatus: String = "disconnected",
    activeTransport: String? = null,
    vpnError: String = "",
    downloadBytes: Long = -1L,
    uploadBytes: Long = -1L,
    connectedSinceElapsed: Long = 0L,
    activeProfileDigest: String? = null,
    activeServerName: String = "",
    onStartVpn: (String) -> Unit = {},
    onStopVpn: () -> Unit = {},
    onThemeChange: (PhantomThemeMode) -> Unit = {},
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val uiVisible = rememberUiVisible()
    val store = remember { SubscriptionStore(appContext) }
    val purchaseStore = remember { xyz.wraithnet.phantom.data.NativeStore(appContext) }
    var showPurchase by rememberSaveable { mutableStateOf(false) }
    var restorePurchase by rememberSaveable { mutableStateOf(false) }
    var hasSavedInvoice by remember { mutableStateOf(false) }
    var renewPurchaseId by rememberSaveable { mutableStateOf<String?>(null) }
    val renewalRestrictions = remember { mutableStateMapOf<String, String>() }
    LaunchedEffect(refreshVersion, showPurchase) {
        if (showPurchase) return@LaunchedEffect
        try {
            hasSavedInvoice = withContext(Dispatchers.IO) { purchaseStore.pending() != null }
            if (hasSavedInvoice) {
                purchaseStore.sync()
                hasSavedInvoice = withContext(Dispatchers.IO) { purchaseStore.pending() != null }
            }
            purchaseStore.syncDismissedCheckouts()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* The purchase screen keeps a visible retry path. */ }
    }
    var initialSubscriptions by remember { mutableStateOf<List<Subscription>?>(null) }
    var startupError by remember { mutableStateOf<String?>(null) }
    var startupRetry by remember { mutableIntStateOf(0) }
    var startupRecovery by rememberSaveable { mutableStateOf(false) }
    var unreadable by remember { mutableStateOf(false) }
    var confirmFresh by remember { mutableStateOf(false) }
    var startFresh by remember { mutableStateOf(false) }
    LaunchedEffect(store, startupRetry) {
        startupError = null
        try {
            if (startFresh) {
                val runtime = withContext(Dispatchers.IO) { VpnRuntimeBridge.snapshot(appContext) }
                if (!runtime.available || runtime.running || runtime.blocking || runtime.status == PhantomVpnService.STATUS_STARTING) {
                    startupError = if (!runtime.available) "Не удалось проверить состояние VPN. Повторите попытку."
                        else "Отключите VPN перед восстановлением"
                    return@LaunchedEffect
                }
                withContext(Dispatchers.IO) { store.startFreshAfterFailure() }
            }
            initialSubscriptions = withContext(Dispatchers.IO) { store.read() }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            unreadable = error is UnreadableSubscriptions || startFresh
            startupError = if (startFresh) "Не удалось сохранить новый список. Проверьте свободное место и доступность ключа после перезапуска устройства."
                else error.message ?: "Не удалось прочитать подписки"
        } finally {
            startFresh = false
        }
    }
    val initial = initialSubscriptions
    if (initial == null) {
        if (startupRecovery) {
            BackupScreen(onBack = { startupRecovery = false }, onRestored = {
                startupRecovery = false
                startupRetry++
            }, allowUnreadableRecovery = true)
            return
        }
        if (confirmFresh) {
            val cancel = remember { FocusRequester() }
            AlertDialog(
                onDismissRequest = { confirmFresh = false },
                title = { Text("Начать с пустого списка?") },
                text = { Text("Выбор сервера сбросится. Нечитаемые данные останутся в приложении отдельно. Вернуть их без ключа может быть невозможно. Подписку можно будет снова отправить с телефона или восстановить из файла.") },
                dismissButton = {
                    TextButton(onClick = { confirmFresh = false }, modifier = Modifier.focusRequester(cancel).tvFocusRing()) {
                        Text("Отмена")
                    }
                    LaunchedEffect(Unit) { cancel.requestFocus() }
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmFresh = false
                        startFresh = true
                        startupRetry++
                    }, modifier = Modifier.tvFocusRing()) { Text("Начать заново") }
                }
            )
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (startupError == null) CircularProgressIndicator()
                else {
                    val retry = remember { FocusRequester() }
                    LaunchedEffect(Unit) { retry.requestFocus() }
                    Text(startupError.orEmpty(), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { startupRetry++ }, modifier = Modifier.focusRequester(retry).tvFocusRing()) {
                        Text("Повторить")
                    }
                    TextButton(onClick = { startupRecovery = true }, modifier = Modifier.tvFocusRing()) {
                        Text("Восстановить из резервной копии")
                    }
                    if (unreadable) TextButton(onClick = { confirmFresh = true }, modifier = Modifier.tvFocusRing()) {
                        Text("Начать заново")
                    }
                    if (vpnStatus != "disconnected" && vpnStatus != "error") {
                        TextButton(onClick = onStopVpn, modifier = Modifier.tvFocusRing()) { Text("Отключить VPN") }
                    }
                }
            }
        }
        return
    }
    LaunchedEffect(Unit) { PhantomAutoUpdateWorker.schedule(context.applicationContext) }
    val prefs = remember { context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE) }
    val snackbar = remember { SnackbarHostState() }
    val haptic = LocalHapticFeedback.current
    fun softTap() = haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    LaunchedEffect(snackbar.currentSnackbarData) {
        val notice = snackbar.currentSnackbarData ?: return@LaunchedEffect
        if (notice.visuals.actionLabel == null) {
            delay(1650L)
            notice.dismiss()
        }
    }
    val scope = rememberCoroutineScope()
    val subscriptionChanges = remember { Mutex() }
    var subscriptions by remember { mutableStateOf(initial) }
    var selectedId by remember { mutableStateOf(prefs.getString("selected_server_id", null)) }
    var selectedSubId by remember { mutableStateOf(prefs.getString("selected_subscription_id", null)) }
    var pinnedSubId by remember { mutableStateOf(prefs.getString("pinned_sub_id", null)) }
    val selectedMatch = ProfileSelection.resolve(subscriptions, selectedSubId, selectedId, pinnedSubId)
    val selected = selectedMatch?.second
    // Never attribute the new session's counters to the previously matched row.
    var activeMatch by remember(activeProfileDigest) { mutableStateOf<Pair<Subscription, ServerProfile>?>(null) }
    LaunchedEffect(subscriptions, activeProfileDigest, selectedMatch?.first?.id, selectedMatch?.second?.id) {
        activeMatch = withContext(Dispatchers.Default) {
            ProfileSelection.resolveActive(subscriptions, selectedMatch, activeProfileDigest)
        }
    }
    var refreshing by remember { mutableStateOf(setOf<String>()) }
    var probing by remember { mutableStateOf(emptySet<String>()) }
    val measuring = remember { mutableStateMapOf<String, String>() }
    val scanned = remember { mutableMapOf<String, List<ServerProfile>>() }
    val scannedWithAutoTuic = remember { mutableMapOf<String, Boolean>() }
    val latencies = remember { mutableStateMapOf<String, Long>() }
    val nextScanAt = remember { mutableMapOf<String, Long>() }
    val pingJobs = remember { mutableMapOf<String, Job>() }
    val connectivity = remember { appContext.getSystemService(ConnectivityManager::class.java) }
    var pingNetwork by remember { mutableStateOf(runCatching { connectivity.physicalNetwork() }.getOrNull()) }
    var pingGeneration by remember { mutableIntStateOf(0) }
    var settling by remember { mutableStateOf(false) }
    LaunchedEffect(connectivity) {
        connectivity.pingNetworks().collectLatest { route ->
            if (route == pingNetwork && !settling) return@collectLatest
            pingNetwork = route
            settling = true
            pingGeneration++
            pingJobs.values.toList().forEach { it.cancel() }
            pingJobs.clear()
            probing = emptySet()
            measuring.clear()
            scanned.clear()
            scannedWithAutoTuic.clear()
            nextScanAt.clear()
            latencies.clear()
            delay(900)
            settling = false
            pingGeneration++
        }
    }
    var retryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(uiVisible) {
        while (uiVisible) {
            delay(45_000L)
            if (nextScanAt.values.any { it <= SystemClock.elapsedRealtime() }) retryTick++
        }
    }
    var showImportMenu by remember { mutableStateOf(false) }
    var showTvPairing by remember { mutableStateOf(false) }
    var tvPairGeneration by remember { mutableIntStateOf(0) }
    var tvPairCode by remember { mutableStateOf<String?>(null) }
    var tvPairError by remember { mutableStateOf<String?>(null) }
    var tvPairListener by remember { mutableStateOf<TvSubscriptionPairing.Listener?>(null) }
    var incomingPairCode by remember { mutableStateOf<String?>(null) }
    var pairingSending by remember { mutableStateOf(false) }
    var pairingSendError by remember { mutableStateOf<String?>(null) }
    val subscriptionExpansion = rememberSubscriptionExpansionStore()
    val serverPageState = rememberSaveableStateHolder()
    val unifiedHomeListState = rememberLazyListState()
    var qrSource by remember { mutableStateOf<String?>(null) }
    var activeSubMenu by remember { mutableStateOf<String?>(null) }
    var importMode by remember { mutableStateOf<String?>(null) }
    var importBusy by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    var tab by rememberSaveable { mutableStateOf(Destination.HOME) }
    var managingDevicesFor by rememberSaveable { mutableStateOf<String?>(null) }
    var identityGeneration by remember { mutableIntStateOf(0) }
    val deviceSnapshots = remember(identityGeneration) { mutableStateMapOf<String, SubscriptionDevicesApi.Snapshot>() }
    val deviceSnapshotTimes = remember(identityGeneration) { mutableMapOf<String, Long>() }
    val deviceRequests = remember { Mutex() }
    var deviceMutationBusy by remember { mutableStateOf(false) }
    var localHwid by remember(store, identityGeneration) { mutableStateOf("") }
    LaunchedEffect(store, identityGeneration) {
        try { localHwid = withContext(Dispatchers.IO) { store.deviceId(SubscriptionFetcher.PHANTOM_ORIGIN) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { snackbar.showSnackbar(error.message ?: "Не удалось прочитать ID устройства") }
    }
    fun cacheDevices(source: String, snapshot: SubscriptionDevicesApi.Snapshot) {
        deviceSnapshots[source] = snapshot
        deviceSnapshotTimes[source] = SystemClock.elapsedRealtime()
    }
    suspend fun loadDevices(source: String, hwid: String, force: Boolean): SubscriptionDevicesApi.Snapshot =
        deviceRequests.withLock {
            val saved = deviceSnapshots[source]
            val age = SystemClock.elapsedRealtime() - (deviceSnapshotTimes[source] ?: 0L)
            if (!force && saved != null && age < 30_000L) saved
            else SubscriptionDevicesApi.list(source, hwid).also { cacheDevices(source, it) }
        }
    val subscriptionForAccess = subscriptions.firstOrNull { it.id == selectedSubId && isSubscriptionLink(it.source) }
        ?: selectedMatch?.first?.takeIf { isSubscriptionLink(it.source) }
        ?: subscriptions.firstOrNull { isSubscriptionLink(it.source) }
    val accessSource = subscriptionForAccess?.source?.takeIf(SubscriptionDevicesApi::supports)
    LaunchedEffect(tab, accessSource, uiVisible, localHwid) {
        if (tab != Destination.SUBSCRIPTIONS) {
            managingDevicesFor = null
            showPurchase = false
            renewPurchaseId = null
        } else if (accessSource != null && uiVisible && localHwid.isNotBlank()) {
            try {
                loadDevices(accessSource, localHwid, force = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Keep the last confirmed account title while offline.
            }
        }
    }
    fun openPurchase(subscriptionId: String? = null, restore: Boolean = false) {
        managingDevicesFor = null
        subscriptions.firstOrNull { it.id == subscriptionId }?.let { renewalRestrictions.remove(it.source) }
        renewPurchaseId = subscriptionId
        restorePurchase = restore
        showPurchase = true
        tab = Destination.SUBSCRIPTIONS
    }
    var exitNetwork by remember { mutableStateOf<ExitNetworkLookup.Info?>(null) }
    var exitLoading by remember { mutableStateOf(false) }
    var exitDetails by remember { mutableStateOf(false) }
    var checkedExitKey by remember { mutableStateOf<String?>(null) }
    var checkedExitAt by remember { mutableLongStateOf(0L) }
    // The app UID is outside Android TUN. Never request network identity without
    // the active authenticated proxy: it would show the mobile/Wi-Fi provider.
    LaunchedEffect(tab, vpnStatus, activeProfileDigest, connectedSinceElapsed, uiVisible) {
        val profileDigest = activeProfileDigest
        if (vpnStatus != "connected" || profileDigest.isNullOrBlank() || connectedSinceElapsed <= 0L) {
            exitNetwork = null
            exitLoading = false
            checkedExitKey = null
        } else if (tab == Destination.HOME && uiVisible) {
            val key = "$profileDigest:$connectedSinceElapsed"
            val now = SystemClock.elapsedRealtime()
            if (key != checkedExitKey || now - checkedExitAt > 10 * 60_000L) {
                exitNetwork = null
                exitLoading = true
                checkedExitKey = key
                checkedExitAt = now
                try {
                    exitNetwork = ExitNetworkLookup.query(context, profileDigest)
                } finally {
                    exitLoading = false
                }
            }
        }
    }
    var favorites by remember { mutableStateOf(prefs.getStringSet("favorite_servers", emptySet()).orEmpty().toSet()) }
    val preferenceChanges = remember { Mutex() }
    fun toggleFavorite(id: String) {
        scope.launch {
            try {
                preferenceChanges.withLock {
                    val before = favorites
                    val next = if (id in before) before - id else before + id
                    withContext(Dispatchers.IO) {
                        DurablePreferences.write(prefs, mapOf("favorite_servers" to next), "Не удалось сохранить избранное")
                    }
                    favorites = next
                }
                softTap()
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { snackbar.showSnackbar(error.message ?: "Не удалось сохранить избранное") }
        }
    }
    fun togglePinned(id: String) {
        scope.launch {
            try {
                preferenceChanges.withLock {
                    val before = pinnedSubId
                    val next = if (before == id) null else id
                    withContext(Dispatchers.IO) {
                        DurablePreferences.write(prefs, mapOf("pinned_sub_id" to next), "Не удалось сохранить закрепление")
                    }
                    pinnedSubId = next
                }
                snackbar.showSnackbar(if (pinnedSubId == id) "Закреплено сверху" else "Откреплено")
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { snackbar.showSnackbar(error.message ?: "Не удалось сохранить закрепление") }
        }
    }
    var refreshFailed by remember { mutableStateOf(emptySet<String>()) }
    var deleteId by remember { mutableStateOf<String?>(null) }
    val lastAttempt = remember { mutableMapOf<String, Long>() }
    fun pingKey(owner: Subscription, server: ServerProfile): String = "${owner.id}:${server.id}"
    fun profileRaws(list: List<Subscription>) = list.flatMap { owner ->
        owner.servers.map { server -> pingKey(owner, server) to server.raw }
    }.toMap()
    val currentProfileRaws by remember { derivedStateOf { profileRaws(subscriptions) } }

    /** Do not carry an old RTT over to a new endpoint with the same JSON remark/id. */
    fun applySubscriptions(list: List<Subscription>) {
        val previous = currentProfileRaws
        val incoming = profileRaws(list)
        latencies.keys.toList().filter { key ->
            incoming[key] == null || previous[key] != incoming[key]
        }.forEach {
            latencies.remove(it)
        }
        nextScanAt.keys.retainAll(list.map { it.id }.toSet())
        scanned.keys.retainAll(list.map { it.id }.toSet())
        scannedWithAutoTuic.keys.retainAll(list.map { it.id }.toSet())
        subscriptions = list
    }

    suspend fun persist(change: (List<Subscription>) -> List<Subscription>) {
        // Large lists (5,000 nodes) must never be serialized/committed on
        // Android's UI thread. Only the Compose state is applied on Main.
        subscriptionChanges.withLock {
            val updated = withContext(Dispatchers.IO) { store.update(change) }
            applySubscriptions(updated)
        }
    }

    suspend fun reloadSubscriptions() {
        try {
            subscriptionChanges.withLock {
                val stored = withContext(Dispatchers.IO) { store.read() }
                if (stored != subscriptions) applySubscriptions(stored)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            snackbar.showSnackbar(error.message ?: "Не удалось прочитать подписки. Сохранённый список оставлен.")
        }
    }

    DisposableEffect(store) {
        val unsubscribe = store.observeChanges { scope.launch { reloadSubscriptions() } }
        onDispose { unsubscribe() }
    }
    fun copyLink(value: String, message: String) {
        if (value.isBlank()) {
            scope.launch { snackbar.showSnackbar("Нет ссылки для копирования") }
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        // Android 13+: suppress plaintext previews of VPN secrets in the system clipboard.
        val clip = ClipData.newPlainText("Phantom", value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        softTap()
        scope.launch { snackbar.showSnackbar(message) }
    }

    fun pasteText(): String {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    fun add(raw: String, customTitle: String? = null, completed: ((Boolean) -> Unit)? = null) {
        if (importBusy) {
            completed?.invoke(false)
            return
        }
        if (raw.isBlank()) {
            scope.launch { snackbar.showSnackbar("Вставьте ссылку подписки") }
            completed?.invoke(false)
            return
        }
        val source = try {
            SubscriptionQuickImport.unwrap(raw)
        } catch (_: IllegalArgumentException) {
            val warning = "Неверная ссылка добавления подписки"
            if (importMode != null) importError = warning
            else scope.launch { snackbar.showSnackbar(warning) }
            completed?.invoke(false)
            return
        }
        if (subscriptions.any { it.source.trim() == source }) {
            val warning = "Эта подписка уже добавлена"
            if (importMode != null) importError = warning
            else scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(warning)
            }
            completed?.invoke(false)
            return
        }
        importBusy = true
        importError = null
        scope.launch {
            var added = false
            val message = try {
                val summary = SubscriptionParser.ImportSummary()
                val remote = isSubscriptionLink(source)
                val importRoute = if (remote) withContext(Dispatchers.IO) {
                    SubscriptionRefresh.currentRoute(context)
                } else null
                val downloaded = if (remote) SubscriptionFetcher.download(context, source,
                    withContext(Dispatchers.IO) { store.deviceId(source) }, vpnRoute = importRoute, summary = summary) else null
                val parsed = withContext(Dispatchers.Default) {
                    SubscriptionParser.parseFeed(downloaded?.body ?: source, customTitle ?: downloaded?.title,
                        refreshing = false, summary = if (remote) null else summary).also {
                        if (downloaded == null) VpnProfilePreflight.validateSubscription(it.servers)
                    }
                }
                val subscription = (if (downloaded != null)
                    SubscriptionMutations.downloaded(parsed, downloaded, source)
                    else parsed).let { imported -> imported.copy(
                        customTitle = customTitle?.takeIf { it.isNotBlank() },
                        title = customTitle?.takeIf { it.isNotBlank() } ?: imported.title)
                    }
                persist { current ->
                    if (remote) SubscriptionRefresh.requireCurrent(context, importRoute)
                    require(current.none { it.source.trim() == source }) {
                        "Эта подписка уже добавлена"
                    }
                    current + subscription
                }
                if (ProfileSelection.resolve(subscriptions.filterNot { it.id == subscription.id },
                        selectedSubId, selectedId, pinnedSubId) == null) {
                    selectedId = subscription.servers.firstOrNull()?.id
                    selectedSubId = subscription.id
                    prefs.edit().putString("selected_server_id", selectedId)
                        .putString("selected_subscription_id", selectedSubId).apply()
                }
                importMode = null
                showImportMenu = false
                softTap()
                // Import has finished before the success snackbar is shown.
                // A second tap must be able to report a duplicate immediately.
                added = true
                summary.message(subscription.servers.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = e.message ?: "Не удалось добавить подписку"
                if (importMode != null) {
                    importError = failure
                    null
                } else failure
            } finally {
                importBusy = false
                completed?.invoke(added)
            }
            message?.let {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(it)
            }
        }
    }

    // Quick import is intentionally a single action; no second paste or confirmation.
    // Only URLs/share links are auto-opened from the clipboard. Arbitrary clipboard
    // text must never trigger a remote request or masquerade as a subscription.
    fun quickImportFromClipboard() {
        if (importBusy) return
        val copied = runCatching { pasteText() }.getOrDefault("")
        if (SubscriptionQuickImport.isSubscriptionLink(copied)) {
            add(copied)
        } else {
            importError = null
            importMode = "url"
        }
    }

    val qrCameraAvailable = remember(context) { hasQrCamera(context) }
    // Read from current Compose configuration on EACH composition, not once at
    // app launch: tablets may rotate between opening Home and tapping Scan.
    val qrLaunchOrientation = if (LocalConfiguration.current.orientation ==
        Configuration.ORIENTATION_LANDSCAPE)
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf { it.isNotBlank() }?.let { scanned ->
            if (TvSubscriptionPairing.isPairingCode(scanned)) {
                incomingPairCode = scanned
                pairingSendError = null
            } else add(scanned)
        }
    }
    fun scanQr() {
        if (!qrCameraAvailable) {
            importMode = "url"
            importError = "Камера недоступна. Введите ссылку подписки."
            return
        }
        runCatching {
            scanLauncher.launch(
                ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setCaptureActivity(PhantomCaptureActivity::class.java)
                    .setPrompt("Наведите камеру на QR-код подписки")
                    // Portrait-only manifest and ZXing lock rotated tablets.
                    // Keep the orientation of the SCREEN that opened the scanner.
                    .setOrientationLocked(false)
                    .addExtra(PhantomCaptureActivity.EXTRA_CAPTURE_ORIENTATION, qrLaunchOrientation)
                    .setBeepEnabled(false)
            )
        }.onFailure {
            importMode = "url"
            importError = "Не удалось открыть камеру. Введите ссылку подписки."
        }
    }

    LaunchedEffect(externalImport, importBusy) {
        if (importBusy) return@LaunchedEffect
        externalImport?.takeIf { it.isNotBlank() }?.let { text ->
            // A browser can open a link while a prior import is finishing.
            // Consume it only when the existing pipeline can accept it.
            onExternalImportConsumed()
            if (TvSubscriptionPairing.isPairingCode(text)) {
                incomingPairCode = text
                pairingSendError = null
            } else {
                tab = Destination.HOME
                showTvPairing = false
                add(text)
            }
        }
    }

    LaunchedEffect(showTvPairing, tvPairGeneration) {
        if (!showTvPairing) return@LaunchedEffect
        tvPairCode = null
        tvPairError = null
        var ownedListener: TvSubscriptionPairing.Listener? = null
        try {
            val listener = TvSubscriptionPairing.listen(context)
            ownedListener = listener
            tvPairListener = listener
            tvPairCode = listener.qrCode
            val saved = listener.receive { source, name ->
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<Boolean> { continuation ->
                        add(source, name) { success ->
                            if (continuation.isActive) continuation.resume(success)
                        }
                    }
                }
            }
            if (saved) {
                showTvPairing = false
            } else {
                tvPairError = "Не удалось сохранить подписку. Закройте окно и попробуйте снова."
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            tvPairError = if (error is java.net.SocketTimeoutException)
                "Время ожидания истекло. Откройте QR ещё раз."
                else error.message ?: "Не удалось принять подписку. Повторите попытку."
        } finally {
            // Each QR generation owns only its listener. A delayed old receive
            // must never close a listener installed by a newer generation.
            ownedListener?.close()
            if (tvPairListener === ownedListener) tvPairListener = null
        }
    }

    DisposableEffect(Unit) {
        onDispose { tvPairListener?.close() }
    }

    suspend fun refreshOwner(item: Subscription, quiet: Boolean): String? {
        if (!isSubscriptionLink(item.source)) {
            return "Для обновления нужна URL-ссылка подписки"
        }
        if (item.id in refreshing) return null
        lastAttempt[item.id] = System.currentTimeMillis()
        refreshing = refreshing + item.id
        val checkingNode = !quiet && PhantomVpnService.isTunnelActive(vpnStatus)
        return try {
            // Commit only a fully prepared result. A timeout must not interrupt storage.
            val (updated, vpnRoute) = SubscriptionRefresh.withBudget(manual = !quiet) {
                val route = withContext(Dispatchers.IO) {
                    if (quiet) SubscriptionRefresh.currentRoute(context)
                    else SubscriptionRefresh.route(context, vpnStatus, activeProfileDigest, connectedSinceElapsed)
                }
                val remote = SubscriptionFetcher.download(
                    context, item.source, withContext(Dispatchers.IO) { store.deviceId(item.source) }, item,
                    vpnRoute = route, manual = !quiet)
                val refreshed = withContext(Dispatchers.Default) {
                    val parsed = SubscriptionParser.parse(remote.body, item.customTitle ?: remote.title ?: item.title)
                    SubscriptionMutations.downloaded(parsed, remote, item.source, item)
                }
                refreshed to route
            }
            persist { current ->
                SubscriptionRefresh.requireCurrent(context, vpnRoute)
                // Fail the manual action if its owner was deleted or its URL
                // changed while downloading. Never report a false success.
                SubscriptionMutations.replaceDownloaded(
                    current, item, updated, strict = true
                )
            }
            refreshFailed = refreshFailed - item.id
            if (!quiet) softTap()
            "Подписка обновлена"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            refreshFailed = refreshFailed + item.id
            when {
                !quiet && vpnStatus == PhantomVpnService.STATUS_STARTING ->
                    "Дождитесь подключения VPN и повторите проверку"
                !quiet -> SubscriptionRefreshErrors.describe(e, checkingNode)
                else -> "Не удалось обновить подписку"
            }
        } finally {
            refreshing = refreshing - item.id
        }
    }

    suspend fun refresh(item: Subscription, quiet: Boolean = false) {
        var message: String? = null
        val started = SubscriptionRefreshQueue.shared.run(item.id, automatic = quiet) {
            if (!quiet || subscriptions.any { it.id == item.id && it.source == item.source &&
                    it.updatedAt == item.updatedAt }) message = refreshOwner(item, quiet)
        }
        if (!quiet) {
            val text = if (started) message ?: return else "Подписка уже обновляется"
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text)
        }
    }

    fun probeSubscription(item: Subscription, notify: Boolean = true, tuicOnly: Boolean = false) {
        if (settling || (!notify && (!uiVisible || pingNetwork == null))) return
        val generation = pingGeneration
        val autoTuic = LatencyProbe.autoTuicEnabled(context)
        if (item.id in probing || (!notify && scanned[item.id] == item.servers &&
                    scannedWithAutoTuic[item.id] == autoTuic &&
                    SystemClock.elapsedRealtime() < (nextScanAt[item.id] ?: Long.MAX_VALUE))) return
        probing = probing + item.id
        // A manually requested TUIC probe must not suppress later automatic
        // TCP pings for another protocol in the same subscription.
        if (!tuicOnly) {
            scanned[item.id] = item.servers
            scannedWithAutoTuic[item.id] = autoTuic
        }
        pingJobs[item.id] = scope.launch {
            val message = try {
                val probeOrder = item.servers.filter {
                    ProtocolSupport.isSupported(it.scheme) &&
                        (if (tuicOnly) ProtocolSupport.usesNativeLatency(it.scheme)
                         else (notify || ProtocolSupport.shouldAutoProbe(it.scheme, autoTuic)))
                }.sortedByDescending { item.id == selectedMatch?.first?.id && it.id == selected?.id }
                val remaining = probeOrder.iterator()
                // Keep individual failures local: a broken TUIC JNI/session
                // must not cancel healthy VLESS, HY2 or XHTTP pings.
                val outcomes = mutableListOf<Pair<String, Boolean>>()
                for (server in probeOrder) measuring[pingKey(item, server)] = server.raw
                coroutineScope {
                    repeat(minOf(8, probeOrder.size)) {
                        launch {
                            while (generation == pingGeneration && remaining.hasNext()) {
                                val server = remaining.next()
                                val key = pingKey(item, server)
                                val ping = try {
                                    LatencyProbe.measureServer(context.applicationContext, server)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    null
                                }
                                if (generation != pingGeneration) break
                                val result = ping?.milliseconds
                                if (currentProfileRaws[key] == server.raw) {
                                    if (result == null) latencies.remove(key) else latencies[key] = result
                                    val label = if (ping?.isHysteria == true) "Hysteria2" else when (server.scheme.lowercase(Locale.ROOT)) {
                                        "tuic" -> "TUIC"
                                        "hysteria2", "hy2", "hysteria" -> "Hysteria2"
                                        "anytls" -> "AnyTLS"
                                        "vless" -> "VLESS"
                                        "vmess" -> "VMess"
                                        "trojan" -> "Trojan"
                                        "ss", "shadowsocks" -> "Shadowsocks"
                                        else -> "Другой"
                                    }
                                    outcomes.add(label to (result != null))
                                }
                                measuring.remove(key)
                            }
                        }
                    }
                }
                if (!tuicOnly && generation == pingGeneration) {
                    nextScanAt[item.id] = SystemClock.elapsedRealtime() +
                        if (outcomes.any { !it.second }) 45_000L else 300_000L
                }
                // No server domains, profile names, URLs, keys, or payloads are
                // logged. This can be copied from Settings > VPN journal when
                // one phone returns dashes while another displays numbers.
                if (notify || outcomes.any { !it.second }) {
                    val summary = outcomes.groupBy { it.first }.entries
                        .sortedBy { it.key }
                        .joinToString(", ") { (name, samples) ->
                            "$name ${samples.count { it.second }}/${samples.size}"
                        }
                    val networkStatus = runCatching {
                        val manager = context.getSystemService(ConnectivityManager::class.java)
                        val network = manager.physicalNetwork()
                        val caps = network?.let(manager::getNetworkCapabilities)
                        val type = when {
                            network == null -> "нет физической сети"
                            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
                            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "мобильная"
                            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
                            else -> "другая"
                        }
                        val verified = caps?.hasCapability(
                            android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                        "$type; Android проверил интернет: ${if (verified) "да" else "нет"}"
                    }.getOrDefault("информация о сети недоступна")
                    withContext(Dispatchers.IO) {
                        VpnEventLog.record(context.applicationContext, "ping",
                            "Результаты: ${outcomes.count { it.second }}/${outcomes.size}; " +
                                "сеть: $networkStatus; $summary")
                    }
                }
                when {
                    !notify -> ""
                    outcomes.any { it.second } -> "Проверка задержки завершена"
                    else -> "Не получено ни одного результата проверки. Подробности: Настройки → Журнал VPN"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "Не удалось проверить задержку"
            } finally {
                if (generation == pingGeneration) {
                    item.servers.forEach { measuring.remove(pingKey(item, it)) }
                    probing = probing - item.id
                    pingJobs.remove(item.id)
                }
            }
            if (notify) snackbar.showSnackbar(message)
        }
    }

    LaunchedEffect(refreshVersion) {
        reloadSubscriptions()
    }

    // Only the visible Home starts passive checks. WorkManager owns background refresh.
    // In-flight saves remain children of the screen scope, not of the visibility loop.
    LaunchedEffect(uiVisible, tab) {
        if (!uiVisible || tab !in setOf(Destination.HOME, Destination.SERVERS)) return@LaunchedEffect
        delay(3000)
        while (true) {
            val now = System.currentTimeMillis()
            subscriptions.filter { item ->
                isSubscriptionLink(item.source) &&
                    SubscriptionRefreshTiming.isDue(now, item.updatedAt, item.updateIntervalSeconds) &&
                    now - (lastAttempt[item.id] ?: 0L) >= 15 * 60_000L &&
                    item.id !in refreshing
            }.forEach { item -> scope.launch { refresh(item, quiet = true) } }
            delay(60_000)
        }
    }

    var availableUpdate by OtaUiState.availableUpdate
    var otaChecking by OtaUiState.otaChecking
    var otaDownload by OtaUiState.otaDownload
    var otaDownloadJob by OtaUiState.otaDownloadJob
    var otaProgress by OtaUiState.otaProgress
    var otaSpeed by OtaUiState.otaSpeed
    var otaTransferMode by OtaUiState.otaTransferMode
    var otaFile by OtaUiState.otaFile
    var otaError by OtaUiState.otaError
    var otaDismissed by OtaUiState.otaDismissed
    var showOtaSheet by OtaUiState.showOtaSheet
    var otaMinimized by OtaUiState.otaMinimized
    var openBackupFromOta by remember { mutableStateOf(false) }
    var otaManuallyRequested by OtaUiState.otaManuallyRequested
    var lastOtaCheck by OtaUiState.lastOtaCheck
    var lastOtaAttempt by OtaUiState.lastOtaAttempt
    var otaChannelEpoch by OtaUiState.otaChannelEpoch

    val installerError by PhantomUpdateInstallReceiver.installError.collectAsState()
    LaunchedEffect(installerError) {
        if (installerError != null) {
            otaError = installerError
            if (availableUpdate != null && !showOtaSheet) otaMinimized = true
        }
    }
    LaunchedEffect(refreshVersion, otaDownload) {
        if (!otaDownload && otaDownloadJob?.isActive != true) {
            try {
                if (PhantomUpdates.resumePendingInstall(appContext)) otaError = null
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                // A temporary installer/storage failure must retain the verified operation.
                otaError = error.message ?: "Не удалось продолжить установку"
            }
        }
    }

    // Retry after network failures on a later foreground, instead of suppressing OTA for six hours.
    LaunchedEffect(refreshVersion, otaChannelEpoch) {
        if (PersonalOta.standalone && !PersonalOta.enrolled(context)) return@LaunchedEffect
        val requestEpoch = otaChannelEpoch
        val now = System.currentTimeMillis()
        if (!otaDownload && otaDownloadJob?.isActive != true &&
            now - lastOtaCheck >= 6L * 60 * 60 * 1000L &&
            now - lastOtaAttempt >= 2L * 60 * 1000L) {
            lastOtaAttempt = now
            try {
                val result = PhantomUpdates.check(context)
                if (requestEpoch != otaChannelEpoch || otaDownloadJob?.isActive == true) return@LaunchedEffect
                lastOtaCheck = System.currentTimeMillis()
                if (result?.version != availableUpdate?.version) {
                    otaFile = null
                    otaDismissed = false
                    otaMinimized = false
                }
                availableUpdate = result
                val channelRequested = requestEpoch != OtaUiState.handledChannelEpoch
                OtaUiState.handledChannelEpoch = requestEpoch
                if (result != null && (channelRequested || UpdatePromptPolicy.shouldShow(
                        System.currentTimeMillis(), prefs.getLong(UpdatePromptPolicy.LAST_SHOWN, 0L)))) {
                    otaDismissed = false
                    // Activating Beta in Settings should show a newly
                    // available update right away, without leaving Settings.
                    otaManuallyRequested = channelRequested
                    showOtaSheet = true
                }
                otaError = null
            } catch (_: Exception) {
                // Existing VPN functionality must not depend on the update service.
            }
        }
    }

    fun openExternalUrl(url: String, fromUpdateDialog: Boolean) {
        val message = try {
            context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE))
            return
        } catch (_: android.content.ActivityNotFoundException) {
            "На устройстве нет браузера для открытия ссылки."
        } catch (_: SecurityException) {
            "Android не разрешил открыть ссылку в браузере."
        }
        if (fromUpdateDialog) otaError = message
        else scope.launch { snackbar.showSnackbar(message) }
    }

    fun openUrl(url: String) = openExternalUrl(url, fromUpdateDialog = false)

    fun checkAppUpdateNow() {
        if (otaChecking || otaDownload) return
        snackbar.currentSnackbarData?.takeIf { it.visuals.actionLabel != null }?.dismiss()
        otaChecking = true
        val requestEpoch = otaChannelEpoch
        scope.launch {
            val failureMessage: String
            try {
                val result = PhantomUpdates.check(context)
                if (requestEpoch != otaChannelEpoch) return@launch
                lastOtaCheck = System.currentTimeMillis()
                lastOtaAttempt = lastOtaCheck
                if (result?.version != availableUpdate?.version) otaFile = null
                availableUpdate = result
                otaError = null
                if (result != null) {
                    otaDismissed = false
                    otaManuallyRequested = true
                    otaMinimized = false
                    showOtaSheet = true
                } else {
                    showOtaSheet = false
                    snackbar.showSnackbar("Установлена актуальная версия")
                }
                return@launch
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (requestEpoch != otaChannelEpoch) return@launch
                failureMessage = PhantomUpdates.checkErrorMessage(failure)
            } finally {
                // A manual retry must not wait for the recovery notice to time out.
                otaChecking = false
            }
            val action = snackbar.showSnackbar(
                failureMessage,
                actionLabel = if (PersonalOta.standalone) null else "Скачать APK",
                duration = SnackbarDuration.Long,
            )
            if (!PersonalOta.standalone && action == SnackbarResult.ActionPerformed && requestEpoch == otaChannelEpoch) {
                openUrl(PhantomUpdates.STABLE_MIRROR_URL)
            }
        }
    }

    fun startOtaInstall() {
        if (otaDownload || otaDownloadJob?.isActive == true) return
        val release = availableUpdate ?: return
        // Reject stale offers from a different application.
        if (!PhantomUpdates.channelAllows(release)) {
            availableUpdate = null
            showOtaSheet = false
            return
        }
        otaError = null
        PhantomUpdateInstallReceiver.installError.value = null
        otaDownload = true
        val requestEpoch = otaChannelEpoch
        otaDownloadJob = OtaUiState.scope.launch {
            try {
                otaProgress = 0
                otaSpeed = 0L
                otaTransferMode = ""
                val file = PhantomUpdates.download(appContext, release,
                    onProgress = { otaProgress = it },
                    onSpeed = { otaSpeed = it },
                    onStatus = { otaTransferMode = it })
                if (requestEpoch != otaChannelEpoch) return@launch
                otaFile = file
                if (!PhantomUpdates.channelAllows(release)) {
                    otaError = "Канал обновлений изменён. Проверьте новую версию."
                    return@launch
                }
                otaTransferMode = "Подготовка установки"
                otaSpeed = 0L
                val launched = PhantomUpdates.openInstaller(appContext, file, release)
                if (!launched && requestEpoch == otaChannelEpoch) {
                    otaError = if (!appContext.packageManager.canRequestPackageInstalls())
                        "Разрешите установку из ${appContext.getString(xyz.wraithnet.phantom.R.string.app_name)}. Затем установка продолжится сама."
                    else "Вернитесь в Phantom для продолжения установки"
                }
            } catch (_: CancellationException) {
                if (requestEpoch == otaChannelEpoch) otaError = "Загрузка остановлена. Можно продолжить."
            } catch (e: Exception) {
                if (requestEpoch == otaChannelEpoch) {
                    otaFile = null
                    otaError = e.message ?: "Не удалось установить обновление"
                }
            } finally {
                otaDownload = false
                otaDownloadJob = null
            }
        }
    }

    // TV and real tablets have their own wide Home, not a stretched phone page.
    val tv = isTelevision()
    val wideTablet = !tv &&
        LocalConfiguration.current.smallestScreenWidthDp >= 600
    var selectionGeneration by remember { mutableLongStateOf(0L) }
    var stopGeneration by remember { mutableLongStateOf(0L) }
    val selectionWrites = remember { Mutex() }
    val latestStatus by rememberUpdatedState(vpnStatus)
    val latestActiveDigest by rememberUpdatedState(activeProfileDigest)
    fun stopFromHome() {
        // A selection already saving may still become the default for the next start.
        // It must not turn a VPN back on after the user pressed Stop.
        stopGeneration++
        onStopVpn()
    }
    val onServerPicked: (Subscription, ServerProfile) -> Unit = { owner, server ->
        if (!ProtocolSupport.isSupported(server.scheme)) {
            scope.launch { snackbar.showSnackbar("Этот протокол пока не поддерживается") }
        } else {
            val generation = ++selectionGeneration
            val stopAtPick = stopGeneration
            scope.launch {
                try {
                    selectionWrites.withLock {
                        if (generation != selectionGeneration) return@withLock
                        // Confirm encrypted storage before changing selection or reconnecting.
                        subscriptionChanges.withLock {
                            val updated = withContext(Dispatchers.IO) { store.select(owner, server) }
                            applySubscriptions(updated)
                        }
                        if (generation != selectionGeneration) return@withLock
                        val profileDigest = withContext(Dispatchers.IO) {
                            DurablePreferences.write(prefs, mapOf("selected_server_id" to server.id,
                                "selected_subscription_id" to owner.id), "Не удалось сохранить выбранный сервер")
                            ActiveVpnSubscriptionProxy.digestForProfile(server.raw)
                        }
                        if (generation != selectionGeneration) return@withLock
                        val changed = selectedSubId != owner.id || selectedId != server.id ||
                            latestActiveDigest != profileDigest
                        selectedId = server.id
                        selectedSubId = owner.id
                        softTap()
                        if (changed && stopAtPick == stopGeneration &&
                            (PhantomVpnService.isTunnelActive(latestStatus) || latestStatus == PhantomVpnService.STATUS_STARTING)) {
                            onStartVpn(server.raw)
                        }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    if (generation == selectionGeneration) {
                        snackbar.showSnackbar(error.message ?: "Не удалось сохранить выбранный сервер")
                    }
                }
            }
        }
    }
    BackHandler(enabled = tab != Destination.HOME) { if (!deviceMutationBusy) tab = Destination.HOME }
    var showErrorDetails by remember { mutableStateOf(false) }
    val displayVpnStatus = if (vpnStatus == "degraded" && connectedSinceElapsed == 0L && vpnError.isBlank())
        "starting" else vpnStatus
    // A connected card describes the owner of the actual TUN profile, not
    // a different subscription tapped while the VPN is running.
    val carbonProfile = if (vpnStatus == "connected" || vpnStatus == "degraded") {
        activeMatch ?: selectedMatch.takeIf { activeProfileDigest.isNullOrBlank() }
    } else selectedMatch
    val carbonSubscription = carbonProfile?.first?.let {
        subscriptionDisplayName(it, subscriptions)
    } ?: if (vpnStatus == "connected" || vpnStatus == "degraded") "Подписка определяется"
        else "Подписка не выбрана"
    LaunchedEffect(tv, tab) {
        if (tv && tab == Destination.SERVERS) tab = Destination.HOME
    }
    // On an empty television installation the useful QR is a receiver code:
    // scan it using Phantom on the phone and choose the subscription to send.
    // Do not auto-open the camera scanner (TV has no camera).
    LaunchedEffect(tv, subscriptions.isEmpty(), importBusy, externalImport) {
        // A deep link may be importing a profile during cold start; do not
        // overlay the pairing QR over it. Importing from the phone also updates
        // subscriptions BEFORE the encrypted receiver sends its ACK. Never
        // auto-close the QR on that update: only the receiver closes after ACK.
        if (tv && subscriptions.isEmpty() && !importBusy && externalImport.isNullOrBlank()) {
            showTvPairing = true
        }
    }
    Scaffold(
        // The status inset is outside the content gradient. Paint it with the
        // gradient's first stop, preserving the existing safe-area geometry.
        containerColor = if (tv) MaterialTheme.colorScheme.background
            else MaterialTheme.colorScheme.phantomPageTop(),
        contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = if (tv) Modifier.padding(horizontal = 10.dp, vertical = 8.dp) else Modifier,
        topBar = {
            if (!tv && tab != Destination.HOME && tab != Destination.SERVERS)
                Box(Modifier.statusBarsPadding()) {
                PageTitle(
                    tab,
                    exit = if (vpnStatus == "connected") exitNetwork else null,
                    checkingExit = vpnStatus == "connected" && exitLoading,
                    openExit = { exitDetails = true },
                )
            }
        },
        bottomBar = {
            // Only the tab strip is fixed. All Home content, including import actions
            // and every provider/server row, belongs to one parent LazyColumn.
            if (!tv) TabBar(tab) { next ->
                if (!deviceMutationBusy) tab = next
                // Returning to Home or tapping its selected tab starts at the top
                // of the SAME lazy page. No server-only nested scrolling.
                if (next == Destination.HOME) {
                    scope.launch { unifiedHomeListState.scrollToItem(0) }
                }
            }
        }
    ) { inner ->
        val colors = MaterialTheme.colorScheme
        Row(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner)
            .background(colors.phantomPageBrush())) {
            if (tv) TvSideNavigation(tab) { if (!deviceMutationBusy) tab = it }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (otaMinimized && !showOtaSheet && availableUpdate != null) {
                    OtaCompactBanner(availableUpdate!!.version, otaDownload, otaProgress, otaSpeed,
                        otaError, otaFile?.exists() == true,
                        onOpen = { otaMinimized = false; otaManuallyRequested = true; showOtaSheet = true })
                }
                if (tv && tab != Destination.HOME) PageTitle(
                    tab,
                    exit = if (vpnStatus == "connected") exitNetwork else null,
                    checkingExit = vpnStatus == "connected" && exitLoading,
                    openExit = { exitDetails = true },
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (tab) {
                Destination.HOME, Destination.SERVERS -> {
                    if ((tv || wideTablet) && tab == Destination.HOME) {
                        WideHomeDashboard(
                            status = displayVpnStatus,
                            selected = selectedMatch,
                            download = downloadBytes,
                            upload = uploadBytes,
                            seconds = 0L,
                            connectedSinceElapsed = connectedSinceElapsed,
                            activeServerName = activeServerName,
                            activeSelected = activeMatch,
                            activeTransport = activeTransport,
                            subscriptions = subscriptions,
                            pinnedId = pinnedSubId,
                            favorites = favorites,
                            latency = latencies,
                            measuring = measuring,
                            refreshing = refreshing,
                            probing = probing,
                            failed = refreshFailed,
                            importing = importBusy,
                            focusEpoch = refreshVersion,
                            modalVisible = showTvPairing || showImportMenu ||
                                importMode != null || qrSource != null || activeSubMenu != null ||
                                (showOtaSheet && availableUpdate != null),
                            onToggle = {
                                softTap()
                                when {
                                    (PhantomVpnService.isTunnelActive(vpnStatus) || vpnStatus == PhantomVpnService.STATUS_STARTING) -> stopFromHome()
                                    selected == null -> showImportMenu = true
                                    else -> onStartVpn(selected.raw)
                                }
                            },
                            onSelect = onServerPicked,
                            onRefresh = { sub -> scope.launch { refresh(sub) } },
                            onManage = { activeSubMenu = it.id },
                            onProbe = { sub -> probeSubscription(sub, notify = false) },
                            onManualPing = { sub -> probeSubscription(sub, notify = true) },
                            onFavorite = ::toggleFavorite,
                            onImport = { showImportMenu = true },
                            onPairQr = if (tv) ({ showTvPairing = true }) else null,
                            onScanQr = if (!tv && qrCameraAvailable) ::scanQr else null,
                            onShowError = if (vpnStatus in setOf("error", "degraded") && vpnError.isNotBlank())
                                ({ showErrorDetails = true }) else null,
                            onOpenUrl = ::openUrl,
                            exit = if (vpnStatus == "connected") exitNetwork else null,
                            checkingExit = vpnStatus == "connected" && exitLoading,
                            openExit = { exitDetails = true },
                            sharedExpansion = subscriptionExpansion, pingGeneration = pingGeneration + retryTick,
                        )
                    } else {
                        serverPageState.SaveableStateProvider("servers") {
                    ServersPage(subscriptions, selectedMatch, pinnedSubId, favorites, latencies,
                        probing = probing, measuring = measuring, refreshing = refreshing, failed = refreshFailed,
                        onRefresh = { sub -> scope.launch { refresh(sub) } },
                        manage = { activeSubMenu = it.id },
                        onAutoProbe = { sub -> probeSubscription(sub, notify = false) },
                        onManualPing = { sub -> probeSubscription(sub, notify = true) },
                        favorite = ::toggleFavorite, choose = onServerPicked, openUrl = ::openUrl,
                        sharedExpansion = subscriptionExpansion, pingGeneration = pingGeneration + retryTick,
                        header = if (tv) null else ({
                            Column {
                                PageTitle(Destination.HOME,
                                    exit = if (vpnStatus == "connected") exitNetwork else null,
                                    checkingExit = vpnStatus == "connected" && exitLoading,
                                    openExit = { exitDetails = true })
                                ConnectionPage(displayVpnStatus, 0L,
                                    connectedSinceElapsed = connectedSinceElapsed,
                                                    toggle = {
                                                        softTap()
                                                        when {
                                                            (PhantomVpnService.isTunnelActive(vpnStatus) || vpnStatus == PhantomVpnService.STATUS_STARTING) -> stopFromHome()
                                                            selected == null -> { showImportMenu = true }
                                                            else -> onStartVpn(selected.raw)
                                                        }
                                                    },
                                                    error = if (vpnStatus in setOf("error", "degraded") && vpnError.isNotBlank()) ({ showErrorDetails = true }) else null,
                                                    hasSubscriptions = subscriptions.isNotEmpty(),
                                                    tvFocusEpoch = refreshVersion,
                                                    tvModalVisible = showTvPairing || showImportMenu ||
                                                        importMode != null || qrSource != null || activeSubMenu != null,
                                    embedded = true,
                                    subscriptionLabel = carbonSubscription)
                                if (subscriptions.isNotEmpty()) Spacer(Modifier.height(5.dp))
                                if (subscriptions.isEmpty()) {
                                    ConnectionImportActions(
                                        onOpenImport = { showImportMenu = true },
                                        onScanQr = if (qrCameraAvailable) ::scanQr else null,
                                        hasSubscriptions = false,
                                        importing = importBusy)
                                }
                                // Subscription cards start directly under the connection
                                // status; no extra country card or redundant section title.
                            }
                        }),
                        footer = if (tv || subscriptions.isEmpty()) null else ({
                            ConnectionImportActions(
                                onOpenImport = { showImportMenu = true },
                                onScanQr = if (qrCameraAvailable) ::scanQr else null,
                                hasSubscriptions = true,
                                importing = importBusy)
                        }),
                        listState = if (tv) null else unifiedHomeListState,
                        activeSelected = activeMatch, activeTransport = activeTransport)
                        }
                    }
                }
                Destination.SUBSCRIPTIONS -> {
                    val deviceOwner = managingDevicesFor?.let { id ->
                        subscriptions.firstOrNull { it.id == id }
                    }?.takeIf { SubscriptionDevicesApi.supports(it.source) }
                    val renewalOwner = subscriptions.firstOrNull { it.id == renewPurchaseId }
                    if (showPurchase && (renewPurchaseId == null || renewalOwner != null)) {
                        key(renewalOwner?.id, renewalOwner?.source) {
                            NativePurchaseScreen(
                                back = { showPurchase = false; renewPurchaseId = null },
                                client = purchaseStore,
                                startRecovery = restorePurchase,
                                renewSource = renewalOwner?.source,
                                renewTitle = renewalOwner?.let { deviceSnapshots[it.source]?.title ?: subscriptionAccountLabel(it) },
                                onRenewalUnavailable = { message ->
                                    renewalOwner?.let { renewalRestrictions[it.source] = message }
                                    showPurchase = false
                                    renewPurchaseId = null
                                },
                                refreshVersion = refreshVersion,
                                copySubscription = { copyLink(it, "Подписка скопирована") },
                            )
                        }
                    } else if (deviceOwner != null) {
                        key(deviceOwner.id, deviceOwner.source) {
                            NativeDevicesScreen(deviceOwner, localHwid,
                                back = { managingDevicesFor = null },
                                initialSnapshot = deviceSnapshots[deviceOwner.source],
                                initialLoad = { source, hwid -> loadDevices(source, hwid, force = false) },
                                load = { source, hwid -> loadDevices(source, hwid, force = true) },
                                remove = { source, hwid, id ->
                                    deviceRequests.withLock {
                                        SubscriptionDevicesApi.remove(source, hwid, id)
                                            .also { cacheDevices(source, it) }
                                    }
                                },
                                removeAll = { source, hwid, ids ->
                                    deviceRequests.withLock {
                                        SubscriptionDevicesApi.removeAll(source, hwid, ids)
                                            .also { cacheDevices(source, it) }
                                    }
                                },
                                onBusyChange = { deviceMutationBusy = it })
                        }
                    } else {
                        SubscriptionOverview(
                            hasSavedInvoice = hasSavedInvoice,
                            openPurchase = { openPurchase() },
                            openRecovery = { openPurchase(restore = true) },
                            accessCard = {
                                subscriptionForAccess?.let { subscription ->
                                    SubscriptionAccessCard(
                                        subscription = subscription,
                                        accountTitleOverride = accessSource?.let { deviceSnapshots[it]?.title },
                                        openDevices = { managingDevicesFor = subscription.id },
                                        openRenewal = { openPurchase(subscription.id) },
                                        renewalUnavailable = renewalRestrictions[subscription.source],
                                    )
                                }
                            },
                        )
                    }
                }
                Destination.SETTINGS -> PhantomSettings(
                    vpnStatus = vpnStatus, activeDigest = activeProfileDigest, sessionStart = connectedSinceElapsed,
                    onThemeChange = onThemeChange,
                    openBackupRequest = openBackupFromOta,
                    onBackupRequestHandled = { openBackupFromOta = false },
                    onCheckAppUpdate = ::checkAppUpdateNow,
                    onOpenWebsite = { openUrl("https://phantom.veor.pro/") },
                    onBetaActivated = {
                        otaDownloadJob?.cancel()
                        availableUpdate = null
                        otaFile = null
                        PhantomUpdates.clearPendingInstall(appContext)
                        otaTransferMode = ""
                        showOtaSheet = false
                        otaMinimized = false
                        otaDismissed = false
                        otaManuallyRequested = false
                        lastOtaCheck = 0L
                        lastOtaAttempt = 0L
                        otaChannelEpoch++ // Fresh check; ignore the six-hour cache.
                    },
                    onBackupRestored = {
                        identityGeneration++
                        scope.launch { reloadSubscriptions() }
                        selectedId = prefs.getString("selected_server_id", null)
                        selectedSubId = prefs.getString("selected_subscription_id", null)
                        pinnedSubId = prefs.getString("pinned_sub_id", null)
                        favorites = prefs.getStringSet("favorite_servers", emptySet()).orEmpty().toSet()
                        onThemeChange(PhantomThemeMode.fromStored(prefs.getString("theme", null)))
                        PhantomAutoUpdateWorker.schedule(context.applicationContext)
                        otaDownloadJob?.cancel()
                        availableUpdate = null
                        otaFile = null
                        PhantomUpdates.clearPendingInstall(appContext)
                        otaTransferMode = ""
                        showOtaSheet = false
                        otaMinimized = false
                        otaDismissed = false
                        otaManuallyRequested = false
                        lastOtaCheck = 0L
                        lastOtaAttempt = 0L
                        otaChannelEpoch++
                        tab = Destination.HOME
                        scope.launch { snackbar.showSnackbar("Резервная копия восстановлена") }
                    })
            }
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth().padding(horizontal = 30.dp, vertical = 14.dp),
                snackbar = { data ->
                    if (data.visuals.actionLabel != null) {
                        OtaActionSnackbar(data, tv)
                    } else Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        shape = RoundedCornerShape(13.dp),
                        border = BorderStroke(1.dp,
                            MaterialTheme.colorScheme.outline.copy(alpha = .4f)),
                        shadowElevation = 3.dp
                    ) {
                        Text(data.visuals.message,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            fontSize = 12.sp, maxLines = 2, textAlign = TextAlign.Center)
                    }
                }
            )
                }

            }
        }
    }
    if (showOtaSheet && availableUpdate != null &&
        (tab != Destination.SETTINGS || otaManuallyRequested) &&
        !showImportMenu && activeSubMenu == null && importMode == null) {
        LaunchedEffect(availableUpdate!!.version) {
            prefs.edit().putLong(UpdatePromptPolicy.LAST_SHOWN, System.currentTimeMillis()).apply()
        }
        var signingMismatch by remember(appContext, availableUpdate!!.version) { mutableStateOf(false) }
        LaunchedEffect(appContext, availableUpdate!!.version) {
            signingMismatch = withContext(Dispatchers.IO) { PhantomUpdates.hasOfficialSigningCertificate(appContext) == false }
        }
        AppUpdateSheet(
            release = availableUpdate!!,
            downloading = otaDownload,
            progress = otaProgress,
            speedBytesPerSecond = otaSpeed,
            readyToInstall = otaFile?.exists() == true,
            transferMode = otaTransferMode,
            error = otaError,
            onLater = { showOtaSheet = false; otaMinimized = false; otaDismissed = true },
            onMinimize = { showOtaSheet = false; otaMinimized = true; otaDismissed = true },
            onUpdate = { softTap(); startOtaInstall() },
            onDownloadInBrowser = {
                availableUpdate?.takeIf { !PersonalOta.standalone && PhantomUpdates.channelAllows(it) }?.let {
                    openExternalUrl(PhantomUpdates.STABLE_MIRROR_URL,
                        fromUpdateDialog = true)
                }
            },
            signingMismatch = signingMismatch,
            onOpenBackup = {
                showOtaSheet = false
                otaDismissed = true
                openBackupFromOta = true
                tab = Destination.SETTINGS
            },
            onCancelDownload = {
                otaDownloadJob?.cancel()
                PhantomUpdates.clearPendingInstall(appContext)
                otaError = "Загрузка остановлена. Можно продолжить."
            },
        )
    }

    if (showImportMenu) {
        ModalBottomSheet(
            onDismissRequest = { showImportMenu = false },
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text("Добавить конфигурацию",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                if (tv) {
                    Text("Чтобы отправить подписку с телефона, выберите «Добавить с телефона» " +
                        "и отсканируйте QR-код телевизора в Phantom. Также можно ввести URL пультом.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                if (tv) funActionRow("Добавить с телефона", Icons.Default.QrCode) {
                    showImportMenu = false
                    showTvPairing = true
                }
                funActionRow("Ссылка подписки", Icons.Default.Link) {
                    showImportMenu = false; importMode = "url"
                }
                funActionRow("Из буфера обмена", Icons.Default.ContentPaste) {
                    showImportMenu = false; quickImportFromClipboard()
                }
                if (!tv && qrCameraAvailable) funActionRow("Сканировать QR", Icons.Default.QrCodeScanner) {
                    showImportMenu = false
                    scanQr()
                }
                funActionRow("Ручной ввод", Icons.Default.Edit) {
                    showImportMenu = false; importMode = "manual"
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (exitDetails && vpnStatus == "connected" && exitNetwork != null) {
        val identity = exitNetwork!!
        AlertDialog(
            onDismissRequest = { exitDetails = false },
            title = { Text("Сеть выхода VPN") },
            text = {
                Text(identity.flag() + " " + identity.countryName() +
                    "\nОрганизация: " + identity.network +
                    (if (identity.asn.isNotBlank()) "\n" + identity.asn else "") +
                    "\nIP: " + identity.ip +
                    "\nИсточник: ipwho.is" +
                    "\n\nЭто оператор IP-сети выхода, а не обязательно название продавца VPS.")
            },
            confirmButton = {
                TextButton(onClick = { exitDetails = false }) { Text("Закрыть") }
            }
        )
    }
    if (showErrorDetails && vpnError.isNotBlank()) {
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(22.dp),
            onDismissRequest = { showErrorDetails = false },
            title = { Text("Ошибка подключения") },
            text = { Text(vpnError, fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { showErrorDetails = false }) { Text("Закрыть") } }
        )
    }

    if (showTvPairing) {
        AlertDialog(
            onDismissRequest = { showTvPairing = false },
            title = { Text("Добавить с телефона") },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.widthIn(max = 380.dp),
                ) {
                    Text("Телевизор и телефон должны быть в одной локальной сети. " +
                        "В Phantom на телефоне нажмите QR, отсканируйте код на ТВ " +
                        "и выберите подписку для отправки. Оба устройства должны быть в одной сети без изоляции клиентов.",
                        style = MaterialTheme.typography.bodyMedium)
                    tvPairCode?.let { code ->
                        val image = remember(code) {
                            runCatching {
                                val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                                    code, com.google.zxing.BarcodeFormat.QR_CODE, 540, 540,
                                    mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8"))
                                com.journeyapps.barcodescanner.BarcodeEncoder()
                                    .createBitmap(matrix).asImageBitmap()
                            }.getOrNull()
                        }
                        if (image != null) {
                            Surface(color = androidx.compose.ui.graphics.Color.White) {
                                Image(image, "QR-код передачи подписки",
                                    Modifier.size(284.dp).padding(8.dp))
                            }
                        } else Text("Не удалось сформировать QR",
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (tvPairCode == null && tvPairError == null) {
                        CircularProgressIndicator(Modifier.size(26.dp))
                        Text("Подготавливаем защищённое соединение…")
                    } else if (tvPairError == null) {
                        Text("QR действует 2 минуты · Ожидание подписки с телефона…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    tvPairError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTvPairing = false }, modifier = Modifier.tvFocusRing()) {
                    Text("Закрыть")
                }
            },
            dismissButton = {
                TextButton(onClick = { tvPairGeneration++ }, modifier = Modifier.tvFocusRing()) {
                    Text("Обновить QR")
                }
            }
        )
    }

    incomingPairCode?.let { code ->
        AlertDialog(
            onDismissRequest = { if (!pairingSending) incomingPairCode = null },
            title = { Text("Передать подписку на ТВ") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Выберите подписку для передачи. Адрес и ключи будут " +
                        "зашифрованы; одноразовый QR не содержит ваших секретов.",
                        style = MaterialTheme.typography.bodySmall)
                    if (subscriptions.isEmpty()) {
                        Text("На телефоне пока нет подписок. Сначала добавьте подписку в Phantom.")
                    } else {
                        Column(
                            Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            subscriptions.forEach { subscription ->
                                OutlinedButton(
                                    enabled = !pairingSending,
                                    onClick = {
                                        pairingSending = true
                                        pairingSendError = null
                                        scope.launch {
                                            try {
                                                val sent = TvSubscriptionPairing.send(context,
                                                    code, subscription.source,
                                                    subscription.customTitle ?: subscription.title)
                                                if (sent) {
                                                    incomingPairCode = null
                                                    snackbar.showSnackbar("Подписка передана и сохранена на телевизоре")
                                                } else {
                                                    pairingSendError = "Телевизор не смог сохранить подписку."
                                                }
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (error: Exception) {
                                                pairingSendError = when (error) {
                                                    is TvSubscriptionPairing.MissingConfirmation ->
                                                        "Подтверждение не получено. Перед повтором проверьте список подписок на ТВ."
                                                    is java.io.IOException ->
                                                        "Не удалось связаться с ТВ. Проверьте общую сеть Wi-Fi и изоляцию устройств."
                                                    else -> error.message ?: "Не удалось связаться с телевизором"
                                                }
                                            } finally {
                                                pairingSending = false
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(subscriptionDisplayName(subscription, subscriptions),
                                        maxLines = 2)
                                }
                            }
                        }
                    }
                    if (pairingSending) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Отправка и проверка сохранения…",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    pairingSendError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { incomingPairCode = null; pairingSendError = null },
                    enabled = !pairingSending
                ) { Text("Закрыть") }
            }
        )
    }

    qrSource?.let { source ->
        val bitmap = remember(source) {
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(source,
                com.google.zxing.BarcodeFormat.QR_CODE, 512, 512,
                mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8"))
            com.journeyapps.barcodescanner.BarcodeEncoder().createBitmap(matrix).asImageBitmap()
        }
        AlertDialog(onDismissRequest = { qrSource = null }, title = { Text("QR-код") },
            text = { Image(bitmap, "QR-код", Modifier.fillMaxWidth().aspectRatio(1f)) },
            confirmButton = { TextButton(onClick = { qrSource = null }) { Text("Закрыть") } })
    }
    activeSubMenu?.let { id ->
        val sub = subscriptions.firstOrNull { it.id == id }
        if (sub != null) {
            ModalBottomSheet(
                onDismissRequest = { activeSubMenu = null },
                containerColor = MaterialTheme.colorScheme.surface,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
            ) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                    .padding(start = 14.dp, end = 14.dp, bottom = 18.dp)) {
                    Text(sub.title, fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .2f))
                    // Global expansion belongs in the existing subscription menu,
                    // not in a separate row between the Carbon and first owner.
                    // Wide tablet/TV also has collapsible single-key groups.
                    val expandableIds = subscriptions.map { it.id }
                    if (expandableIds.isNotEmpty()) {
                        funActionRow("Свернуть все", Icons.Default.KeyboardArrowUp) {
                            subscriptionExpansion.setAllExpanded(expandableIds, false)
                            activeSubMenu = null
                        }
                        funActionRow("Развернуть все", Icons.Default.KeyboardArrowDown) {
                            subscriptionExpansion.setAllExpanded(expandableIds, true)
                            activeSubMenu = null
                        }
                    }
                    val isRemote = isSubscriptionLink(sub.source)
                    if (isRemote) funActionRow("Обновить подписку", Icons.Default.Refresh, enabled = sub.id !in refreshing) {
                        activeSubMenu = null
                        scope.launch { refresh(sub) }
                    }
                    funActionRow(when {
                        isRemote -> "Скопировать подписку"
                        sub.servers.size == 1 -> "Копировать ключ"
                        else -> "Копировать конфигурацию"
                    }, Icons.Default.ContentCopy) {
                        activeSubMenu = null
                        copyLink(sub.source, when {
                            isRemote -> "Ссылка подписки скопирована"
                            sub.servers.size == 1 -> "Ключ скопирован"
                            else -> "Конфигурация скопирована"
                        })
                    }
                    if (SubscriptionDevicesApi.supports(sub.source)) {
                        funActionRow("Продлить подписку", Icons.Default.ShoppingCart) {
                            activeSubMenu = null
                            openPurchase(sub.id)
                        }
                    }
                    if (SubscriptionDevicesApi.supports(sub.source)) funActionRow("Мои устройства", Icons.Default.Devices) {
                        activeSubMenu = null
                        showPurchase = false
                        managingDevicesFor = sub.id
                        tab = Destination.SUBSCRIPTIONS
                    }
                    val payloadBytes = sub.source.toByteArray().size
                    if (payloadBytes in 1..2950) funActionRow("Показать QR-код", Icons.Default.QrCode) {
                        activeSubMenu = null
                        qrSource = sub.source
                    }
                    funActionRow(
                        if (pinnedSubId == sub.id) "Открепить" else "Закрепить",
                        Icons.Default.PushPin
                    ) {
                        activeSubMenu = null
                        togglePinned(sub.id)
                    }
                    if (payloadBytes <= 100_000) funActionRow("Поделиться", Icons.Default.Share) {
                        activeSubMenu = null
                        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, sub.source)
                        context.startActivity(Intent.createChooser(share, null))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .2f))
                    funActionRow(when {
                        isRemote -> "Удалить подписку"
                        sub.servers.size == 1 -> "Удалить ключ"
                        else -> "Удалить конфигурацию"
                    }, Icons.Default.DeleteOutline) {
                        activeSubMenu = null
                        deleteId = sub.id
                    }
                }
            }
        }
    }

    if (importMode != null) {
        val manual = importMode == "manual"
        var value by remember(importMode) { mutableStateOf("") }
        var optionalName by remember(importMode) { mutableStateOf("") }
        ModalBottomSheet(
            onDismissRequest = { if (!importBusy) importMode = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            Column(
                Modifier.fillMaxWidth().imePadding().navigationBarsPadding()
                    .padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(if (manual) "Ручной ввод" else "Добавить подписку",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold)
                Text(
                    if (manual) "VLESS, VMess, Trojan, Shadowsocks, Hysteria2, TUIC, AnyTLS и Xray JSON."
                    else "Вставьте URL подписки любого совместимого сервиса.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it; importError = null },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = !manual,
                    minLines = if (manual) 5 else 1,
                    maxLines = if (manual) 10 else 1,
                    label = { Text(if (manual) "Ссылка или конфигурация" else "Ссылка подписки") },
                    placeholder = { Text(if (manual) "vless://…   или JSON"
                        else "https://…") },
                    keyboardOptions = KeyboardOptions(keyboardType =
                        if (manual) KeyboardType.Text else KeyboardType.Uri)
                )
                importError?.let { error ->
                    Text(error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
                if (manual) {
                    OutlinedTextField(
                        value = optionalName,
                        onValueChange = { optionalName = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Название (необязательно)") }
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    TextButton(
                        onClick = { value = pasteText() },
                        enabled = !importBusy
                    ) {
                        Icon(Icons.Default.ContentPaste, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Вставить")
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { add(value, optionalName.takeIf { it.isNotBlank() }) },
                        enabled = value.isNotBlank() && !importBusy,
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        if (importBusy) {
                            CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (importBusy) "Добавление…" else "Добавить")
                    }
                }
            }
        }
    }

    deleteId?.let { id ->
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(22.dp),
            onDismissRequest = { deleteId = null },
            title = { Text(if (subscriptions.firstOrNull { it.id == id }
                    ?.servers?.size == 1 && subscriptions.firstOrNull { it.id == id }
                    ?.source?.let(::isSubscriptionLink) == false) "Удалить ключ?"
                    else "Удалить подписку?") },
            text = { Text("Конфигурация будет удалена с устройства.") },
            confirmButton = { TextButton(onClick = {
                val pending = vpnStatus == PhantomVpnService.STATUS_STARTING ||
                    vpnStatus == PhantomVpnService.STATUS_ERROR ||
                    (vpnStatus == PhantomVpnService.STATUS_DEGRADED && connectedSinceElapsed == 0L)
                if ((pending || PhantomVpnService.isTunnelActive(vpnStatus)) &&
                    VpnResumeProfile.shouldStopOnDelete(id, activeMatch?.first?.id, activeProfileDigest,
                        prefs.getString(VpnResumeProfile.OWNER, null), prefs.getString("vpn_last_profile_ref", null),
                        selectedMatch?.first?.id.takeIf { pending })) stopFromHome()
                scope.launch {
                    try {
                        persist { current -> current.filterNot { sub -> sub.id == id } }
                        if (pinnedSubId == id) {
                            pinnedSubId = null
                            prefs.edit().remove("pinned_sub_id").apply()
                        }
                        favorites = favorites.filterNot { it.startsWith("$id:") }.toSet()
                        prefs.edit().putStringSet("favorite_servers", favorites).apply()
                    } catch (_: Exception) {
                        snackbar.showSnackbar("Не удалось сохранить изменения. Подписка не удалена.")
                    } finally {
                        deleteId = null
                    }
                }
            }) { Text("Удалить") } },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text("Отмена") } }
        )
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun OtaActionSnackbar(data: SnackbarData, tv: Boolean) {
    val actionFocus = remember(data) { FocusRequester() }
    Snackbar(
        actionOnNewLine = true,
        action = {
            TextButton(
                onClick = data::performAction,
                modifier = Modifier.focusRequester(actionFocus).tvFocusRing(),
            ) {
                Text(data.visuals.actionLabel.orEmpty(), color = MaterialTheme.colorScheme.inversePrimary)
            }
            if (tv) {
                val input = androidx.compose.ui.platform.LocalInputModeManager.current
                LaunchedEffect(data) {
                    input.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)
                    actionFocus.requestFocus()
                }
            }
        },
    ) { Text(data.visuals.message) }
}

internal fun displayServerName(server: ServerProfile): String =
    server.name.trim().removePrefix(server.countryFlag)
        .removePrefix("🌐").removePrefix("📶").trim().ifBlank { server.name }


@Composable
private fun funActionRow(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val tv = isTelevision()
    Row(modifier.fillMaxWidth().heightIn(min = if (tv) 48.dp else 55.dp)
        .tvFocusRing().clickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = if (tv) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(18.dp))
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

internal fun protocolLabel(server: ServerProfile): String {
    val scheme = server.scheme.lowercase(Locale.ROOT)
    val json = scheme in setOf("xray", "json")
    val fallback = when (scheme) {
        "hysteria", "hysteria2", "hy2" -> "Hysteria2"
        "ss" -> "Shadowsocks"
        else -> scheme.uppercase(Locale.ROOT)
    }
    if (!json && scheme !in setOf("vless", "vmess", "trojan")) return fallback
    return runCatching {
        if (!json) return@runCatching xyz.wraithnet.phantom.data.XrayOutboundLabels.describe(
            xyz.wraithnet.phantom.data.XrayConfigBuilder.shareOutbound(server)) ?: fallback
        xyz.wraithnet.phantom.data.XrayOutboundLabels.configured(JSONObject(server.raw))
            ?.let { "$it · JSON" } ?: fallback
    }.getOrDefault(fallback)
}

internal fun sizeLabel(bytes: Long): String {
    if (bytes <= 0) return "0\u00a0Б"
    val units = listOf("Б", "КБ", "МБ", "ГБ", "ТБ")
    var value = bytes.toDouble()
    var i = 0
    while (value >= 1024 && i < units.lastIndex) { value /= 1024; i++ }
    return String.format(Locale.getDefault(), "%.1f\u00a0%s", value, units[i])
}

internal fun dateLabel(seconds: Long): String =
    SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(seconds * 1000L))

@Composable
private fun PhantomSettings(
    vpnStatus: String, activeDigest: String?, sessionStart: Long,
    onThemeChange: (PhantomThemeMode) -> Unit,
    onCheckAppUpdate: () -> Unit,
    onOpenWebsite: () -> Unit,
    onBetaActivated: () -> Unit,
    onBackupRestored: () -> Unit,
    openBackupRequest: Boolean = false,
    onBackupRequestHandled: () -> Unit = {}
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE) }
    val settingsScope = rememberCoroutineScope()
    val settingsChanges = remember { Mutex() }
    var mode by remember {
        mutableStateOf(PhantomThemeMode.fromStored(prefs.getString("theme", null)))
    }
    var keepActive by remember { mutableStateOf(prefs.getBoolean("keep_active", false)) }
    fun changeKeepActive(value: Boolean?) {
        settingsScope.launch {
            try {
                settingsChanges.withLock {
                    val enabled = value ?: !keepActive
                    withContext(Dispatchers.IO) {
                        DurablePreferences.write(prefs, mapOf("keep_active" to enabled))
                    }
                    keepActive = enabled
                    withContext(Dispatchers.IO) { VpnRuntimeBridge.syncOptions(context) }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                android.widget.Toast.makeText(context, error.message ?: "Не удалось сохранить настройку",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    var allowLan by remember { mutableStateOf(prefs.getBoolean(LanRouting.PREF_KEY, false)) }
    var lanSaving by remember { mutableStateOf(false) }
    var lanError by remember { mutableStateOf<String?>(null) }
    fun changeLan(value: Boolean) {
        if (lanSaving) return
        lanError = null
        lanSaving = true
        settingsScope.launch {
            try {
                settingsChanges.withLock {
                    withContext(Dispatchers.IO) {
                        DurablePreferences.write(prefs, mapOf(LanRouting.PREF_KEY to value))
                    }
                    allowLan = value
                    val runtime = withContext(Dispatchers.IO) { VpnRuntimeBridge.snapshot(context) }
                    if (runtime.running || runtime.status == PhantomVpnService.STATUS_STARTING) {
                        context.startService(Intent(context, PhantomVpnService::class.java)
                            .setAction(PhantomVpnService.ACTION_APPLY_LAN))
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                // Render the failure in Compose, not a Looper-bound Toast from
                // a coroutine continuation returning from a durable disk write.
                lanError = error.message ?: "Не удалось сохранить настройку LAN"
            } finally { lanSaving = false }
        }
    }
    var bootConnect by remember { mutableStateOf(prefs.getBoolean(VpnBootPolicy.PREF_KEY, false)) }
    var autoApkUpdates by remember { mutableStateOf(prefs.getBoolean("auto_apk_updates", true)) }

    var showThemeGallery by rememberSaveable { mutableStateOf(false) }
    var tileMessage by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tileMessage) {
        if (tileMessage != null) { delay(3000L); tileMessage = null }
    }
    var fragment by remember { mutableStateOf(FragmentationOptions.load(context)) }
    var fragmentMessage by remember { mutableStateOf<String?>(null) }
    var showLog by remember { mutableStateOf(false) }
    var showCheck by remember { mutableStateOf(false) }
    var showPing by remember { mutableStateOf(false) }
    var showApps by remember { mutableStateOf(false) }
    var showDns by remember { mutableStateOf(false) }

    var showComponents by remember { mutableStateOf(false) }
    var showBackup by remember { mutableStateOf(false) }
    LaunchedEffect(openBackupRequest) {
        if (openBackupRequest) {
            showBackup = true
            onBackupRequestHandled()
        }
    }
    val tv = isTelevision()
    var group by rememberSaveable { mutableStateOf("") }
    var restoreTvFocus by remember { mutableStateOf("") }
    val themeFocus = remember { FocusRequester() }
    val appsFocus = remember { FocusRequester() }
    var themeHasFocus by remember { mutableStateOf(false) }
    var appsHasFocus by remember { mutableStateOf(false) }
    val connectionFocus = remember { FocusRequester() }
    val dnsFocus = remember { FocusRequester() }
    val checkFocus = remember { FocusRequester() }
    var checkHasFocus by remember { mutableStateOf(false) }
    val pingFocus = remember { FocusRequester() }
    val backgroundFocus = remember { FocusRequester() }
    var backgroundHasFocus by remember { mutableStateOf(false) }
    val backupFocus = remember { FocusRequester() }
    val aboutFocus = remember { FocusRequester() }
    var connectionHasFocus by remember { mutableStateOf(false) }
    var dnsHasFocus by remember { mutableStateOf(false) }
    var pingHasFocus by remember { mutableStateOf(false) }
    var backupHasFocus by remember { mutableStateOf(false) }
    var aboutHasFocus by remember { mutableStateOf(false) }
    var restoreAboutFocus by remember { mutableStateOf("") }
    BackHandler(enabled = group.isNotEmpty()) {
        if (tv) restoreTvFocus = group
        group = ""
    }
    val settingsScroll = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(tv, group) {
        if (tv && group == "network" && restoreTvFocus.isBlank()) settingsScroll.animateScrollToItem(0)
    }
    if (showThemeGallery) {
        ThemeGalleryScreen(
            selected = mode,
            onChoose = { chosen -> mode = chosen; onThemeChange(chosen) },
            onBack = { showThemeGallery = false; restoreTvFocus = "theme" }
        )
        return
    }
    if (showLog) { DiagnosticsScreen(onBack = { showLog = false; restoreAboutFocus = "log" }); return }
    if (showCheck) {
        NetworkCheckScreen(vpnStatus, activeDigest, sessionStart) {
            showCheck = false
            restoreTvFocus = "check"
        }
        return
    }
    if (showPing) { PingSettingsScreen(onBack = { showPing = false; restoreTvFocus = "ping" }); return }
    if (showApps) { AppRoutingScreen(onBack = { showApps = false; restoreTvFocus = "apps" }); return }
    if (showDns) { DnsSettingsScreen(onBack = { showDns = false; restoreTvFocus = "dns" }); return }

    if (showBackup) {
        BackupScreen(
            onBack = { showBackup = false; restoreTvFocus = "backup" },
            onRestored = {
                showBackup = false
                onBackupRestored()
            }
        )
        return
    }
    if (showComponents) {
        ComponentsScreen(onBack = { showComponents = false; restoreAboutFocus = "components" })
        return
    }
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull() ?: "—"
    }

    fun openSystemSettings(action: String) {
        try {
            context.startActivity(Intent(action))
        } catch (_: android.content.ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }
    fun toggle(name: String) { group = if (group == name) "" else name }
    if (group == "about") {
        AboutSettings(
            version = version,
            autoApkUpdates = autoApkUpdates,
            onBetaActivated = onBetaActivated,
            onToggleAuto = { enabled ->
                autoApkUpdates = enabled
                prefs.edit().putBoolean("auto_apk_updates", enabled).apply()
                PhantomAutoUpdateWorker.schedule(context.applicationContext)
            },
            onCheckUpdate = onCheckAppUpdate,
            onOpenWebsite = onOpenWebsite,
            onComponents = { showComponents = true },
            onLog = { showLog = true },
            focusOnReturn = restoreAboutFocus,
            onFocusRestored = { restoreAboutFocus = "" },
            onBack = { group = ""; restoreTvFocus = "about" },
        )
        return
    }
    if (group == "background") {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TextButton(onClick = { group = ""; restoreTvFocus = "background" },
                modifier = Modifier.tvFocusRing()) {
                Icon(Icons.Default.ArrowBack, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("К настройкам")
            }
            Text("Фоновая работа", style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold)
            Panel {
                    Row(Modifier.fillMaxWidth().tvFocusRing().clickable {
                        changeKeepActive(null)
                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Работа при выключенном экране",
                                fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(3.dp))
                            Text("Удерживает процессор активным. Повышает расход батареи.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp, lineHeight = 16.sp)
                        }
                        Spacer(Modifier.width(7.dp))
                        Switch(checked = keepActive, onCheckedChange = if (tv) null else { enabled ->
                            changeKeepActive(enabled)
                        })
                    }
                    funActionRow("Всегда включённый VPN", Icons.Default.Settings) {
                        openSystemSettings(Settings.ACTION_VPN_SETTINGS)
                    }
                    funActionRow("Ограничения батареи", Icons.Default.BatteryStd) {
                        openSystemSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    }
                    }
        }
        return
    }
    // Child screens replace this LazyColumn; focus may otherwise return to the
    // left navigation rail after BACK on a real remote.
    LaunchedEffect(tv, restoreTvFocus) {
        if (!tv || restoreTvFocus.isBlank()) return@LaunchedEffect
        val destination = restoreTvFocus
        // BACK may collapse the network group on some TV firmware before the
        // child handler disposes its screen. Without reopening it there is no
        // DNS/ping focus target to restore to.
        if (destination == "dns" || destination == "ping" || destination == "check") {
            if (group != "network") {
                group = "network"
                withFrameNanos { }
            }
        }
        // LazyColumn may not yet have mounted the target item after leaving a
        // child screen. A single request silently fails or targets the TV rail.
        val targetIndex = when (destination) {
            "network", "dns", "ping", "check" -> 0
            "theme", "apps" -> 1
            "backup", "background" -> 2
            else -> 3
        }
        repeat(24) {
            settingsScroll.scrollToItem(targetIndex)
            withFrameNanos { }
            val requested = runCatching {
                when (destination) {
                    "network" -> connectionFocus.requestFocus()
                    "dns" -> dnsFocus.requestFocus()
                    "ping" -> pingFocus.requestFocus()
                    "check" -> checkFocus.requestFocus()
                    "theme" -> themeFocus.requestFocus()
                    "apps" -> appsFocus.requestFocus()
                    "background" -> backgroundFocus.requestFocus()
                    "backup" -> backupFocus.requestFocus()
                    "about" -> aboutFocus.requestFocus()
                }
                // Compose FocusRequester.requestFocus() returns Unit on the
                // pinned version; success means no exception, while the
                // onFocusChanged state below proves focus was actually restored.
                true
            }.getOrDefault(false)
            withFrameNanos { }
            val restored = when (destination) {
                "network" -> connectionHasFocus
                "dns" -> dnsHasFocus
                "ping" -> pingHasFocus
                "check" -> checkHasFocus
                "theme" -> themeHasFocus
                "apps" -> appsHasFocus
                "background" -> backgroundHasFocus
                "backup" -> backupHasFocus
                "about" -> aboutHasFocus
                else -> true
            }
            // Do not accept an old hasFocus=true from the row we navigated
            // away from: the request must succeed on the NEW mounted row.
            if (requested && restored) {
                restoreTvFocus = ""
                return@LaunchedEffect
            }
            delay(75)
        }
        restoreTvFocus = ""
    }
    // The same action handlers and preference keys back the touch and TV layouts.
    // Expanded controls occupy their own full-width row, never a narrow tile.
    val twoColumns = LocalConfiguration.current.screenWidthDp >= 320 &&
        androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.3f
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = 840.dp).fillMaxSize(), state = settingsScroll,
            contentPadding = PaddingValues(horizontal = if (tv) 10.dp else 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "settings-network") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsTile("Подключение", "DNS, TLS, Kill Switch, LAN", Icons.Default.Tune,
                        modifier = Modifier.focusRequester(connectionFocus)
                            .onFocusChanged { connectionHasFocus = it.hasFocus },
                        wide = true, expanded = group == "network") { toggle("network") }
                    if (group == "network") Panel {
                    funActionRow("DNS", Icons.Default.Dns,
                        modifier = Modifier.focusRequester(dnsFocus)
                            .onFocusChanged { dnsHasFocus = it.hasFocus }) {
                        dnsHasFocus = false
                        showDns = true
                    }
                    funActionRow("Пинг серверов", Icons.Default.Speed,
                        modifier = Modifier.focusRequester(pingFocus)
                            .onFocusChanged { pingHasFocus = it.hasFocus }) {
                        pingHasFocus = false
                        showPing = true
                    }
                    funActionRow("Диагностика сети", Icons.Default.NetworkCheck,
                        modifier = Modifier.focusRequester(checkFocus)
                            .onFocusChanged { checkHasFocus = it.hasFocus }) {
                        checkHasFocus = false
                        showCheck = true
                    }
                    // A normal VPN app cannot enable Android's system lockdown itself.
                    // Open its real controls instead of displaying a misleading switch.
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 66.dp).tvFocusRing()
                            .clickable { openSystemSettings(Settings.ACTION_VPN_SETTINGS) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Lock, null, Modifier.size(23.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Kill Switch", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(4.dp))
                            Text("Блокировать интернет без VPN. В Android включите «Всегда включённый VPN» и «Блокировать соединения без VPN».",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.Default.ChevronRight, null, Modifier.size(22.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 66.dp).tvFocusRing()
                            .toggleable(value = allowLan, enabled = !lanSaving,
                                role = Role.Switch, onValueChange = ::changeLan)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Link, null, Modifier.size(23.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Разрешить LAN подключения", fontSize = 15.sp,
                                fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(4.dp))
                            Text("Роутеры и устройства локальной сети вне туннеля. При изменении VPN переподключится автоматически. Браузеру нужен доступ к локальной сети; системная блокировка без VPN может его ограничивать.",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = allowLan, onCheckedChange = null, enabled = !lanSaving)
                    }
                    lanError?.let { error ->
                        Text(error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    // Keep the existing touch-only Switch behavior on phones/tablets.
                    // A remote can toggle the entire row on Android TV.
                    val onFragmentToggle: (Boolean) -> Unit = { enabled ->
                        val next = fragment.copy(enabled = enabled)
                        if (next.isValid()) {
                            fragment = next
                            FragmentationOptions.save(context, next)
                            fragmentMessage = "При следующем подключении изменения вступят в силу"
                        } else {
                            fragmentMessage = "Исправьте значения фрагментации"
                        }
                    }
                    Row(
                        (if (tv) Modifier.fillMaxWidth().heightIn(min = 66.dp)
                            .tvFocusRing()
                            .toggleable(value = fragment.enabled, role = Role.Switch,
                                onValueChange = onFragmentToggle)
                        else Modifier.fillMaxWidth())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Фрагментация TLS", fontSize = 15.sp)
                            Spacer(Modifier.height(4.dp))
                            Text("Для TCP-соединений с TLS/REALITY. На Hysteria2 не действует.",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = fragment.enabled,
                            onCheckedChange = if (tv) null else onFragmentToggle)
                    }
                    if (fragment.enabled) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = fragment.lengths,
                                onValueChange = { fragment = fragment.copy(lengths = it) },
                                label = { Text("Размер, байт") },
                                placeholder = { Text("80-120") },
                                singleLine = true, modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = fragment.delays,
                                onValueChange = { fragment = fragment.copy(delays = it) },
                                label = { Text("Задержка, мс") },
                                placeholder = { Text("3-10") },
                                singleLine = true, modifier = Modifier.weight(1f)
                            )
                        }
                        TextButton(
                            enabled = fragment.isValid(),
                            onClick = {
                                FragmentationOptions.save(context, fragment)
                                fragmentMessage = "Настройки сохранены. Переподключите VPN."
                            },
                            modifier = Modifier.padding(horizontal = 12.dp)
                        ) { Text("Применить параметры") }
                    }
                    fragmentMessage?.let {
                        Text(it, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    }
                }
            }
            item(key = "settings-primary") {
                SettingsTileRow(twoColumns,
                    first = {
                        SettingsTile("Тема оформления", mode.title, Icons.Default.Palette,
                            modifier = Modifier.focusRequester(themeFocus)
                                .onFocusChanged { themeHasFocus = it.hasFocus },
                            wide = !twoColumns) {
                            themeHasFocus = false
                            showThemeGallery = true
                        }
                    },
                    second = {
                        if (tv) SettingsTile("Туннелирование", "Выбор приложений", Icons.Default.Layers,
                            modifier = Modifier.focusRequester(appsFocus)
                                .onFocusChanged { appsHasFocus = it.hasFocus },
                            wide = !twoColumns) {
                            appsHasFocus = false
                            showApps = true
                        }
                        else SettingsTile("Быстрый доступ", "Шторка Android", Icons.Default.PowerSettingsNew,
                            wide = !twoColumns) {
                            PhantomQuickTileService.offerToAdd(context) { tileMessage = it }
                        }
                    })
                tileMessage?.let { Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall) }
            }
            item(key = "settings-runtime") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsTileRow(twoColumns,
                        first = {
                            if (tv) SettingsTile("Резервная копия", "Сохранение и восстановление", Icons.Default.Backup,
                                modifier = Modifier.focusRequester(backupFocus)
                                    .onFocusChanged { backupHasFocus = it.hasFocus },
                                wide = !twoColumns) {
                                backupHasFocus = false
                                showBackup = true
                            } else SettingsTile("Туннелирование", "Выбор приложений", Icons.Default.Layers,
                                wide = !twoColumns) { showApps = true }
                        },
                        second = {
                            SettingsTile("Фоновая работа", "Экран, батарея, всегда включённый VPN", Icons.Default.BatteryStd,
                                modifier = Modifier.focusRequester(backgroundFocus)
                                    .onFocusChanged { backgroundHasFocus = it.hasFocus },
                                wide = !twoColumns) { group = "background" }
                        })

                }
            }
            item(key = "settings-about") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (tv) SettingsTile("О приложении", "Phantom $version", Icons.Default.Info,
                        modifier = Modifier.focusRequester(aboutFocus)
                            .onFocusChanged { aboutHasFocus = it.hasFocus }, wide = true) {
                        aboutHasFocus = false
                        toggle("about")
                    } else SettingsTileRow(twoColumns,
                        first = {
                            SettingsTile("Резервная копия", "Сохранение и восстановление", Icons.Default.Backup,
                                wide = !twoColumns) { showBackup = true }
                        },
                        second = {
                            SettingsTile("О приложении", "Phantom $version", Icons.Default.Info,
                                wide = !twoColumns) { group = "about" }
                        })

                }
            }
            item(key = "settings-boot") {
                val changeBoot: (Boolean) -> Unit = { enabled ->
                    bootConnect = enabled
                    prefs.edit().putBoolean(VpnBootPolicy.PREF_KEY, enabled).apply()
                }
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .55f))) {
                    Row(Modifier.fillMaxWidth().tvFocusRing()
                        .toggleable(value = bootConnect, role = Role.Switch, onValueChange = changeBoot)
                        .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        SettingsTileIcon(Icons.Default.Refresh)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Автоподключение", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Text("После перезагрузки · последний сервер",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            Text("Сначала разрешите VPN в Android.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = bootConnect, onCheckedChange = null)
                    }
                }
            }

        }
    }
}

@Composable
private fun SettingsTileRow(twoColumns: Boolean, first: @Composable () -> Unit, second: @Composable () -> Unit) {
    if (twoColumns) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight()) { first() }
            Box(Modifier.weight(1f).fillMaxHeight()) { second() }
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            first()
            second()
        }
    }
}

@Composable
private fun SettingsTileIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, compact: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val accent = when (icon) {
        Icons.Default.Tune -> SettingsIconAccent.CONNECTION
        Icons.Default.Palette -> SettingsIconAccent.THEME
        Icons.Default.PowerSettingsNew -> SettingsIconAccent.QUICK_ACCESS
        Icons.Default.Layers -> SettingsIconAccent.ROUTING
        Icons.Default.BatteryStd -> SettingsIconAccent.BACKGROUND
        Icons.Default.Backup -> SettingsIconAccent.BACKUP
        Icons.Default.Info -> SettingsIconAccent.ABOUT
        Icons.Default.Refresh -> SettingsIconAccent.AUTOCONNECT
        else -> null
    }
    val tint by animateColorAsState(accent?.color(c) ?: c.primary, label = "settings icon")
    Box(Modifier.size(if (compact) 36.dp else 44.dp).clip(RoundedCornerShape(13.dp)).background(c.surfaceVariant),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(if (compact) 22.dp else 25.dp), tint = tint)
    }
}

@Composable
private fun SettingsTile(
    title: String, summary: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier, wide: Boolean = false, expanded: Boolean = false,
    action: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val layout = if (wide) Modifier.fillMaxWidth().heightIn(min = 76.dp)
        else Modifier.fillMaxSize().heightIn(min = 96.dp)
    Surface(modifier = modifier.then(layout).tvFocusRing(shape)
        .clip(shape).clickable(role = Role.Button, onClick = action),
        shape = shape, color = c.surface,
        border = BorderStroke(1.dp, if (expanded) c.primary else c.outline.copy(alpha = .55f))) {
        if (wide) Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingsTileIcon(icon)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(summary, fontSize = 12.sp, color = c.onSurfaceVariant)
            }
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ChevronRight, null,
                tint = c.onSurfaceVariant, modifier = Modifier.size(18.dp))
        } else Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SettingsTileIcon(icon, compact = true)
                Spacer(Modifier.weight(1f))
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ChevronRight, null,
                    tint = c.onSurfaceVariant, modifier = Modifier.size(17.dp))
            }
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 18.sp)
            Text(summary, fontSize = 12.sp, lineHeight = 15.sp, color = c.onSurfaceVariant)
        }
    }
}

/**
 * Dedicated About screen shared by phone, tablet and TV; settings no longer
 * expand below the fold. All update and diagnostics actions remain accessible.
 */
@Composable
private fun AboutSettings(
    version: String,
    autoApkUpdates: Boolean,
    onBetaActivated: () -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onCheckUpdate: () -> Unit,
    onOpenWebsite: () -> Unit,
    onComponents: () -> Unit,
    onLog: () -> Unit,
    focusOnReturn: String,
    onFocusRestored: () -> Unit,
    onBack: () -> Unit,
) {
    val otaContext = LocalContext.current
    var activating by remember { mutableStateOf(false) }
    var enrolled by remember { mutableStateOf(PersonalOta.enrolled(otaContext)) }
    if (PersonalOta.standalone && activating) PersonalOtaDialog(onDismiss = { activating = false }) {
        activating = false
        enrolled = true
        onBetaActivated()
    }
    val componentsFocus = remember { FocusRequester() }
    val logFocus = remember { FocusRequester() }
    var componentsHasFocus by remember { mutableStateOf(false) }
    var logHasFocus by remember { mutableStateOf(false) }
    val tv = isTelevision()
    LaunchedEffect(focusOnReturn) {
        if (focusOnReturn.isBlank()) return@LaunchedEffect
        if (!tv) { onFocusRestored(); return@LaunchedEffect }
        repeat(16) {
            withFrameNanos { }
            runCatching {
                when (focusOnReturn) {
                    "components" -> componentsFocus.requestFocus()
                    "log" -> logFocus.requestFocus()
                }
            }
            withFrameNanos { }
            if ((focusOnReturn == "components" && componentsHasFocus) ||
                (focusOnReturn == "log" && logHasFocus)) {
                onFocusRestored()
                return@LaunchedEffect
            }
            delay(80)
        }
        onFocusRestored()
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack, modifier = Modifier.tvFocusRing()) {
            Icon(Icons.Default.ArrowBack, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("К настройкам")
        }
        Text("О приложении", style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold)
        Panel {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                Text(if (PersonalOta.standalone) "PHANTOM BETA" else "PHANTOM", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text("Версия ${version}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            funActionRow("Сайт Phantom", Icons.Default.Language, onClick = onOpenWebsite)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .22f))
            Row(
                Modifier.fillMaxWidth().tvFocusRing().toggleable(
                    value = autoApkUpdates, role = Role.Switch, onValueChange = onToggleAuto
                ).padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Автообновление по Wi-Fi", fontWeight = FontWeight.Medium)
                    Text("При обновлении подписки и настройки сохраняются.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = autoApkUpdates, onCheckedChange = null)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .22f))
            if (PersonalOta.standalone) {
                Row(Modifier.fillMaxWidth().tvFocusRing().clickable { activating = true }
                    .padding(horizontal = 18.dp, vertical = 12.dp)) {
                    Column {
                        Text("Личная бета", fontWeight = FontWeight.Medium)
                        Text(if (enrolled) "Обновления подключены · изменить код" else "Ввести код для обновлений",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            funActionRow("Проверить обновление приложения", Icons.Default.SystemUpdateAlt,
                onClick = onCheckUpdate)
            funActionRow("Компоненты и лицензии", Icons.Default.Layers,
                modifier = Modifier.focusRequester(componentsFocus)
                    .onFocusChanged { componentsHasFocus = it.hasFocus },
                onClick = onComponents)
            funActionRow("Журнал VPN", Icons.Default.List,
                modifier = Modifier.focusRequester(logFocus)
                    .onFocusChanged { logHasFocus = it.hasFocus },
                onClick = onLog)
        }
    }
}
