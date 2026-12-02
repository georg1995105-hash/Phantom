package xyz.wraithnet.phantom.ui

import android.content.ContentValues
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.LocalContentColor
import xyz.wraithnet.phantom.ui.theme.phantomPageTop
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.ui.home.*
import xyz.wraithnet.phantom.ui.settings.ThemeGalleryScreen
import xyz.wraithnet.phantom.ui.theme.PhantomTheme
import xyz.wraithnet.phantom.ui.theme.PhantomThemeMode
import xyz.wraithnet.phantom.ui.theme.phantomPageBrush

@RunWith(AndroidJUnit4::class)
class ThemeScreenProofUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun narrowLargeFontKeepsNavigationWholeAndFinalActionsReachable() {
        val servers = (1..12).map { index ->
            ServerProfile("narrow-$index", "Germany-TUIC-v5 · $index", "tuic",
                raw = "tuic://00000000-0000-0000-0000-000000000001:fixture@test.example:443")
        }
        val owner = Subscription("narrow-proof", "Тестовая подписка", "https://example.com/narrow", servers)
        var tab by mutableStateOf(Destination.HOME)
        var testFontScale by mutableFloatStateOf(1.6f)
        var importClicks = 0
        var qrClicks = 0
        lateinit var listState: LazyListState
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    val configuration = Configuration(activity.resources.configuration).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_NORMAL
                        screenWidthDp = 320
                        smallestScreenWidthDp = 320
                        fontScale = testFontScale
                    }
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalConfiguration provides configuration,
                        LocalDensity provides Density(density.density, testFontScale)) {
                        PhantomTheme(PhantomThemeMode.FOREST) {
                            listState = rememberLazyListState()
                            Scaffold(modifier = Modifier.requiredWidth(320.dp).height(600.dp).testTag("narrow-proof"),
                                bottomBar = { TabBar(tab) { tab = it } }) { padding ->
                                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                                    ServersPage(subscriptions = listOf(owner), selected = owner to servers.first(),
                                        pinnedId = null, favorites = emptySet(), latency = emptyMap(),
                                        probing = emptySet(), measuring = emptyMap(), refreshing = emptySet(),
                                        failed = emptySet(), onRefresh = {}, manage = {}, onAutoProbe = {},
                                        onManualPing = {}, favorite = {}, choose = { _, _ -> }, openUrl = {},
                                        listState = listState,
                                        footer = {
                                            ConnectionImportActions(onOpenImport = { importClicks++ },
                                                onScanQr = { qrClicks++ }, hasSubscriptions = true, importing = false)
                                        })
                                }
                            }
                        }
                    }
                }
            }
            val titles = listOf("Главная", "Подписка", "Настройки")
            fun textLayout(title: String): TextLayoutResult {
                val results = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(title, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
                return results.single()
            }
            val originalBounds = titles.associateWith {
                compose.onNodeWithContentDescription("Вкладка $it").getUnclippedBoundsInRoot()
            }
            for (selected in titles) {
                compose.onNodeWithContentDescription("Вкладка $selected").performClick().assertIsSelected()
                titles.forEach { title ->
                    val layout = textLayout(title)
                    assertEquals("Navigation must not split $title at 320 dp / font 1.6", 1, layout.lineCount)
                    // Compose 1.7's String Text semantics rebuilds a paragraph
                    // at the parent's maxWidth, but retains the narrower real
                    // node size. Compare the actual line extent, not that
                    // synthetic paragraph width (hasVisualOverflow).
                    val lineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
                    val clips = layout.didOverflowHeight || lineWidth > layout.size.width ||
                        layout.isLineEllipsized(0) || layout.getLineStart(0) != 0 ||
                        layout.getLineEnd(0, visibleEnd = true) != title.length
                    if (clips) {
                        captureUiProof(compose, "phone-320dp-font160-overflow.png",
                            compose.onNodeWithTag("narrow-proof")).recycle()
                    }
                    assertFalse("Navigation clips $title vertically", layout.didOverflowHeight)
                    assertTrue("Navigation clips $title: line=$lineWidth, node=${layout.size.width}",
                        lineWidth <= layout.size.width)
                    assertFalse("Navigation ellipsizes $title at 320 dp / font 1.6", layout.isLineEllipsized(0))
                    assertEquals("Navigation loses the beginning of $title", 0, layout.getLineStart(0))
                    assertEquals("Navigation loses the end of $title", title.length,
                        layout.getLineEnd(0, visibleEnd = true))
                    assertEquals("Selection changed tab geometry", originalBounds[title],
                        compose.onNodeWithContentDescription("Вкладка $title").getUnclippedBoundsInRoot())
                }
            }
            val page = compose.onNode(hasScrollAction())
            page.performScrollToNode(hasContentDescription("Добавить подписку или ключ"))
            page.performTouchInput { swipeUp() }
            compose.runOnIdle { assertFalse("The test must reach the real list end", listState.canScrollForward) }
            val navigationTop = compose.onNodeWithContentDescription("Вкладка Главная")
                .getUnclippedBoundsInRoot().top
            for (description in listOf("Добавить подписку или ключ", "Сканировать QR-код подписки")) {
                val action = compose.onNodeWithContentDescription(description).assertIsDisplayed().assertIsEnabled()
                val bounds = action.getUnclippedBoundsInRoot()
                assertTrue("Navigation covers the final action $description", bounds.bottom <= navigationTop)
                action.performTouchInput { click() }
            }
            compose.runOnIdle { assertEquals(1, importClicks); assertEquals(1, qrClicks) }
            captureUiProof(compose, "phone-320dp-font160-final-actions-complete.png",
                compose.onNodeWithTag("narrow-proof")).recycle()
            // At an extreme scale the total title width cannot fit. Keep one
            // bounded line and full text/role semantics, never an orphan letter.
            compose.runOnIdle { testFontScale = 3.2f }
            var boundedFallbackObserved = false
            titles.forEach { title ->
                val layout = textLayout(title)
                assertEquals(1, layout.lineCount)
                boundedFallbackObserved = boundedFallbackObserved || layout.isLineEllipsized(0)
                compose.onNodeWithContentDescription("Вкладка $title").assertIsEnabled()
                    .performClick().assertIsSelected()
            }
            assertTrue("Extreme font scale did not exercise the bounded one-line fallback", boundedFallbackObserved)
        }
    }

    // Synthetic profiles only. Actual production Compose components, no VPN
    // connection, provider requests, real subscription URLs or user data.
    @Test fun capturePhoneAndWideLayoutInEveryTheme() {
        val servers = listOf("Нидерланды", "Германия", "Финляндия", "Польша").mapIndexed { i, name ->
            ServerProfile("proof-$i", name, "vless",
                raw = "vless://00000000-0000-0000-0000-000000000001@test.example:443?type=xhttp&security=reality#$name")
        }
        val now = System.currentTimeMillis()
        val first = Subscription("theme-proof-first", "Тестовая подписка", "https://example.com/first", servers,
            updatedAt = now, downloadBytes = 2200000000000L, totalBytes = 0L,
            expiresAt = now / 1000 + 365 * 86400L,
            webPageUrl = "https://example.com/account", supportUrl = "https://example.com/support")
        val second = first.copy(id = "theme-proof-second", title = "Бессрочная подписка",
            source = "https://example.com/second", expiresAt = 0L)
        val selected = first to servers[2]
        val owners = listOf(first, second)
        val latency = servers.associate { "${first.id}:${it.id}" to 60L }
        var theme by mutableStateOf(PhantomThemeMode.LIGHT)
        var wide by mutableStateOf(false)
        var tab by mutableStateOf(Destination.HOME)
        var connected by mutableStateOf(true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    val configuration = Configuration(activity.resources.configuration).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_NORMAL
                        screenWidthDp = if (wide) 800 else 360
                        smallestScreenWidthDp = if (wide) 800 else 360
                    }
                    CompositionLocalProvider(LocalConfiguration provides configuration) {
                        PhantomTheme(theme) {
                            val colors = MaterialTheme.colorScheme
                            Scaffold(containerColor = colors.phantomPageTop(),
                                bottomBar = { TabBar(tab) { tab = it } }) { padding ->
                                check(LocalContentColor.current == colors.onBackground) { "Неверный наследуемый цвет текста страницы" }
                                Box(Modifier.fillMaxSize().padding(padding).background(colors.phantomPageBrush())) {
                                    if (wide) {
                                        WideHomeDashboard(status = if (connected) "connected" else "disconnected", selected = selected,
                                            download = 0L, upload = 0L, seconds = 175L,
                                            subscriptions = owners, pinnedId = null,
                                            favorites = emptySet(), latency = latency, measuring = emptyMap(),
                                            refreshing = emptySet(), probing = emptySet(), failed = emptySet(),
                                            importing = false, focusEpoch = 0, modalVisible = false,
                                            onToggle = {}, onSelect = { _, _ -> }, onRefresh = {},
                                            onManage = {}, onProbe = {}, onManualPing = {}, onFavorite = {},
                                            onImport = {}, onPairQr = null, onScanQr = null,
                                            onShowError = null, onOpenUrl = {})
                                    } else {
                                        ServersPage(subscriptions = owners, selected = selected, pinnedId = null,
                                            favorites = emptySet(), latency = latency, probing = emptySet(),
                                            measuring = emptyMap(), refreshing = emptySet(), failed = emptySet(),
                                            onRefresh = {}, manage = {}, onAutoProbe = {}, onManualPing = {},
                                            favorite = {}, choose = { _, _ -> }, openUrl = {},
                                            header = {
                                                PageTitle(Destination.HOME)
                                                ConnectionPage(status = if (connected) "connected" else "disconnected", seconds = 175L,
                                                    toggle = {}, error = null, hasSubscriptions = true, embedded = true)
                                            })
                                    }
                                }
                            }
                        }
                    }
                }
            }
            for (isWide in listOf(false, true)) {
                for (mode in listOf(PhantomThemeMode.LIGHT, PhantomThemeMode.GRAPHITE,
                        PhantomThemeMode.NIGHT, PhantomThemeMode.FOREST)) {
                    compose.runOnIdle { theme = mode; wide = isWide; connected = true; tab = Destination.HOME }
                    compose.onNodeWithContentDescription("Вкладка Главная").assertIsDisplayed().assertIsSelected()
                    for (name in listOf("Подписка", "Настройки", "Главная")) {
                        compose.onNodeWithContentDescription("Вкладка $name").performClick().assertIsSelected()
                    }
                    // The wide Carbon repeats the real subscription title above its list card.
                    compose.onAllNodesWithText("Тестовая подписка").assertCountEquals(if (isWide) 2 else 1)
                    val prefix = "${if (isWide) "wide-layout" else "phone"}-${mode.name.lowercase()}"
                    compose.onNodeWithText("Подключено", useUnmergedTree = true).assertIsDisplayed()
                    val on = captureUiProof(compose, "$prefix-on.png")
                    try {
                        compose.runOnIdle { connected = false }
                        compose.onNodeWithText("Отключено", useUnmergedTree = true).assertIsDisplayed()
                        compose.onNodeWithText("00:02:55", useUnmergedTree = true).assertDoesNotExist()
                        val off = captureUiProof(compose, "$prefix-off.png")
                        try {
                            assertFalse("Connected and disconnected renders must differ: $prefix", on.sameAs(off))
                        } finally {
                            off.recycle()
                        }
                    } finally {
                        on.recycle()
                    }
                }
            }
        }
    }

    @Test fun galleryHasExactlyFiveDistinctChoicesWithIndependentPreviewFrames() {
        val choices = listOf(PhantomThemeMode.AUTO, PhantomThemeMode.LIGHT, PhantomThemeMode.GRAPHITE,
            PhantomThemeMode.NIGHT, PhantomThemeMode.FOREST)
        assertEquals(choices.size, choices.map { it.title }.distinct().size)
        var selected by mutableStateOf(PhantomThemeMode.AUTO)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    PhantomTheme(selected) { ThemeGalleryScreen(selected, { selected = it }, {}) }
                }
            }
            val gallery = compose.onNode(hasScrollAction())
            choices.forEachIndexed { index, mode ->
                gallery.performScrollToIndex(index + 1) // Index zero is explanatory text.
                compose.onAllNodesWithText(mode.title, useUnmergedTree = true).assertCountEquals(1)
                val card = compose.onNode(hasText(mode.title) and hasClickAction())
                card.assertIsDisplayed().performClick()
                compose.runOnIdle { assertEquals(mode, selected) }
                // Each frame is a fresh render of one real card. No stitched
                // long screenshot can duplicate a title or mismatch its preview.
                captureUiProof(compose, "theme-choice-${mode.name.lowercase()}.png", card).recycle()
            }
            // LazyColumn's CollectionInfo has an unknown row count; its public
            // index action still verifies that no sixth/duplicate choice exists.
            gallery.performSemanticsAction(SemanticsActions.ScrollToIndex) { action ->
                assertThrows(IllegalArgumentException::class.java) { action(choices.size + 1) }
            }
        }
    }

}

@OptIn(ExperimentalTestApi::class)
internal fun captureUiProof(compose: ComposeTestRule, name: String,
    node: SemanticsNodeInteraction = compose.onRoot()): Bitmap {
    // CI uses API 35. MediaStore keeps these synthetic screenshots after the
    // test APK is uninstalled; the emulator runner pulls them before exit.
    compose.waitForIdle()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    // Capture the synchronized Compose root, not a possibly stale compositor buffer.
    val bitmap = node.captureToImage().asAndroidBitmap()
    if (Build.VERSION.SDK_INT < 29) return bitmap
    val resolver = instrumentation.targetContext.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PhantomThemeProof")
    }
    val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
    try {
        requireNotNull(resolver.openOutputStream(uri)).use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    } catch (failure: Throwable) {
        bitmap.recycle()
        throw failure
    }
    return bitmap
}
