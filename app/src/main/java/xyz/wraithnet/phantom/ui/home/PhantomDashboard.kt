package xyz.wraithnet.phantom.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.rotate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import xyz.wraithnet.phantom.R
import xyz.wraithnet.phantom.data.*
import xyz.wraithnet.phantom.ui.theme.subscriptionPanelColor
import xyz.wraithnet.phantom.ui.theme.subscriptionPillColor
import xyz.wraithnet.phantom.ui.theme.phantomNavigationColor
import xyz.wraithnet.phantom.ui.theme.powerCenter
import xyz.wraithnet.phantom.ui.theme.powerMiddle
import xyz.wraithnet.phantom.ui.theme.powerEdge
import xyz.wraithnet.phantom.ui.theme.powerInteriorBrush
import java.util.Locale

private val crown = ImageVector.Builder("Корона", 24.dp, 24.dp, 24f, 24f).apply {
    path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f,
        strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round) {
        moveTo(2.5f, 7f)
        lineTo(8f, 11f)
        lineTo(12f, 4f)
        lineTo(16f, 11f)
        lineTo(21.5f, 7f)
        lineTo(19f, 17f)
        lineTo(5f, 17f)
        close()
        moveTo(5.5f, 20f)
        lineTo(18.5f, 20f)
    }
}.build()

internal enum class Destination(val title: String, val icon: ImageVector) {
    HOME("Главная", Icons.Default.Home),
    SERVERS("Серверы", Icons.Default.Storage),
    SUBSCRIPTIONS("Подписка", crown),
    SETTINGS("Настройки", Icons.Default.Settings)
}

