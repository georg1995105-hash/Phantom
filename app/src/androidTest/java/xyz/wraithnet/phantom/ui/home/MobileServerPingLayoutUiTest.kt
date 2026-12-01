package xyz.wraithnet.phantom.ui.home

import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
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
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import java.util.UUID
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class MobileServerPingLayoutUiTest {
    @get:Rule val compose = createComposeRule()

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
