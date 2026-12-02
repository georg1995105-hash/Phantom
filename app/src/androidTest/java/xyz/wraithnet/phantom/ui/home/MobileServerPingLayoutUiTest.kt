package xyz.wraithnet.phantom.ui.home

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.ui.captureUiProof
import xyz.wraithnet.phantom.ui.theme.PhantomTheme
import xyz.wraithnet.phantom.ui.theme.PhantomThemeMode
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.ExitNetworkLookup
import java.util.UUID
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class MobileServerPingLayoutUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun compactPhoneShowsSixCountriesAndKeepsFullTransportText() {
        val status = mutableStateOf("disconnected")
        val names = listOf("Автовыбор", "Эстония", "Теневой маршрут", "Германия", "Нидерланды", "Польша (Gemini)", "Финляндия")
        val servers = names.mapIndexed { index, name ->
            ServerProfile("compact-$index", name, "xray", raw = """{"outbounds":[{"protocol":"vless","streamSettings":{"network":"xhttp","security":"reality"}}]}""")
        }
        val owner = Subscription(UUID.randomUUID().toString(), "VpnKavkaz 🚀", "https://example.invalid/sub", servers,
            downloadBytes = 6_000_000_000_000L, totalBytes = 0L)
        compose.setContent {
            PhantomTheme(PhantomThemeMode.FOREST) {
                Column(Modifier.width(360.dp).height(780.dp).background(MaterialTheme.colorScheme.background)) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ServersPage(listOf(owner), owner to servers.first(), null, emptySet(), emptyMap(),
                            emptySet(), emptyMap(), emptySet(), emptySet(), {}, {}, {}, {}, {}, { _, _ -> }, {},
                            header = {
                                Column {
                                    PageTitle(Destination.HOME,
                                        exit = if (status.value == "connected")
                                            ExitNetworkLookup.Info("203.0.113.2", "SE", "ALEXHOST S.R.L.", "AS123")
                                        else null)
                                    ConnectionPage(status.value, 37, {}, null, true, embedded = true,
                        subscriptionLabel = "VpnKavkaz 🚀")
                                }
                            })
                    }
                    TabBar(Destination.HOME) {}
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("VLESS · XHTTP · REALITY · JSON", useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Выбрать сервер Польша (Gemini)").assertIsDisplayed()
        captureUiProof(compose, "compact-phone-disconnected").recycle()
        compose.runOnIdle { status.value = "connected" }
        compose.onNodeWithContentDescription("Выбрать сервер Польша (Gemini)").assertIsDisplayed()
        // Unlike the previous stripped-down proof, the connected screenshot
        // must include the complete header with exit country and provider.
        compose.onNodeWithText("Сеть · ALEXHOST S.R.L.").assertIsDisplayed()
        compose.onNodeWithText("Швеция", substring = true).assertIsDisplayed()
        captureUiProof(compose, "compact-phone-connected").recycle()
    }

    @Test fun carbonUsesCurrentThemePaletteAndKeepsExitHeader() {
        val theme = mutableStateOf(PhantomThemeMode.FOREST)
        val expectedSurfaceColor = mutableStateOf(0)
        val exit = ExitNetworkLookup.Info("203.0.113.2", "SE", "ALEXHOST S.R.L.", "AS123")
        compose.setContent {
            PhantomTheme(theme.value) {
                val surfaceArgb = MaterialTheme.colorScheme.surface.toArgb()
                SideEffect { expectedSurfaceColor.value = surfaceArgb }
                Column(Modifier.width(360.dp).background(MaterialTheme.colorScheme.background)) {
                    PageTitle(Destination.HOME, exit = exit)
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        ConnectionPage("connected", 37L, {}, null, true, embedded = true,
                            subscriptionLabel = "VpnKavkaz 🚀")
                    }
                }
            }
        }
        for (mode in listOf(PhantomThemeMode.FOREST, PhantomThemeMode.NIGHT,
                PhantomThemeMode.GRAPHITE, PhantomThemeMode.LIGHT, PhantomThemeMode.AUTO)) {
            compose.runOnIdle { theme.value = mode }
            compose.waitForIdle()
            compose.onNodeWithText("Сеть · ALEXHOST S.R.L.").assertIsDisplayed()
            compose.onNodeWithText("Швеция", substring = true).assertIsDisplayed()
            val card = compose.onNodeWithTag("phantom-carbon-card").captureToImage().asAndroidBitmap()
            // Sample the free left edge of the first row: outside icon, text
            // and border. It must match this theme's surface, not fixed navy.
            val actual = card.getPixel(10, card.height / 3)
            val expected = expectedSurfaceColor.value
            fun channel(color: Int, shift: Int): Int = (color shr shift) and 255
            for (shift in listOf(16, 8, 0)) {
                assertTrue("Carbon ${mode.name} ignores its theme palette",
                    kotlin.math.abs(channel(actual, shift) - channel(expected, shift)) <= 25)
            }
            captureUiProof(compose, "carbon-theme-${mode.name.lowercase()}").recycle()
        }
    }

    @Test fun disconnectedPowerIconIsCenteredAndConnectionDoesNotMoveTheOuterControl() {
        val status = mutableStateOf("disconnected")
        compose.setContent {
            MaterialTheme {
                // LazyColumn has 16 dp horizontal padding before Carbon's own 20 dp.
                Box(Modifier.width(360.dp).padding(horizontal = 16.dp)) {
                    ConnectionPage(status.value, 37, {}, null, true, embedded = true,
                                        subscriptionLabel = "VpnKavkaz 🚀")
                }
            }
        }
        compose.onNodeWithTag("phantom-carbon-card").assertExists()
        compose.onNodeWithText("VpnKavkaz 🚀").assertIsDisplayed()
        compose.onNodeWithText("🇳🇱 Нидерланды").assertDoesNotExist()
        val carbonBounds = compose.onNodeWithTag("phantom-carbon-card").getUnclippedBoundsInRoot()
        // Subscription cards are inset 16 dp; Carbon adds 20 dp on both sides.
        assertEquals(36f, carbonBounds.left.value, 1f)
        assertEquals(288f, (carbonBounds.right - carbonBounds.left).value, 1f)
        assertTrue("Carbon should be compact but readable",
            (carbonBounds.bottom - carbonBounds.top).value in 118f..134f)
        val control = compose.onNodeWithContentDescription("Подключить VPN")
        val circle = control.getUnclippedBoundsInRoot()
        val icon = compose.onNodeWithTag("phone-power-icon", useUnmergedTree = true)
        fun assertIconCentered() {
            // Layout uses integer pixels: opposite odd/even sizes can differ
            // by half a pixel even with Alignment.Center. Compare in pixels.
            val outer = compose.onNodeWithContentDescription(
                if (status.value == "connected") "Отключить VPN" else "Подключить VPN"
            ).fetchSemanticsNode().boundsInRoot
            val inner = icon.fetchSemanticsNode().boundsInRoot
            assertEquals(outer.center.x, inner.center.x, 0.5f)
            assertEquals(outer.center.y, inner.center.y, 0.5f)
        }
        assertIconCentered()
        compose.runOnIdle { status.value = "connected" }
        assertEquals(circle, compose.onNodeWithContentDescription("Отключить VPN").getUnclippedBoundsInRoot())
        assertIconCentered()
        compose.onNodeWithText("00:00:37", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { status.value = "disconnected" }
        assertIconCentered()
    }

    @Test fun carbonStatusFitsAtNormalAndLargeFontsWithoutHidingControls() {
        val status = mutableStateOf("disconnected")
        val scale = mutableStateOf(1f)
        val width = mutableStateOf(320)
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current.density
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density, scale.value)) {
                PhantomTheme(PhantomThemeMode.GRAPHITE) {
                    Box(Modifier.width(width.value.dp).padding(horizontal = 16.dp)) {
                        PhantomCarbonConnectionCard(status.value, "Phantom VPN", 0L, 0L, {},
                            if (status.value in setOf("error", "degraded")) ({}) else null)
                    }
                }
            }
        }
        for (fontScale in listOf(1f, 1.6f)) {
            for (screenWidth in listOf(320, 360)) {
                for (state in listOf("disconnected", "starting", "connected", "degraded", "error")) {
                    compose.runOnIdle {
                        scale.value = fontScale
                        width.value = screenWidth
                        status.value = state
                    }
                    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    compose.onNodeWithTag("phantom-carbon-status", useUnmergedTree = true)
                        .assertIsDisplayed()
                        .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) {
                            it(layouts)
                        }
                    val layout = layouts.single()
                    captureUiProof(compose, "carbon-status-$state-width-$screenWidth-font-$fontScale").recycle()
                    assertTrue("Status clipped: $state/$fontScale/$screenWidth; " +
                        "size=${layout.size}, paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height}, " +
                        "lines=${layout.lineCount}, widthOverflow=${layout.didOverflowWidth}, " +
                        "heightOverflow=${layout.didOverflowHeight}, " +
                        "maxLinesExceeded=${layout.multiParagraph.didExceedMaxLines}", !layout.hasVisualOverflow)
                    assertTrue("Status font too large", layout.layoutInput.style.fontSize.value <= 18f)
                    compose.onNodeWithTag("phone-power-icon", useUnmergedTree = true).assertIsDisplayed()
                    if (state in setOf("degraded", "error")) {
                        compose.onNodeWithContentDescription("Причина ошибки").assertIsDisplayed()
                    }
                }
            }
        }
    }

    @Test fun mixedJsonDescriptionsStayVisibleAndFollowOnlyTheirOwnActiveProfile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
        val id = UUID.randomUUID().toString()
        // Neither the provider nor the profile has a special automatic-selection name.
        val firstServer = ServerProfile("same-id", "Adaptive route", "xray", raw = """{"outbounds":[
            {"tag":"x","protocol":"vless","streamSettings":{"network":"xhttp","security":"reality"}},
            {"tag":"t","protocol":"vless","streamSettings":{"network":"tcp","security":"reality"}},
            {"tag":"h","protocol":"hysteria","streamSettings":{"network":"hysteria","security":"tls"}}
        ]}""")
        val secondServer = ServerProfile("same-id", "Other route", "xray", raw = """{"outbounds":[
            {"tag":"w","protocol":"vmess","streamSettings":{"network":"ws","security":"tls"}}
        ]}""")
        val first = Subscription("$id-a", "First provider", "https://first.invalid/sub", listOf(firstServer))
        val second = Subscription("$id-b", "Second provider", "https://second.invalid/sub", listOf(secondServer))
        val selected = mutableStateOf(second to secondServer)
        val active = mutableStateOf<Pair<Subscription, ServerProfile>?>(null)
        val transport = mutableStateOf<String?>(null)
        val sharedExpansion = SubscriptionExpansionStore(context)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(320.dp).fillMaxHeight()) {
                    ServersPage(listOf(first, second), selected.value, null, emptySet(), emptyMap(),
                        probing = emptySet(), measuring = emptyMap(), refreshing = emptySet(), failed = emptySet(),
                        onRefresh = {}, manage = {}, onAutoProbe = {}, onManualPing = {}, favorite = {},
                        choose = { owner, server -> selected.value = owner to server }, openUrl = {},
                        activeSelected = active.value, activeTransport = transport.value,
                        sharedExpansion = sharedExpansion)
                }
            }
        }
        compose.onNodeWithContentDescription("Раскрыть подписку First provider").performClick()
        fun waitLabel(label: String) {
            compose.waitUntil(5_000) { compose.onAllNodesWithText(label, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        }
        waitLabel("VLESS · XHTTP · REALITY · JSON")
        waitLabel("VMESS · WS · TLS · JSON")
        val firstRow = compose.onNodeWithContentDescription("Выбрать сервер Adaptive route")
        val secondRow = compose.onNodeWithContentDescription("Выбрать сервер Other route")
        val bounds = listOf(firstRow, secondRow).map { it.getUnclippedBoundsInRoot() }
        firstRow.performClick()
        compose.waitForIdle()
        assertEquals("Changing selected server must not reorder subscriptions", bounds,
            listOf(firstRow, secondRow).map { it.getUnclippedBoundsInRoot() })
        for (label in listOf("VLESS · TCP · REALITY · JSON", "VLESS · XHTTP · REALITY · JSON",
                "HYSTERIA · HYSTERIA · TLS · JSON")) {
            compose.runOnIdle { active.value = first to firstServer; transport.value = label }
            waitLabel(label)
            waitLabel("VMESS · WS · TLS · JSON")
            assertEquals(bounds, listOf(firstRow, secondRow).map { it.getUnclippedBoundsInRoot() })
        }
        compose.runOnIdle { active.value = null; transport.value = null }
        waitLabel("VLESS · XHTTP · REALITY · JSON")
        waitLabel("VMESS · WS · TLS · JSON")
        assertEquals(bounds, listOf(firstRow, secondRow).map { it.getUnclippedBoundsInRoot() })
        // Global expansion has moved into the existing subscription menu;
        // the list itself must not reserve a standalone toggle row.
        compose.onNodeWithText("Скрыть все").assertDoesNotExist()
        compose.runOnIdle { sharedExpansion.setAllExpanded(listOf(first.id, second.id), false) }
        firstRow.assertDoesNotExist()
        secondRow.assertDoesNotExist()
        compose.runOnIdle { sharedExpansion.setExpanded(second.id, true) }
        secondRow.assertIsDisplayed()
        firstRow.assertDoesNotExist()
        compose.runOnIdle { sharedExpansion.setAllExpanded(listOf(first.id, second.id), true) }
        firstRow.assertIsDisplayed()
        secondRow.assertIsDisplayed()
        val persisted = SubscriptionExpansionStore(context)
        assertTrue(persisted.isExpanded(first.id, false))
        assertTrue(persisted.isExpanded(second.id, false))
    }

    @Test fun changingCountryKeepsBothVisibleSubscriptionRowsInPlace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
        val id = UUID.randomUUID().toString()
        val germany = ServerProfile("de", "Германия", "vless", raw = "vless://id@germany.invalid:443")
        val sweden = ServerProfile("se", "Швеция", "vless", raw = "vless://id@sweden.invalid:443")
        val first = Subscription("$id-de", "Первая", "https://germany.invalid/sub", listOf(germany, sweden))
        val other = ServerProfile("other", "Другой", "vless", raw = "vless://id@other.invalid:443")
        val second = Subscription("$id-other", "Вторая", "https://other.invalid/sub", listOf(other))
        val selected = mutableStateOf(first to germany)
        val status = mutableStateOf("connected")
        val exit = mutableStateOf<ExitNetworkLookup.Info?>(
            ExitNetworkLookup.Info("203.0.113.1", "DE", "Network A", "AS1"))
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(320.dp).fillMaxHeight()) {
                    ServersPage(
                        subscriptions = listOf(first, second), selected = selected.value,
                        pinnedId = null, favorites = emptySet(), latency = emptyMap(),
                        probing = emptySet(), measuring = emptyMap(), refreshing = emptySet(), failed = emptySet(),
                        onRefresh = {}, manage = {}, onAutoProbe = {}, onManualPing = {}, favorite = {},
                        choose = { owner, server ->
                            selected.value = owner to server
                            status.value = "starting"
                            exit.value = null
                        }, openUrl = {},
                        header = {
                            androidx.compose.foundation.layout.Column {
                                PageTitle(Destination.HOME, exit.value,
                                    checkingExit = status.value == "connected" && exit.value == null)
                                ConnectionPage(status.value, 0L, toggle = {}, error = null,
                                    hasSubscriptions = true, embedded = true)
                            }
                        },
                    )
                }
            }
        }
        val firstRow = compose.onNodeWithContentDescription("Выбрать сервер Германия")
        val secondRow = compose.onNodeWithContentDescription("Выбрать сервер Швеция")
        val before = listOf(firstRow, secondRow).map { it.assertIsDisplayed().getUnclippedBoundsInRoot() }
        fun assertRowsStayedInPlace() {
            assertEquals(before, listOf(firstRow, secondRow).map { it.assertIsDisplayed().getUnclippedBoundsInRoot() })
        }
        secondRow.performClick()
        compose.onNodeWithText("Подключение…").assertIsDisplayed()
        assertRowsStayedInPlace()
        compose.runOnIdle { status.value = "degraded" }
        compose.onNodeWithText("Проверка связи…").assertIsDisplayed()
        assertRowsStayedInPlace()
        compose.runOnIdle { status.value = "connected" }
        compose.onNodeWithText("Определение сети…").assertIsDisplayed()
        assertRowsStayedInPlace()
        compose.runOnIdle { exit.value = ExitNetworkLookup.Info("203.0.113.2", "SE", "Network B", "AS2") }
        compose.onNodeWithText("Сеть · Network B").assertIsDisplayed()
        assertRowsStayedInPlace()
    }

    @Test fun pingStaysBesideFavoriteOnNarrowPhoneAndPreservesActions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        assumeTrue(pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) &&
            !pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION))
        val config = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                Configuration.UI_MODE_TYPE_NORMAL
        }
        val server = ServerProfile(
            id = "mobile-fi", name = "Финляндия", scheme = "xray", countryFlag = "🇫🇮",
            raw = """{"outbounds":[{"protocol":"vless","streamSettings":{"network":"xhttp","security":"reality"}}]}""",
        )
        val owner = Subscription(
            id = "ping-layout-${UUID.randomUUID()}", title = "Ping layout",
            source = "https://example.invalid/sub", servers = listOf(server),
        )
        val id = "${owner.id}:${server.id}"
        val latency = mutableStateOf<Map<String, Long>>(mapOf(id to 57L))
        val measuring = mutableStateOf<Map<String, String>>(emptyMap())
        val favorites = mutableStateOf<Set<String>>(emptySet())
        var selectedId: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalConfiguration provides config) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        ServersPage(
                            subscriptions = listOf(owner), selected = owner to server,
                            pinnedId = null, favorites = favorites.value, latency = latency.value,
                            probing = emptySet(), measuring = measuring.value,
                            refreshing = emptySet(), failed = emptySet(),
                            onRefresh = {}, manage = {}, onAutoProbe = {}, onManualPing = {},
                            favorite = { favorites.value = if (it in favorites.value)
                                favorites.value - it else favorites.value + it },
                            choose = { _, profile -> selectedId = profile.id }, openUrl = {},
                        )
                    }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("VLESS · XHTTP · REALITY · JSON", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        fun assertAligned(value: String, starDescription: String) {
            val name = compose.onNodeWithText("Финляндия", useUnmergedTree = true)
                .assertIsDisplayed().getUnclippedBoundsInRoot()
            val protocol = compose.onNodeWithText("VLESS · XHTTP · REALITY · JSON", useUnmergedTree = true)
                .assertIsDisplayed().getUnclippedBoundsInRoot()
            val ping = compose.onNode(
                hasText(value) and hasAnyAncestor(hasContentDescription("Выбрать сервер Финляндия")),
                useUnmergedTree = true,
            ).assertIsDisplayed().getUnclippedBoundsInRoot()
            val star = compose.onNodeWithContentDescription(starDescription, useUnmergedTree = true)
                .assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("Ping must be to the right of both labels", ping.left >= name.right &&
                ping.left >= protocol.right)
            assertTrue("Ping must not overlap the favorite action", ping.right <= star.left)
            assertTrue("Ping and star must share a vertical center",
                abs((ping.top.value + ping.bottom.value) / 2f -
                    (star.top.value + star.bottom.value) / 2f) <= 2f)
        }
        assertAligned("57 мс", "В избранное")
        compose.runOnIdle { measuring.value = mapOf(id to server.raw) }
        assertAligned("…", "В избранное")
        compose.runOnIdle {
            measuring.value = emptyMap()
            latency.value = mapOf(id to 1234L)
        }
        assertAligned("1234 мс", "В избранное")
        compose.runOnIdle { latency.value = emptyMap() }
        assertAligned("—", "В избранное")
        compose.onNodeWithContentDescription("В избранное").performClick()
        assertAligned("—", "Убрать из избранного")
        compose.onNodeWithContentDescription("Выбрать сервер Финляндия").performClick()
        compose.runOnIdle {
            assertEquals(setOf(id), favorites.value)
            assertEquals(server.id, selectedId)
        }
    }
}