@Composable
internal fun TabBar(current: Destination, select: (Destination) -> Unit) {
    val c = MaterialTheme.colorScheme
    val pages = listOf(Destination.HOME, Destination.SUBSCRIPTIONS, Destination.SETTINGS)
    val selectedIndex = pages.indexOf(current).coerceAtLeast(0)
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val labelStyle = LocalTextStyle.current.copy(fontSize = 11.sp, lineHeight = 13.sp,
        fontWeight = FontWeight.SemiBold)
    // Measure every title at the selected weight, so changing the selected tab
    // cannot resize its neighbours. Keep the user's actual font scale.
    val requiredWidths = remember(measurer, density, labelStyle) {
        pages.map { page ->
            val width = measurer.measure(AnnotatedString(page.title), style = labelStyle,
                softWrap = false, maxLines = 1).size.width
            with(density) { width.toDp() } + 5.dp // Both 2 dp insets + pixel-rounding room.
        }
    }
    Column(Modifier.fillMaxWidth().background(c.background).navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
                .widthIn(max = 560.dp).fillMaxWidth(),
            shape = CircleShape, color = c.phantomNavigationColor(),
            border = BorderStroke(1.dp, c.outline.copy(alpha = .70f)),
            tonalElevation = 0.dp,
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(4.dp)) {
                val tabWidth = maxWidth / pages.size
                val totalRequired = requiredWidths.fold(0.dp) { sum, width -> sum + width }
                val tabWidths = if (requiredWidths.all { it <= tabWidth } || totalRequired > maxWidth) {
                    List(pages.size) { tabWidth }
                } else {
                    val spare = (maxWidth - totalRequired) / pages.size
                    requiredWidths.map { it + spare }
                }
                val indicatorOffset by animateDpAsState(
                    tabWidths.take(selectedIndex).fold(0.dp) { sum, width -> sum + width },
                    animationSpec = tween(220), label = "navigation capsule")
                val indicatorWidth by animateDpAsState(tabWidths[selectedIndex],
                    animationSpec = tween(220), label = "navigation capsule width")
                Box(Modifier.matchParentSize()) {
                    Box(Modifier.offset(x = indicatorOffset).width(indicatorWidth).fillMaxHeight()
                        .clip(CircleShape).background(c.primaryContainer))
                }
                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    pages.forEachIndexed { index, page ->
                        val selected = selectedIndex == index
                        val iconColor by animateColorAsState(
                            if (selected) c.primary else c.onSurfaceVariant,
                            animationSpec = tween(180), label = "tab icon")
                        val labelColor by animateColorAsState(
                            if (selected) c.onPrimaryContainer else c.onSurfaceVariant,
                            animationSpec = tween(180), label = "tab label")
                        Column(Modifier.weight(tabWidths[index].value.coerceAtLeast(1f)).heightIn(min = 60.dp).clip(CircleShape)
                            .selectable(selected = selected, role = Role.Tab,
                                onClick = { select(page) })
                            .semantics { contentDescription = "Вкладка ${page.title}" }
                            .padding(horizontal = 2.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Icon(page.icon, null, Modifier.size(23.dp), tint = iconColor)
                            Spacer(Modifier.height(3.dp))
                            Text(page.title, style = labelStyle,
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                color = labelColor,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Panel(selected: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), shadowElevation = 2.dp,
        color = c.surface, border = BorderStroke(1.dp, if (selected) c.primary else c.outline.copy(alpha = .35f))) {
        Column(Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(
            c.surfaceVariant.copy(alpha = .48f), c.surface))), content = content)
    }
}

@Composable
internal fun PageTitle(
    page: Destination,
    exit: ExitNetworkLookup.Info? = null,
    checkingExit: Boolean = false,
    openExit: () -> Unit = {},
) {
    val tv = isTelevision()
    val exitSlotHeight = with(LocalDensity.current) { 34.sp.toDp() }.coerceAtLeast(34.dp)
    Row(Modifier.fillMaxWidth().padding(
        horizontal = if (tv) 10.dp else 18.dp,
        vertical = if (tv) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (page == Destination.HOME) {
            Icon(painterResource(R.drawable.ic_stat_phantom), null, Modifier.size(34.dp),
                tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
        }
        Text(if (page == Destination.HOME) "Phantom" else page.title,
            modifier = Modifier.weight(1f),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
            fontSize = if (tv) 24.sp else 21.sp)
        if (page == Destination.HOME) {
            if (exit != null || checkingExit) Spacer(Modifier.width(8.dp))
            Column(
                Modifier.widthIn(max = 166.dp).height(exitSlotHeight)
                    .clickable(enabled = exit != null, onClick = openExit),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.End
            ) {
                if (exit != null) {
                    Text(exit.flag() + " " + exit.countryName(),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text("Сеть · " + exit.network.split(" trading as ", ignoreCase = true).first(),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = 10.sp, lineHeight = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (checkingExit) {
                    Text("Определение сети…", fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ConnectionPage(status: String,
    seconds: Long, toggle: () -> Unit, error: (() -> Unit)?,
    hasSubscriptions: Boolean,
    tvFocusEpoch: Int = 0, tvModalVisible: Boolean = false,
    embedded: Boolean = false, connectedSinceElapsed: Long = 0L,
    subscriptionLabel: String = "Подписка не выбрана",
    serverLabel: String = "Сервер не выбран") {
    val tv = isTelevision()
    if (embedded && !tv) {
        PhantomCarbonConnectionCard(
            status = status, subscriptionLabel = subscriptionLabel, serverLabel = serverLabel,
            connectedSinceElapsed = connectedSinceElapsed, fallbackSeconds = seconds,
            toggle = toggle, error = error,
        )
        return
    }
    val c = MaterialTheme.colorScheme
    val initialFocus = remember { FocusRequester() }
    val ownerView = LocalView.current
    val inputMode = LocalInputModeManager.current
    var powerFocused by remember { mutableStateOf(false) }
    val connected = status == "connected"
    val degraded = status == "degraded"
    val active = connected || degraded
    val starting = status == "starting"
    val ring by animateColorAsState(if (connected || starting) c.primary else if (degraded) c.tertiary else c.outline, label = "connection")
    val center by animateColorAsState(c.powerCenter(connected), tween(280), label = "power center")
    val middle by animateColorAsState(c.powerMiddle(connected), tween(280), label = "power middle")
    val edge by animateColorAsState(c.powerEdge(connected), tween(280), label = "power edge")
    BoxWithConstraints(if (embedded) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
        val gap = if (embedded) 5.dp else if (!hasSubscriptions) 12.dp
            else (maxHeight * .10f).coerceIn(12.dp, 72.dp)
        Column((if (embedded) Modifier.fillMaxWidth()
                else Modifier.fillMaxWidth().verticalScroll(rememberScrollState()))
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(gap))
            val rim = if (connected || starting) ring else ring.copy(alpha = .75f)
            val fixedPowerLayout = embedded && !tv
            Box(Modifier.size(if (tv) 104.dp else if (embedded) 106.dp else if (!hasSubscriptions) 112.dp else 150.dp)
                .clip(CircleShape).background(powerInteriorBrush(center, middle, edge))
                .border(if (connected) 2.dp else 1.dp, rim, CircleShape).focusRequester(initialFocus)
                .onFocusChanged { powerFocused = it.isFocused }.tvFocusRing(CircleShape)
                // Disabling the focused TV control during the handshake moves D-pad focus elsewhere.
                .clickable { toggle() }
                .semantics { contentDescription = if (starting) "Отменить подключение" else if (active) "Отключить VPN" else "Подключить VPN" },
                contentAlignment = Alignment.Center) {
                if (fixedPowerLayout) {
                    Icon(Icons.Default.PowerSettingsNew, null,
                        Modifier.size(36.dp).align(Alignment.Center).testTag("phone-power-icon"),
                        tint = if (connected) c.onSurface else c.onSurfaceVariant)
                    if (active) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)) {
                        ConnectionTimer(connectedSinceElapsed, seconds, fontSize = 11.sp, color = c.onSurface)
                    }
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (starting) {
                            CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.PowerSettingsNew, when {
                                active -> "Отключить VPN"
                                else -> "Подключить VPN"
                            }, Modifier.size(if (embedded) 44.dp else 52.dp),
                                tint = if (connected) c.onSurface else c.onSurfaceVariant)
                        }
                        // Only the power control shows the connection timer.
                        if (active) {
                            Spacer(Modifier.height(3.dp))
                            Box(contentAlignment = Alignment.Center) {
                                if (active) ConnectionTimer(connectedSinceElapsed, seconds,
                                    fontSize = if (tv) 11.sp else 13.sp, color = c.onSurface)
                            }
                        }
                    }
                }
                if (starting && fixedPowerLayout) {
                    CircularProgressIndicator(Modifier.matchParentSize().padding(4.dp), strokeWidth = 2.dp)
                }
            }
            // QR pairing and subscription dialogs remove D-pad focus. Restore
            // the main power control after each modal closes and on Activity
            // resume, not only at the first composition of the TV screen.
            LaunchedEffect(tv, tvFocusEpoch, tvModalVisible, starting) {
                if (tv && !tvModalVisible && !starting) {
                    // The Activity window regains focus asynchronously after dismissing
                    // a Compose Dialog. Request only when the power target is attached.
                    repeat(12) {
                        withFrameNanos { }
                        if (ownerView.hasWindowFocus()) {
                            // Restoring the host View first also handles a Dialog
                            // closed through a remote Back key after the Activity
                            // briefly had no focusable Compose target.
                            inputMode.requestInputMode(InputMode.Keyboard)
                            ownerView.requestFocus()
                            initialFocus.requestFocus()
                            withFrameNanos { }
                            if (powerFocused) return@LaunchedEffect
                        }
                        kotlinx.coroutines.delay(90)
                    }
                }
            }
            Spacer(Modifier.height(if (embedded) 6.dp else 16.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center) {
                if (connected) {
                    Icon(Icons.Default.CheckCircle, null, Modifier.size(17.dp), tint = c.primary)
                    Spacer(Modifier.width(6.dp))
                }
                Text(when (status) {
                    "connected" -> "Подключено"
                    "degraded" -> vpnVerificationLabel(error != null)
                    "starting" -> "Подключение…"
                    "error" -> "Соединение не установлено"
                    else -> "Отключено"
                }, color = if (connected) c.primary else c.onBackground,
                    textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold,
                    fontSize = if (embedded && !tv) 13.sp else 16.sp)
            }
            if (error != null) TextButton(onClick = error) { Text("Причина ошибки") }
            // The current country is already displayed in PageTitle on phones.
            // Keep the subscription list immediately below the connected state.
            Spacer(Modifier.height(if (embedded) 2.dp else 8.dp))

        }
    }
}

@Composable
internal fun ConnectionImportActions(
    onOpenImport: () -> Unit,
    onScanQr: (() -> Unit)?,
    onTvPair: (() -> Unit)? = null,
    hasSubscriptions: Boolean,
    importing: Boolean,
) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (!hasSubscriptions) {
            Text(if (onTvPair != null)
                "Отсканируйте QR-код телевизора в Phantom на телефоне или введите ссылку."
                else "Скопируйте ссылку подписки, затем нажмите «Добавить подписку или ключ».",
                modifier = Modifier.padding(bottom = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, color = c.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = onOpenImport, enabled = !importing,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).tvFocusRing()
                    .semantics { contentDescription = "Добавить подписку или ключ" },
                shape = RoundedCornerShape(15.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = c.primaryContainer, contentColor = c.onPrimaryContainer),
            ) {
                Icon(Icons.Default.ContentPaste, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Добавить подписку или ключ", fontSize = 13.sp)
            }
            if (onTvPair != null) {
                FilledTonalButton(
                    onClick = onTvPair,
                    enabled = !importing,
                    modifier = Modifier.heightIn(min = 48.dp).tvFocusRing()
                        .semantics { contentDescription = "Показать QR-код для передачи с телефона" },
                    shape = RoundedCornerShape(15.dp),
                ) {
                    Icon(Icons.Default.QrCode, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("QR с телефона", fontSize = 13.sp)
                }
            }
            if (onScanQr != null) {
                OutlinedIconButton(
                    onClick = onScanQr,
                    enabled = !importing,
                    modifier = Modifier.size(48.dp).tvFocusRing()
                        .semantics { contentDescription = "Сканировать QR-код подписки" },
                    colors = IconButtonDefaults.outlinedIconButtonColors(contentColor = c.primary),
                ) {
                    Icon(Icons.Default.QrCodeScanner, null, Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

/** Pending HTTPS proof is not a failed connection. Actual failures remain visible. */
internal fun vpnVerificationLabel(hasFailure: Boolean): String =
    if (hasFailure) "Связь не подтверждена" else "Проверка связи…"

/** Remote subscriptions precede single keys, with explicit pins first inside their
 * category. Selecting/connecting a server never rearranges provider cards.
 * Stable sort preserves imported order for all other owners.
 */
internal fun orderedSubscriptions(
    subscriptions: List<Subscription>,
    pinnedId: String?,
): List<Subscription> = subscriptions.sortedWith(
    compareByDescending<Subscription> {
        it.source.startsWith("https://", ignoreCase = true) ||
            it.source.startsWith("http://", ignoreCase = true)
    }.thenByDescending { it.id == pinnedId }
)

/** Identical subscription titles are distinguished without exposing private URLs. */
internal fun subscriptionDisplayName(owner: Subscription, all: List<Subscription>): String {
    // A user-given name wins over the provider's Profile-Title. Do not give
    // Phantom or any other provider a special label or presentation.
    fun label(subscription: Subscription): String =
        subscription.customTitle?.trim()?.takeIf(String::isNotEmpty)
            ?: subscription.title.trim()
    val title = label(owner)
    val duplicates = all.filter { label(it).equals(title, ignoreCase = true) }
    return if (duplicates.size <= 1) title
        else "$title · ${duplicates.indexOfFirst { it.id == owner.id } + 1}"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ServersPage(
    subscriptions: List<Subscription>, selected: Pair<Subscription, ServerProfile>?,
    pinnedId: String?, favorites: Set<String>, latency: Map<String, Long>,
    probing: Set<String>, measuring: Map<String, String>, refreshing: Set<String>, failed: Set<String>,
    onRefresh: (Subscription) -> Unit, manage: (Subscription) -> Unit,
    onAutoProbe: (Subscription) -> Unit, onManualPing: (Subscription) -> Unit,
    favorite: (String) -> Unit,
    choose: (Subscription, ServerProfile) -> Unit, openUrl: (String) -> Unit,
    header: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    listState: LazyListState? = null,
    activeSelected: Pair<Subscription, ServerProfile>? = null,
    activeTransport: String? = null,
) {
    val uiVisible = rememberUiVisible()
    val expansion = rememberSubscriptionExpansionStore()
    var details by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var inspectedServer by remember { mutableStateOf<ServerProfile?>(null) }
    // Keep initial expansion independent from selection, while restoring the
    // selected owner ordering. Connection-status updates never reorder groups.
    val entryOwnerId = remember(subscriptions.isEmpty()) {
        selected?.first?.id ?: pinnedId ?: subscriptions.firstOrNull()?.id
    }
    val groups = remember(subscriptions, pinnedId, favorites) {
        orderedSubscriptions(subscriptions, pinnedId).map { owner ->
            owner to owner.servers.sortedWith(compareByDescending<ServerProfile>(ProfileSelection::isProviderAutomatic)
                .thenByDescending { "${owner.id}:${it.id}" in favorites })
        }
    }
    val expandableIds = groups.filter { (owner, servers) ->
        owner.source.startsWith("https://", true) || owner.source.startsWith("http://", true) || servers.size != 1
    }.map { it.first.id }
    val c = MaterialTheme.colorScheme
    val tv = isTelevision()
    val ownListState = rememberLazyListState()
    LazyColumn(
        state = listState ?: ownListState,
        contentPadding = PaddingValues(start = if (tv) 8.dp else 16.dp,
            end = if (tv) 8.dp else 16.dp, top = 6.dp, bottom = 12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (header != null) item(key = "combined-home") { header() }
        if (groups.isEmpty() && header == null) item {
            Text("Добавьте подписку или ключ, чтобы увидеть серверы", Modifier.padding(12.dp))
        }
        if (expandableIds.isNotEmpty()) item(key = "subscription-expansion") {
            SubscriptionExpansionToggle(expansion, expandableIds) { it == entryOwnerId }
        }
        groups.forEach { (owner, servers) ->
            val remote = owner.source.startsWith("https://", true) || owner.source.startsWith("http://", true)
            val single = !remote && servers.size == 1
            val defaultExpanded = owner.id == entryOwnerId
            val show = expansion.isExpanded(owner.id, defaultExpanded)
            val name = subscriptionDisplayName(owner, subscriptions)
            if (!single) item(key = "header:${owner.id}") {
                Column(Modifier.animateItem(fadeInSpec = null, placementSpec = tween(220), fadeOutSpec = null)
                    .groupSurface(first = true, last = !show || servers.isEmpty())) {
                    // Title and actions share ONLY the top row. The update
                    // timestamp gets its own full-width line instead of wrapping
                    // into the ping/refresh touch targets on narrow phones.
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).heightIn(min = if (tv) 46.dp else 48.dp)
                            .tvFocusRing().clickable {
                                expansion.setExpanded(owner.id, !show)
                            }.semantics {
                                contentDescription = (if (show) "Свернуть" else "Раскрыть") + " подписку " + name
                            }, verticalAlignment = Alignment.CenterVertically) {
                            val angle by animateFloatAsState(if (show) 90f else 0f, tween(150),
                                label = "subscription expansion")
                            Icon(Icons.Default.ChevronRight, null,
                                Modifier.padding(horizontal = 6.dp).size(18.dp).rotate(angle), tint = c.primary)
                            Text(name, modifier = Modifier.weight(1f),
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontSize = 14.sp, lineHeight = 17.sp)
                            if (owner.id == pinnedId) Icon(Icons.Default.PushPin,
                                "Подписка закреплена", Modifier.padding(end = 4.dp).size(14.dp),
                                tint = c.primary)
                        }
                        // Keep identical action order on phone, tablet and TV.
                        if (remote) IconButton(onClick = { onRefresh(owner) },
                            enabled = owner.id !in refreshing,
                            modifier = Modifier.tvFocusRing().semantics {
                                contentDescription = "Обновить подписку $name"
                            }) {
                            if (owner.id in refreshing)
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Icon(Icons.Default.Refresh, null, tint = c.primary)
                        }
                        if (servers.any { ProtocolSupport.isSupported(it.scheme) }) {
                            IconButton(onClick = { onManualPing(owner) },
                                enabled = owner.id !in probing,
                                modifier = Modifier.tvFocusRing().semantics {
                                    contentDescription = "Проверить пинг $name"
                                }) {
                                if (owner.id in probing)
                                    CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Default.Speed, null,
                                    Modifier.size(20.dp), tint = c.primary)
                            }
                        }
                        OwnerMenu(name) { manage(owner) }
                    }
                    if (remote) {
                        val time = android.text.format.DateFormat.getTimeFormat(
                            androidx.compose.ui.platform.LocalContext.current).format(java.util.Date(owner.updatedAt))
                        val interval = intervalLabel(owner.customIntervalSeconds ?: owner.updateIntervalSeconds)
                        Text(if (owner.updatedAt > 0) "Обновлено $time · $interval" else interval,
                            modifier = Modifier.fillMaxWidth()
                                .padding(start = 35.dp, end = 12.dp, bottom = 4.dp),
                            color = c.onSurfaceVariant, fontSize = 11.sp, lineHeight = 15.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (owner.id in failed) Text("Ошибка обновления · серверы сохранены",
                            modifier = Modifier.padding(start = 35.dp, bottom = 3.dp),
                            color = c.error, fontSize = 11.sp)
                        ProviderInfo(owner, name, owner.id in details, {
                            details = ArrayList(if (owner.id in details) details - owner.id else details + owner.id)
                        }, openUrl)
                    }
                    if (show && owner.id !in probing) LaunchedEffect(owner.id, owner.servers, uiVisible) { if (uiVisible) onAutoProbe(owner) }
                }
            }
            if (single || show) items(servers.size, key = { "server:${owner.id}:${servers[it].id}" }) { index ->
                val server = servers[index]
                val id = "${owner.id}:${server.id}"
                val chosen = owner.id == selected?.first?.id && server.id == selected?.second?.id
                val remembered = owner.id != selected?.first?.id && owner.selectedServerId == server.id
                Column(Modifier.animateItem(fadeInSpec = null, placementSpec = tween(220), fadeOutSpec = null)
                    .groupSurface(first = single, last = index == servers.lastIndex)) {
                    if (!single) HorizontalDivider(color = c.outline.copy(alpha = .22f))
                    val rowColor by animateColorAsState(when {
                        chosen -> c.primary.copy(alpha = .12f)
                        remembered -> c.primary.copy(alpha = .06f)
                        else -> Color.Transparent
                    }, tween(150), label = "server selection")
                    val marker by animateColorAsState(if (chosen) c.primary else Color.Transparent,
                        tween(150), label = "server marker")
                    Row(Modifier.fillMaxWidth().background(rowColor)
                        .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.width(3.dp).height(24.dp)
                            .background(marker, RoundedCornerShape(2.dp)))
                        Row(Modifier.weight(1f).heightIn(min = 48.dp).tvFocusRing().combinedClickable(
                                onClick = { choose(owner, server) },
                                onLongClickLabel = "Открыть JSON конфигурации",
                                onLongClick = { inspectedServer = server },
                            )
                            .semantics { contentDescription = "Выбрать сервер ${displayServerName(server)}" }
                            .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(CountryFlags.flag(server), fontSize = if (tv) 19.sp else 18.sp)
                            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                Text(if (single) owner.customTitle ?: displayServerName(server) else displayServerName(server),
                                    fontSize = if (tv) 16.sp else 14.sp, lineHeight = if (tv) 20.sp else 17.sp,
                                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val observed = activeTransport.takeIf {
                                    activeSelected?.first?.id == owner.id && activeSelected?.second?.id == server.id
                                }
                                Text(rememberProtocolLabel(server, observed).ifEmpty { " " },
                                    color = c.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                    fontSize = if (tv) 12.sp else 10.sp, lineHeight = if (tv) 16.sp else 13.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (tv) Caption(SubscriptionPingText.display(latency[id], measuring[id] == server.raw))
                            }
                            if (!tv) {
                                // Keep latency next to the favorite action, inside the server's
                                // existing selection target. Reserve space so short results do
                                // not move the label when a new measurement begins.
                                Text(
                                    text = SubscriptionPingText.display(latency[id], measuring[id] == server.raw),
                                    modifier = Modifier.widthIn(min = if (single) 0.dp else 40.dp),
                                    color = c.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall, fontSize = 10.sp,
                                    textAlign = TextAlign.End,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        IconButton(onClick = { favorite(id) }, modifier = Modifier.tvFocusRing()) {
                            Icon(if (id in favorites) Icons.Default.Star else Icons.Default.StarBorder,
                                if (id in favorites) "Убрать из избранного" else "В избранное", Modifier.size(19.dp),
                                tint = if (id in favorites) Color(0xFFCEB36D) else c.onSurfaceVariant)
                        }
                        if (isTelevision()) {
                            IconButton(
                                onClick = { inspectedServer = server },
                                modifier = Modifier.tvFocusRing().semantics {
                                    contentDescription = "Открыть JSON конфигурации ${displayServerName(server)}"
                                }
                            ) { Icon(Icons.Default.Code, null, Modifier.size(19.dp)) }
                        }
                        if (single && ProtocolSupport.isSupported(server.scheme)) {
                            IconButton(onClick = { onManualPing(owner) },
                                enabled = owner.id !in probing,
                                modifier = Modifier.tvFocusRing().semantics {
                                    contentDescription = "Проверить пинг $name"
                                }) {
                                if (owner.id in probing) CircularProgressIndicator(
                                    Modifier.size(17.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Default.Speed, null,
                                    Modifier.size(20.dp), tint = c.primary)
                            }
                        }
                        if (single && owner.id == pinnedId) Icon(Icons.Default.PushPin,
                            "Ключ закреплён", Modifier.size(14.dp), tint = c.primary)
                        if (single) OwnerMenu(name) { manage(owner) }
                    }
                    if (single && owner.id !in probing) LaunchedEffect(owner.id, server.raw, uiVisible) { if (uiVisible) onAutoProbe(owner) }
                }
            }
            item(key = "gap:${owner.id}") { Spacer(Modifier.height(6.dp)) }
        }
        if (footer != null) item(key = "combined-footer") { footer() }
     }
    inspectedServer?.let { selectedServer ->
        ServerConfigSheet(selectedServer) { inspectedServer = null }
    }
}

// Draw one continuous outline while keeping individual server rows lazy.
@Composable
internal fun Modifier.groupSurface(first: Boolean, last: Boolean): Modifier {
    val c = MaterialTheme.colorScheme
    val radius = 16.dp
    val shape = RoundedCornerShape(if (first) radius else 0.dp, if (first) radius else 0.dp,
        if (last) radius else 0.dp, if (last) radius else 0.dp)
    return clip(shape).background(c.surface).drawWithContent {
        drawContent()
        val stroke = 1.dp.toPx()
        val r = radius.toPx()
        val top = if (first) stroke / 2 else -r
        val bottom = if (last) size.height - stroke / 2 else size.height + r
        drawRoundRect(c.outline.copy(alpha = .70f), Offset(stroke / 2, top),
            Size(size.width - stroke, bottom - top), CornerRadius(r), style = Stroke(stroke))
    }
}

@Composable
private fun OwnerMenu(name: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.tvFocusRing()) {
        Icon(Icons.Default.MoreVert, "Управление подпиской $name")
    }
}

internal fun intervalLabel(seconds: Long): String {
    return when {
        seconds == 3600L -> "Каждый час"
        seconds % 3600L == 0L -> "Каждые ${seconds / 3600} ч."
        seconds % 60L == 0L -> "Каждые ${seconds / 60} мин."
        else -> "Интервал $seconds с"
    }
}

@Composable
internal fun ProviderInfo(sub: Subscription, displayName: String, details: Boolean, toggle: () -> Unit, openUrl: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val tv = isTelevision()
    val upload = sub.uploadBytes
    val download = sub.downloadBytes
    val traffic = when {
        upload != null && download != null -> sizeLabel(runCatching { Math.addExact(upload, download) }.getOrDefault(Long.MAX_VALUE))
        upload != null -> "↑ " + sizeLabel(upload)
        download != null -> "↓ " + sizeLabel(download)
        else -> null
    }
    val limit = sub.totalBytes?.let { if (it == 0L) "∞" else sizeLabel(it) }
    val expiry = sub.expiresAt
    val account = SubscriptionHeaders.safeHttpUrl(sub.webPageUrl)
    val support = SubscriptionHeaders.safeHttpUrl(sub.supportUrl)
    // Keep the entire owner summary and its detail action in ONE metadata row.
    // All remote providers use the same layout; no provider-specific shortcut.
    Column(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 0.dp)) {
        if (!tv) {
            SubscriptionMetadataPanel(
                traffic = listOfNotNull(traffic, limit).joinToString(" / ").ifBlank { "—" },
                trafficTitle = if (traffic == null && limit != null) "Лимит" else "Трафик",
                expiry = expiry, displayName = displayName, details = details,
                toggle = toggle, account = account, support = support, openUrl = openUrl,
            )
        } else Row(Modifier.fillMaxWidth().heightIn(min = 50.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (account != null) IconButton(
                onClick = { openUrl(account) }, modifier = Modifier.size(38.dp).tvFocusRing()
            ) {
                Icon(Icons.Default.Info, "Кабинет $displayName",
                    Modifier.size(18.dp), tint = c.primary)
            }
            if (traffic != null || limit != null) Column(Modifier.weight(1f)) {
                Caption(if (traffic == null) "Лимит" else "Трафик")
                Text(listOfNotNull(traffic, limit).joinToString(" / ") {
                    it.replace(" ", "\u00A0")
                }, fontSize = 12.sp, lineHeight = 14.sp, maxLines = if (tv) 6 else 2)
            } else Spacer(Modifier.weight(1f))
            if (expiry != null) {
                // The whole date/details column is a 48+ dp touch target.
                // No redundant third row just to show "Подробнее".
                Column(
                    Modifier.weight(1f).heightIn(min = 48.dp)
                        .tvFocusRing()
                        .clickable(onClick = toggle)
                        .semantics { contentDescription = "Подробнее о $displayName" },
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Caption(if (expiry == 0L) "Срок" else
                        "До · ${daysLeft(expiry, System.currentTimeMillis() / 1000)} дн.")
                    Text(if (expiry == 0L) "Бессрочно" else dateLabel(expiry),
                        fontSize = 12.sp, lineHeight = 14.sp, maxLines = if (tv) 3 else 1)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (details) "Меньше" else "Подробнее",
                            fontSize = 11.sp, color = c.primary, maxLines = if (tv) 2 else 1)
                        Icon(if (details) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            null, Modifier.size(14.dp), tint = c.primary)
                    }
                }
            } else {
                TextButton(onClick = toggle,
                    contentPadding = PaddingValues(horizontal = 5.dp),
                    modifier = Modifier.weight(1f).tvFocusRing().semantics {
                        contentDescription = "Подробнее о $displayName"
                    }) {
                    Text(if (details) "Меньше" else "Подробнее", fontSize = 11.sp)
                    Icon(if (details) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        null, Modifier.size(15.dp))
                }
            }
            if (support != null) IconButton(
                onClick = { openUrl(support) }, modifier = Modifier.size(38.dp).tvFocusRing()
            ) {
                val host = android.net.Uri.parse(support).host?.lowercase()
                Icon(if (host in setOf("t.me", "telegram.me"))
                    Icons.Default.Send else Icons.Default.SupportAgent,
                    "Поддержка $displayName", Modifier.size(18.dp), tint = c.primary)
            }
        }
        if (details) {
            sub.announcement?.takeIf(String::isNotBlank)?.let { Text(it) }
            if (sub.updatedAt > 0) Caption("Обновлено " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(sub.updatedAt)))
            Caption("Автообновление · " + intervalLabel(sub.customIntervalSeconds ?: sub.updateIntervalSeconds))
            upload?.let { Caption("Отправлено · " + sizeLabel(it)) }
            download?.let { Caption("Получено · " + sizeLabel(it)) }
            Spacer(Modifier.height(8.dp))
        }
    }
}


@Composable
private fun SubscriptionValuePill(value: String, lines: Int) {
    val c = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(50),
        color = c.subscriptionPillColor(),
        border = BorderStroke(1.dp, c.outline.copy(alpha = .48f)),
    ) {
        Text(value, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
            color = c.onSurface, fontSize = 12.sp, lineHeight = 15.sp,
            fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
            minLines = lines, maxLines = 2)
    }
}

@Composable
private fun SubscriptionMetadataPanel(
    traffic: String, trafficTitle: String, expiry: Long?, displayName: String, details: Boolean,
    toggle: () -> Unit, account: String?, support: String?, openUrl: (String) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val date = when {
        expiry == null || expiry == 0L -> "Срок"
        else -> "До " + dateLabel(expiry)
    }
    val remaining = when {
        expiry == null -> "—"
        expiry == 0L -> "Бессрочно"
        else -> "${daysLeft(expiry, System.currentTimeMillis() / 1000)} дн."
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        shape = RoundedCornerShape(10.dp), color = c.subscriptionPanelColor(),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Retain both provider actions on narrow phones; decorative icons yield first.
            val compact = maxWidth < 310.dp
            val padding = if (compact) 6.dp else 8.dp
            val spacing = if (compact) 4.dp else 6.dp
            val actionCount = (if (account != null) 1 else 0) + (if (support != null) 1 else 0)
            val cellWidth = (maxWidth - padding * 2 - 1.dp - 38.dp * actionCount - spacing * (2 + actionCount)) / 2
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val valueStyle = LocalTextStyle.current.merge(TextStyle(fontSize = 12.sp, lineHeight = 15.sp,
                fontWeight = FontWeight.Medium))
            // NBSP alone cannot prevent Android's emergency character wrapping
            // when a whole quantity is wider than its column. Keep the same pills
            // and action buttons, stacking the two values only when needed.
            val minimumTextWidth = (traffic.split(" / ") + remaining).maxOf { value ->
                measurer.measure(AnnotatedString(value), style = valueStyle,
                    softWrap = false, maxLines = 1).size.width
            }
            val stacked = minimumTextWidth > with(density) { (cellWidth - 12.dp).roundToPx() }
            val valueWidth = if (stacked) maxWidth - padding * 2 - 38.dp * actionCount - spacing * actionCount
                else cellWidth
            val textWidth = with(density) { (valueWidth - 12.dp).roundToPx().coerceAtLeast(1) }
            val lines = listOf(traffic, remaining).maxOf { value ->
                measurer.measure(AnnotatedString(value), style = valueStyle, maxLines = 2,
                    constraints = Constraints(maxWidth = textWidth)).lineCount
            }.coerceIn(1, 2)
            val trafficCell: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier, verticalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!compact) {
                            Icon(Icons.Default.Storage, null, Modifier.size(13.dp), tint = c.onSurfaceVariant)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(trafficTitle, fontSize = 11.sp, lineHeight = 14.sp, color = c.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(3.dp))
                    SubscriptionValuePill(traffic, lines)
                }
            }
            val expiryCell: @Composable (Modifier) -> Unit = { modifier ->
                Column(
                    modifier.heightIn(min = 48.dp).tvFocusRing()
                        .clickable(onClick = toggle)
                        .semantics { contentDescription = "Подробнее о $displayName" },
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!compact) {
                            Icon(Icons.Default.DateRange, null, Modifier.size(13.dp), tint = c.onSurfaceVariant)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(date, fontSize = 11.sp, lineHeight = 14.sp,
                            modifier = Modifier.weight(1f), color = c.onSurfaceVariant, maxLines = 2)
                        Icon(if (details) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            null, Modifier.size(14.dp), tint = c.primary)
                    }
                    Spacer(Modifier.height(3.dp))
                    SubscriptionValuePill(remaining, lines)
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = padding, vertical = 5.dp)
                .heightIn(min = 48.dp).height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing)) {
                if (account != null) IconButton(
                    onClick = { openUrl(account) }, modifier = Modifier.size(38.dp).tvFocusRing()
                ) {
                    Icon(Icons.Default.Info, "Кабинет $displayName",
                        Modifier.size(18.dp), tint = c.primary)
                }
                if (stacked) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        trafficCell(Modifier.fillMaxWidth())
                        HorizontalDivider(color = c.outline.copy(alpha = .55f))
                        expiryCell(Modifier.fillMaxWidth())
                    }
                } else {
                    trafficCell(Modifier.weight(1f).fillMaxHeight())
                    Box(Modifier.width(1.dp).height(32.dp).background(c.outline.copy(alpha = .55f)))
                    expiryCell(Modifier.weight(1f).fillMaxHeight())
                }
                if (support != null) IconButton(
                    onClick = { openUrl(support) }, modifier = Modifier.size(38.dp).tvFocusRing()
                ) {
                    val host = android.net.Uri.parse(support).host?.lowercase()
                    Icon(if (host in setOf("t.me", "telegram.me"))
                        Icons.Default.Send else Icons.Default.SupportAgent,
                        "Поддержка $displayName", Modifier.size(18.dp), tint = c.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppUpdateSheet(
    release: PhantomRelease,
    downloading: Boolean,
    progress: Int,
    speedBytesPerSecond: Long,
    readyToInstall: Boolean,
    error: String?,
    transferMode: String = "",
    onLater: () -> Unit,
    onUpdate: () -> Unit,
    onDownloadInBrowser: () -> Unit,
    onCancelDownload: () -> Unit,
    signingMismatch: Boolean = false,
    onOpenBackup: () -> Unit = {},
    onMinimize: (() -> Unit)? = null,
) {
    val c = MaterialTheme.colorScheme
    val brief = remember(release.notes) { ReleaseNotes.summary(release.notes, 3) }
    val details = remember(release.notes) { ReleaseNotes.summary(release.notes, 15) }
    var expanded by rememberSaveable(release.version) { mutableStateOf(false) }
    val downloadInProgress by rememberUpdatedState(downloading)
    val tv = isTelevision()
    val maxHeight = (LocalConfiguration.current.screenHeightDp.dp *
        (if (tv) 0.80f else 0.82f)).coerceAtLeast(280.dp)
    val blocked = signingMismatch ||
        error?.startsWith("Подпись обновления не совпадает") == true
    val sheetBody: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().heightIn(max = maxHeight)
                .padding(horizontal = if (tv) 22.dp else 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.SystemUpdateAlt, null, tint = c.primary,
                    modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Обновление Phantom",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold)
                    Caption((if (release.isBeta) "Бета-версия " else "Версия ") +
                        release.version)
                }
                if (downloading && onMinimize != null) TextButton(onClick = onMinimize,
                    modifier = Modifier.tvFocusRing()) { Text("Свернуть") }
            }
            if (release.delta != null && !readyToInstall) {
                val deltaMb = release.delta.sizeBytes.toDouble() / 1_048_576.0
                val fullMb = release.sizeBytes.toDouble() / 1_048_576.0
                Caption("Экономное обновление: ≈" +
                    String.format(java.util.Locale.US, "%.1f", deltaMb) + " МБ вместо " +
                    String.format(java.util.Locale.US, "%.0f", fullMb) +
                    " МБ; при необходимости загрузим полный APK")
            }
            if (brief.isNotBlank()) {
                Text(if (expanded) details else brief,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    fontSize = 13.sp, lineHeight = 18.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 5,
                    overflow = TextOverflow.Ellipsis,
                    color = c.onSurfaceVariant)
                if (brief != details) TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.align(Alignment.End).tvFocusRing()) {
                    Text(if (expanded) "Меньше" else "Ещё")
                }
            }
            if (downloading) {
                LinearProgressIndicator(progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth())
                Caption((transferMode.ifBlank { "Загрузка обновления" }) +
                    " · $progress%" + if (speedBytesPerSecond > 0L)
                    " · " + speedBytesPerSecond / 1024L + " КБ/с" else "")
            }
            if (blocked) {
                Surface(color = c.errorContainer.copy(alpha = .45f),
                    shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(11.dp)) {
                        Text("Другая подпись приложения",
                            fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            color = c.onErrorContainer)
                        Spacer(Modifier.height(5.dp))
                        Text("Android не разрешит обновление поверх этой копии. " +
                            "Сначала сохраните подписки и настройки в резервную копию. " +
                            "Не удаляйте Phantom до сохранения файла.",
                            fontSize = 12.sp, lineHeight = 17.sp,
                            color = c.onErrorContainer)
                        TextButton(onClick = onOpenBackup, modifier = Modifier.tvFocusRing()) {
                            Text("Резервная копия")
                        }
                    }
                }
            } else error?.let {
                Text(it, color = c.error, style = MaterialTheme.typography.bodySmall)
            }
            if (!downloading && !blocked && error != null) TextButton(
                onClick = onDownloadInBrowser,
                modifier = Modifier.align(Alignment.Start).tvFocusRing()
            ) {
                Icon(Icons.Default.OpenInBrowser, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Скачать через браузер")
            }
            val shape = RoundedCornerShape(14.dp)
            Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = { if (downloading) onCancelDownload() else onLater() },
                    shape = shape,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = c.surfaceVariant, contentColor = c.onSurface),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).tvFocusRing(shape)
                ) { Text(if (downloading) "Остановить" else "Позже") }
                Button(
                    onClick = onUpdate, enabled = !downloading && !blocked,
                    shape = shape,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).tvFocusRing(shape)
                ) {
                    Text(when {
                        blocked -> "Недоступно"
                        downloading -> "Скачивание…"
                        readyToInstall -> "Установить"
                        else -> "Обновить"
                    })
                }
            }
        }
    }
    if (tv) {
        Dialog(onDismissRequest = { if (downloading) onMinimize?.invoke() else onLater() },
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                modifier = Modifier.fillMaxWidth(.72f).widthIn(max = 660.dp)
                    .heightIn(max = maxHeight),
                shape = RoundedCornerShape(22.dp),
                color = c.surface
            ) { sheetBody() }
        }
    } else ModalBottomSheet(
        onDismissRequest = { if (downloading) onMinimize?.invoke() else onLater() },
        containerColor = c.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !downloadInProgress || onMinimize != null }),
    ) { sheetBody() }
}

