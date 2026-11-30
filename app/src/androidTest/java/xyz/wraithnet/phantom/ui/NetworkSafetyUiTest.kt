package xyz.wraithnet.phantom.ui

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.data.LanRouting

@RunWith(AndroidJUnit4::class)
class NetworkSafetyUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun lanPreferencePersistsAndKillSwitchOpensAndroidSettings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val key = LanRouting.PREF_KEY
        val hadValue = prefs.contains(key)
        val before = prefs.getBoolean(key, false)
        try {
            assertTrue(prefs.edit().remove(key).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.awaitVisible(hasContentDescription("Вкладка Настройки")).performClick()
                compose.awaitVisible(hasText("Подключение") and hasClickAction()).performClick()
                val lan = hasText("Разрешить LAN подключения") and isToggleable()
                compose.onNode(lan).performScrollTo().assertIsOff().performClick()
                compose.waitUntil(10_000) { prefs.getBoolean(key, false) }
                compose.onNode(lan).assertIsOn()
                compose.awaitVisible(hasContentDescription("Вкладка Главная")).performClick()
                compose.awaitVisible(hasContentDescription("Вкладка Настройки")).performClick()
                if (compose.onAllNodes(lan).fetchSemanticsNodes().isEmpty()) {
                    compose.awaitVisible(hasText("Подключение") and hasClickAction()).performClick()
                }
                compose.onNode(lan).performScrollTo().assertIsOn().performClick()
                compose.waitUntil(10_000) { prefs.contains(key) && !prefs.getBoolean(key, true) }
                compose.onNode(lan).assertIsOff()
                val kill = hasText("Kill Switch") and hasClickAction()
                compose.onNode(kill).performScrollTo().assertIsDisplayed().performClick()
                try {
                    compose.waitUntil(10_000) {
                        instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() ==
                            "com.android.settings"
                    }
                } finally {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(
                        instrumentation.uiAutomation.executeShellCommand("input keyevent BACK")
                    ).use { it.readBytes() }
                }
            }
        } finally {
            val edit = prefs.edit()
            if (hadValue) edit.putBoolean(key, before) else edit.remove(key)
            assertTrue(edit.commit())
        }
    }
}
