package xyz.wraithnet.phantom.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.ui.home.HomeScreen

@OptIn(ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class TvRecoveryUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base = instrumentation.targetContext
    private val prefix = "tv-recovery-${System.nanoTime()}-"
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) =
            base.getSharedPreferences(prefix + name, mode)
    }
    private val data = isolated.getSharedPreferences("phantom_data", Context.MODE_PRIVATE)
    private val settings = isolated.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)

    @After fun clearFixture() {
        data.edit().clear().commit()
        settings.edit().clear().commit()
    }

    private fun showHome() {
        compose.setContent {
            val tv = Configuration(LocalConfiguration.current).apply {
                uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_TELEVISION
            }
            val host = checkNotNull(LocalActivityResultRegistryOwner.current)
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalConfiguration provides tv,
                LocalContext provides isolated,
                LocalActivityResultRegistryOwner provides host,
            ) { MaterialTheme { HomeScreen() } }
        }
    }

    @Test fun remoteBackCancelsResetAndKeepsBothDamagedSnapshots() {
        assertTrue(data.edit().putString("subscriptions", "{damaged")
            .putString("subscriptions_previous", "{previous damaged").commit())
        val before = data.all.toMap()
        showHome()
        compose.awaitVisible(hasText("Повторить"))
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithText("Восстановить из резервной копии")
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithText("Начать заново").assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }

        val title = hasText("Начать с пустого списка?")
        compose.awaitVisible(title)
        compose.onNode(hasText("Отмена") and hasAnyAncestor(isDialog())).assertIsEnabled()
        compose.onNode(hasText("Начать заново") and hasAnyAncestor(isDialog())).assertIsEnabled()
        assertEquals(before, data.all)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5_000) { compose.onAllNodes(title).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Начать заново").assertIsDisplayed()
        assertEquals(before, data.all)
    }

    @Test fun remoteCenterPersistsAnotherCountryInTheSameSubscription() {
        val first = ServerProfile("de", "Германия", "vless",
            raw = "vless://00000000-0000-0000-0000-000000000001@de.invalid:443#Germany")
        val second = ServerProfile("pl", "Польша", "vless",
            raw = "vless://00000000-0000-0000-0000-000000000002@pl.invalid:443#Poland")
        val owner = Subscription("tv-owner", "Тест", "https://example.invalid/sub",
            listOf(first, second), selectedServerId = first.id)
        SubscriptionStore(isolated).write(listOf(owner))
        assertTrue(settings.edit().putString("selected_server_id", first.id)
            .putString("selected_subscription_id", owner.id).commit())
        showHome()
        compose.awaitVisible(hasContentDescription("Выбрать сервер Польша"))
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(10_000) { settings.getString("selected_server_id", null) == second.id }
        assertEquals(owner.id, settings.getString("selected_subscription_id", null))
        val saved = SubscriptionStore(isolated).read().single()
        assertEquals(owner.id, saved.id)
        assertEquals(second.id, saved.selectedServerId)
        assertEquals(listOf(first.id, second.id), saved.servers.map { it.id })
    }
}