@Composable
internal fun OtaCompactBanner(version: String, downloading: Boolean, progress: Int,
    speed: Long, error: String?, ready: Boolean, onOpen: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .tvFocusRing(RoundedCornerShape(12.dp)).clickable(onClick = onOpen),
        color = c.surface, contentColor = c.onSurface, shape = RoundedCornerShape(12.dp)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.SystemUpdateAlt, null, tint = c.primary)
                Spacer(Modifier.width(8.dp))
                Text(when {
                    downloading -> "Обновление $version · $progress%" +
                        if (speed > 0) " · ${speed / 1024L} КБ/с" else ""
                    error != null -> "Обновление $version · требуется внимание"
                    ready -> "Обновление $version · готово к установке"
                    else -> "Обновление $version"
                }, Modifier.weight(1f), fontSize = 12.sp, color = c.onSurface)
                Icon(Icons.Default.ExpandMore, "Открыть обновление", tint = c.primary)
            }
            if (downloading) LinearProgressIndicator(progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth().padding(top = 5.dp))
        }
    }
}

internal fun daysLeft(expiry: Long, now: Long): Long =
    if (expiry <= now) 0L else (expiry - now - 1L) / 86400L + 1L


/**
 * Provider-reported metadata only. Unknown expiry or traffic must never be
 * mistaken for an active paid plan; checkout belongs to the official store.
 */
