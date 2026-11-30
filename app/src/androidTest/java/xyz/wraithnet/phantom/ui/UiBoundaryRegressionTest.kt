package xyz.wraithnet.phantom.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.ui.home.ConnectionPage
import xyz.wraithnet.phantom.ui.home.HomeScreen
import xyz.wraithnet.phantom.ui.home.ServersPage

@RunWith(AndroidJUnit4::class)
class UiBoundaryRegressionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun startingVpnStillHasAnOperableCancelControl() {
        var stops = 0
        compose.setContent {
            MaterialTheme { ConnectionPage("starting", 0L, { stops++ }, null, true, embedded = true) }
        }
        compose.onNodeWithContentDescription("Отменить подключение").assertIsEnabled().performClick()
        assertEquals(1, stops)
    }

    @Test fun longServerTokenStaysOnOneLineAndFullNameIsAvailableInDetails() {
        val server = ServerProfile("long", "Germany-TUIC-v5", "vless",
            raw = "vless://00000000-0000-0000-0000-000000000001@example.invalid:443#Germany-TUIC-v5")
        val owner = Subscription("long-owner", "Provider", "https://example.invalid/sub", listOf(server))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                MaterialTheme { Box(Modifier.width(320.dp)) {
                    ServersPage(listOf(owner), owner to server, null, emptySet(), mapOf("long-owner:long" to 123L),
                        emptySet(), emptyMap(), emptySet(), emptySet(), {}, {}, {}, {}, {}, { _, _ -> }, {})
                } }
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Germany-TUIC-v5", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        assertEquals(1, results.single().lineCount)
        for (action in listOf("Обновить подписку Provider", "Проверить пинг Provider",
                "Управление подпиской Provider", "В избранное")) {
            compose.onNodeWithContentDescription(action).assertIsDisplayed().assertIsEnabled()
        }
        compose.onNodeWithContentDescription("Выбрать сервер Germany-TUIC-v5")
            .performTouchInput { longClick() }
        compose.onAllNodesWithText("Germany-TUIC-v5", substring = true).onLast().assertIsDisplayed()
    }

    @Test fun corruptLocalCopiesDoNotHideExternalBackupRecovery() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("ui-recovery-$name", mode)
        }
        val prefs = isolated.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().putString("subscriptions", "{damaged")
            .putString("subscriptions_previous", "{also damaged").commit())
        try {
            compose.setContent {
                // Isolate storage without replacing the real host required by
                // the document picker used for external backup recovery.
                val activityResults = checkNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(LocalContext provides isolated,
                    LocalActivityResultRegistryOwner provides activityResults) { MaterialTheme { HomeScreen() } }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Восстановить из резервной копии").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Восстановить из резервной копии").performClick()
            compose.onNodeWithText("Восстановить из файла").assertExists()
            // Merely opening recovery must not erase damaged ciphertext or reset keys.
            assertEquals("{damaged", prefs.getString("subscriptions", null))
            assertEquals("{also damaged", prefs.getString("subscriptions_previous", null))
        } finally { prefs.edit().clear().commit() }
    }
}
