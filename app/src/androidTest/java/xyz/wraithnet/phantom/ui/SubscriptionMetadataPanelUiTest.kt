package xyz.wraithnet.phantom.ui

import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.ui.home.ProviderInfo
import xyz.wraithnet.phantom.ui.home.sizeLabel
import xyz.wraithnet.phantom.ui.theme.PhantomTheme
import xyz.wraithnet.phantom.ui.theme.PhantomThemeMode

@RunWith(AndroidJUnit4::class)
class SubscriptionMetadataPanelUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun compactMetadataKeepsActionsAndDetailsInEveryPalette() {
        val owner = Subscription("metadata-test", "Phantom VPN", "https://example.com/sub",
            emptyList(), uploadBytes = 0L, downloadBytes = 0L, totalBytes = 0L,
            expiresAt = 0L, webPageUrl = "https://example.com/account",
            supportUrl = "https://example.com/support", announcement = "Условия провайдера")
        var theme by mutableStateOf(PhantomThemeMode.LIGHT)
        var opened = ""
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val phone = Configuration(activity.resources.configuration).apply {
                    screenWidthDp = 320
                    smallestScreenWidthDp = 320
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                        Configuration.UI_MODE_TYPE_NORMAL
                }
                activity.setContent {
                    CompositionLocalProvider(LocalConfiguration provides phone) {
                        PhantomTheme(theme) {
                            var details by remember { mutableStateOf(false) }
                            Box(Modifier.widthIn(max = 288.dp)) {
                                ProviderInfo(owner, "Phantom VPN", details,
                                    { details = !details }, { opened = it })
                            }
                        }
                    }
                }
            }
            for (mode in listOf(PhantomThemeMode.LIGHT, PhantomThemeMode.GRAPHITE,
                    PhantomThemeMode.FOREST, PhantomThemeMode.NIGHT)) {
                compose.runOnIdle { theme = mode }
                compose.onNodeWithText("Трафик", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText("0\u00a0Б / ∞", useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText("Бессрочно", useUnmergedTree = true).assertIsDisplayed()
                val trafficBounds = compose.onNodeWithText("0\u00a0Б / ∞", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val expiryBounds = compose.onNodeWithText("Бессрочно", useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                org.junit.Assert.assertTrue("Metadata values must align in $mode",
                    kotlin.math.abs(trafficBounds.bottom - expiryBounds.bottom) <= 2f)
                org.junit.Assert.assertTrue("Metadata capsules must have equal width and height in $mode",
                    kotlin.math.abs(trafficBounds.width - expiryBounds.width) <= 2f &&
                    kotlin.math.abs(trafficBounds.height - expiryBounds.height) <= 2f)
                compose.onNodeWithContentDescription("Кабинет Phantom VPN").performClick()
                compose.runOnIdle { assertEquals("https://example.com/account", opened) }
                compose.onNodeWithContentDescription("Поддержка Phantom VPN").performClick()
                compose.runOnIdle { assertEquals("https://example.com/support", opened) }
                val details = compose.onNodeWithContentDescription("Подробнее о Phantom VPN")
                details.performClick()
                compose.onNodeWithText("Условия провайдера").assertIsDisplayed()
                details.performClick()
                compose.onNodeWithText("Условия провайдера").assertDoesNotExist()
            }
        }
    }

    @Test fun largeTrafficValuesKeepNumbersAndUnitsTogetherOnNarrowPhone() {
        val used = 700L * 1024 * 1024 * 1024
        val total = 800L * 1024 * 1024 * 1024
        val owner = Subscription("large-traffic", "Provider", "https://example.invalid/sub",
            emptyList(), uploadBytes = 0L, downloadBytes = used, totalBytes = total,
            expiresAt = 0L, webPageUrl = "https://example.invalid/account",
            supportUrl = "https://example.invalid/support")
        val quantities = listOf(sizeLabel(used), sizeLabel(total))
        val traffic = quantities.joinToString(" / ")
        assertTrue(quantities.all { it.endsWith("\u00a0ГБ") })
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val phone = Configuration(activity.resources.configuration).apply {
                    screenWidthDp = 320
                    smallestScreenWidthDp = 320
                    fontScale = 1.6f
                    uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or
                        Configuration.UI_MODE_TYPE_NORMAL
                }
                activity.setContent {
                    CompositionLocalProvider(LocalConfiguration provides phone,
                        LocalDensity provides Density(activity.resources.displayMetrics.density, 1.6f)) {
                        PhantomTheme(PhantomThemeMode.FOREST) {
                            // The real 320 dp Home list leaves 16 dp on either side.
                            Box(Modifier.widthIn(max = 288.dp)) {
                                ProviderInfo(owner, owner.title, false, {}, {})
                            }
                        }
                    }
                }
            }
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(traffic, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            captureUiProof(compose, "metadata-320dp-font160.png").recycle()
            val renderedLines = (0 until layout.lineCount).joinToString(" | ") { line ->
                traffic.substring(layout.getLineStart(line), layout.getLineEnd(line, visibleEnd = true))
            }
            assertFalse("Traffic is clipped at 320 dp / font scale 1.6: size=${layout.size}, lines=$renderedLines",
                layout.hasVisualOverflow)
            quantities.forEach { quantity ->
                val start = traffic.indexOf(quantity)
                assertEquals("Number and unit split across lines: $quantity",
                    layout.getLineForOffset(start), layout.getLineForOffset(start + quantity.lastIndex))
            }
            compose.onNodeWithContentDescription("Кабинет Provider").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithContentDescription("Поддержка Provider").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithContentDescription("Подробнее о Provider").assertIsDisplayed().assertIsEnabled()
        }
    }
}