internal data class SubscriptionAccessSnapshot(
    val daysRemaining: Long?,
    val usedBytes: Long?,
    val limitBytes: Long?,
    val progress: Float?,
)

internal fun subscriptionAccessSnapshot(sub: Subscription, nowSeconds: Long): SubscriptionAccessSnapshot {
    val days = sub.expiresAt?.takeIf { it > 0L }?.let { daysLeft(it, nowSeconds) }
    val uploaded = sub.uploadBytes?.coerceAtLeast(0L)
    val downloaded = sub.downloadBytes?.coerceAtLeast(0L)
    val used = when {
        uploaded != null && downloaded != null ->
            if (Long.MAX_VALUE - uploaded < downloaded) Long.MAX_VALUE else uploaded + downloaded
        else -> uploaded ?: downloaded
    }
    val limit = sub.totalBytes?.takeIf { it > 0L }
    val progress = if (limit != null && used != null)
        (used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0).toFloat()
    else null
    return SubscriptionAccessSnapshot(days, used, limit, progress)
}

/** This page alone uses the optional first-party account name from the server. */
internal fun subscriptionAccountLabel(sub: Subscription): String =
    if (supportsDeviceManagement(sub.source)) sub.accountTitle?.trim()
        ?.takeIf { it.isNotBlank() }
        ?: sub.customTitle?.takeIf { it.isNotBlank() } ?: sub.title
    else sub.customTitle?.takeIf { it.isNotBlank() } ?: sub.title

@Composable
private fun SubscriptionAccessSummary(sub: Subscription, titleOverride: String? = null) {
    val colors = MaterialTheme.colorScheme
    val tv = isTelevision()
    val access = subscriptionAccessSnapshot(sub, System.currentTimeMillis() / 1000L)
    val status = when (access.daysRemaining) {
        null -> "Срок не указан"
        0L -> "Срок истёк"
        else -> "Осталось ${access.daysRemaining} дн."
    }
    val date = sub.expiresAt?.takeIf { it in 1L..253402300799L }?.let {
        java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, Locale("ru", "RU"))
            .format(java.util.Date(it * 1000L))
    }
    val limit = when (sub.totalBytes) {
        null -> "Не указан"
        0L -> "Без лимита"
        else -> access.limitBytes?.let(::sizeLabel) ?: "Не указан"
    }
    Surface(
        modifier = if (tv) Modifier.tvFocusRing(RoundedCornerShape(16.dp))
            .focusable() else Modifier,
        color = colors.surfaceVariant.copy(alpha = .37f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, colors.outline.copy(alpha = .2f))
    ) {
        Column(Modifier.fillMaxWidth().padding(11.dp)) {
            Text("ВЫБРАННАЯ ПОДПИСКА", fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                color = colors.onSurfaceVariant)
            Spacer(Modifier.height(5.dp))
            Text(titleOverride?.takeIf { it.isNotBlank() } ?: subscriptionAccountLabel(sub),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = if (tv) 8 else 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = colors.outline.copy(alpha = .2f))
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                Column(Modifier.weight(1f)) {
                    Caption("СРОК")
                    Spacer(Modifier.height(4.dp))
                    Text(status, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                        color = if (access.daysRemaining == 0L) colors.error else colors.onSurface)
                    date?.let { Caption("До $it") }
                }
                Column(Modifier.weight(1f)) {
                    Caption("ТРАФИК")
                    Spacer(Modifier.height(4.dp))
                    Text(access.usedBytes?.let(::sizeLabel)?.replace(" ", "\u00A0") ?: "—",
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Caption("Лимит: $limit")
                }
            }
            access.progress?.let { fraction ->
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(6.dp)),
                    color = colors.primary, trackColor = colors.outline.copy(alpha = .16f))
            }
            Spacer(Modifier.height(6.dp))
            Caption("Данные получены от сервера подписки")
        }
    }
}

/** The customer portal is available only for our own subscriptions, never imported third-party links. */
internal fun supportsDeviceManagement(source: String): Boolean =
    SubscriptionDevicesApi.supports(source)

@Composable
private fun DeviceManagementEntry(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = Modifier.fillMaxWidth()
            .tvFocusRing(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Управление подключёнными устройствами" },
        shape = shape,
        color = colors.surfaceVariant.copy(alpha = .37f),
        border = BorderStroke(1.dp, colors.outline.copy(alpha = .28f)),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Devices, null, tint = colors.primary,
                modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(12.dp))
            Text("Мои устройства", modifier = Modifier.weight(1f),
                fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Icon(Icons.Default.ChevronRight, null,
                tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun SubscriptionAccessCard(
    subscription: Subscription,
    accountTitleOverride: String? = null,
    openDevices: (() -> Unit)? = null,
    openRenewal: (() -> Unit)? = null,
    renewalUnavailable: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.primary.copy(alpha = .30f)),
    ) {
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Star, null, tint = colors.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(9.dp))
                Text("Ваш доступ", fontWeight = FontWeight.SemiBold,
                    style = if (isTelevision()) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium)
            }
            Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                SubscriptionAccessSummary(subscription, accountTitleOverride)
                if (supportsDeviceManagement(subscription.source)) {
                    openDevices?.let { DeviceManagementEntry(onClick = it) }
                    if (renewalUnavailable != null) {
                        Caption(renewalUnavailable)
                    } else openRenewal?.let {
                        OutlinedButton(
                            onClick = it,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).tvFocusRing(),
                            shape = RoundedCornerShape(13.dp),
                        ) { Text("Продлить подписку") }
                    }
                }
            }
        }
    }
}
