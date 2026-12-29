package xyz.wraithnet.phantom.aaa

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import xyz.wraithnet.phantom.ui.home.hasQrCamera
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.ui.awaitVisible
import xyz.wraithnet.phantom.data.SubscriptionStore

@RunWith(AndroidJUnit4::class)
// Keep this UI-only test ahead of memory-intensive JNI tests when AndroidJUnitRunner
// discovers tests in class-name order. Shared emulator system launcher ANR after JNI
// stress can otherwise prevent ActivityScenario teardown despite passing UI checks.
class AQuickSubscriptionUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun homeUnifiedImportAddsClipboardLinkAndRejectsDuplicate() {
        val store = SubscriptionStore(context)
        val previous = store.read()
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val previousSelectedSub = prefs.getString("selected_subscription_id", null)
        val previousSelectedServer = prefs.getString("selected_server_id", null)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val oldClip = clipboard.primaryClip
        val link = "vless://00000000-0000-0000-0000-000000000001@vpn.example.org:443?type=xhttp&security=reality#First"
        try {
            store.write(emptyList())
            prefs.edit().remove("selected_subscription_id").remove("selected_server_id").commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val entry = hasContentDescription("Добавить подписку или ключ") and isEnabled()
                compose.awaitVisible(hasContentDescription("Вкладка Главная"))
                compose.onNode(hasScrollAction()).performScrollToNode(entry)
                compose.awaitVisible(entry)
                if (hasQrCamera(context)) {
                    compose.awaitVisible(hasContentDescription("Сканировать QR-код подписки"))
                } else {
                    compose.onNode(hasContentDescription("Сканировать QR-код подписки"))
                        .assertDoesNotExist()
                }
                // MainActivity must own focus before opening the import sheet.
                try {
                    compose.waitUntil(10_000) {
                        var focused = false
                        scenario.onActivity { focused = it.hasWindowFocus() }
                        focused
                    }
                } catch (error: ComposeTimeoutException) {
                    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                    val window = ParcelFileDescriptor.AutoCloseInputStream(
                        automation.executeShellCommand("dumpsys window displays")
                    ).bufferedReader().useLines { lines ->
                        lines.filter {
                            it.contains("mCurrentFocus") || it.contains("mFocusedApp") || it.contains("mScreenOn")
                        }.joinToString("\n")
                    }
                    // ActivityScenario can keep a reference to a launched
                    // Activity whose hasWindowFocus() is stale, even though
                    // WindowManager confirms the real Phantom MainActivity
                    // is focused. Accept only that exact foreground window,
                    // not an arbitrary visible application.
                    val phantomIsForeground = window.lineSequence().any {
                        it.contains("mCurrentFocus=Window{") &&
                            it.contains("${context.packageName}/${MainActivity::class.java.name}")
                    }
                    if (!phantomIsForeground) {
                        // Recover only a VERIFIED system launcher ANR. Never
                        // suppress Phantom ANRs or bypass the import assertions.
                        val launcherAnr = window.lineSequence().any {
                            it.contains("mCurrentFocus=") &&
                                it.contains("Application Not Responding: com.android.launcher3")
                        }
                        val root = automation.rootInActiveWindow
                        val knownTitle = root?.findAccessibilityNodeInfosByText("Quickstep isn't responding")
                            ?.isNotEmpty() == true
                        val close = root?.findAccessibilityNodeInfosByText("Close app")?.firstOrNull()
                        if (!launcherAnr || !knownTitle ||
                            close?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true
                        ) {
                            throw AssertionError("Android did not focus the clipboard test window:\n$window", error)
                        }
                        // Force-stop ONLY the stuck launcher process on the
                        // disposable CI emulator, then assert Phantom returns.
                        ParcelFileDescriptor.AutoCloseInputStream(
                            automation.executeShellCommand("am force-stop com.android.launcher3")
                        ).use { it.readBytes() }
                        context.startActivity(Intent(context, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        })
                        try {
                            compose.waitUntil(20_000) {
                                var focused = false
                                scenario.onActivity { focused = it.hasWindowFocus() }
                                focused
                            }
                        } catch (retry: ComposeTimeoutException) {
                            val currentWindow = ParcelFileDescriptor.AutoCloseInputStream(
                                automation.executeShellCommand("dumpsys window displays")
                            ).bufferedReader().useLines { lines ->
                                lines.filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }
                                    .joinToString("\n")
                            }
                            throw AssertionError("System Quickstep ANR was dismissed, but Phantom still " +
                                "did not regain window focus:\n$currentWindow", retry)
                        }
                    }
                }
                scenario.onActivity {
                    val clip = ClipData.newPlainText("Phantom test", link)
                    // The emulator copies on behalf of an external source without showing
                    // the floating SystemUI preview over the app under test.
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY", true)
                    }
                    clipboard.setPrimaryClip(clip)
                    assertEquals(link, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                }
                // Seed the real clipboard while MainActivity owns the window.
                // A Material3 ModalBottomSheet owns a separate focusable window;
                // requiring MainActivity.hasWindowFocus() after opening it is invalid.
                compose.awaitVisible(entry).performTouchInput { click() }
                compose.awaitVisible(hasText("Добавить конфигурацию"))
                compose.awaitVisible(hasText("Ссылка подписки"))
                compose.awaitVisible(hasText("Ручной ввод"))
                compose.awaitVisible(hasText("Из буфера обмена")).performTouchInput { click() }
                try {
                    compose.awaitVisible(hasText("Подписка добавлена"))
                } catch (failure: Throwable) {
                    // Evidence only after the unchanged 10-second assertion failed.
                    val candidates = listOf("Из буфера обмена", "Ссылка подписки", "Вставьте ссылку подписки",
                        "Добавить конфигурацию", "Подписка добавлена", "Эта подписка уже добавлена",
                        "Нет поддерживаемых серверов", "Не найдено ни одного поддерживаемого сервера",
                        "Не удалось добавить подписку", "Неверная ссылка добавления подписки", "Ручной ввод")
                    val states = candidates.mapIndexedNotNull { i, label ->
                        if (compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()) i else null
                    }
                    val saved = store.read()
                    val parse = runCatching { xyz.wraithnet.phantom.data.SubscriptionParser.parse(link).servers.size }
                    android.util.Log.e("PhantomFirstImport", "uiMarkers=$states savedCount=${saved.size} exactSaved=${saved.any { it.source == link }} expectedParsed=${parse.getOrNull()} parseError=${parse.exceptionOrNull()?.javaClass?.simpleName}")
                    scenario.onActivity { activity ->
                        android.util.Log.e("PhantomFirstImport", "focused=${activity.hasWindowFocus()} clipMatches=${clipboard.primaryClip?.getItemAt(0)?.text?.toString() == link}")
                    }
                    val flags = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Text)).fetchSemanticsNodes().flatMap { it.config[androidx.compose.ui.semantics.SemanticsProperties.Text] }.map { it.text }.filter { text ->
                        text.length <= 120 && text.all { it.isLetter() || it.isWhitespace() || it in ".,:!?()—-" } && text.any { it in 'А'..'я' }
                    }.takeLast(25)
                    android.util.Log.e("PhantomFirstImport", "syntheticErrorLabels=$flags")
                    throw failure
                }
                assertEquals(1, store.read().size)
                assertEquals("First", store.read().single().servers.single().name)

                // Observe the failing second import without retries, extra sleeps,
                // clipboard reseeding or a longer deadline. Report only fixture
                // identity and known UI markers, never clipboard/subscription text.
                val duplicate = hasText("Эта подписка уже добавлена")
                val markers = listOf(
                    "entry" to entry,
                    "menu" to hasText("Добавить конфигурацию"),
                    "clipboardRow" to hasText("Из буфера обмена"),
                    "firstSuccess" to hasText("Подписка добавлена"),
                    "urlFallback" to hasText("Вставьте URL подписки любого совместимого сервиса."),
                    "duplicate" to duplicate,
                    "invalidLink" to hasText("Неверная ссылка добавления подписки"),
                    "busy" to hasText("Добавление…")
                )
                val tracked = markers.map { it.second }.reduce { left, right -> left or right }
                val tag = "PhantomNativeSmoke"
                android.util.Log.i(tag, "Clipboard repeat: first saved; sourceMatches=" +
                    (store.read().single().source.trim() == link))
                try {
                    compose.awaitVisible(entry).performTouchInput { click() }
                    android.util.Log.i(tag, "Clipboard repeat: second entry touched")
                    compose.awaitVisible(hasText("Из буфера обмена")).performTouchInput { click() }
                    android.util.Log.i(tag, "Clipboard repeat: second clipboard row touched")
                    var previousState: String? = null
                    // Same 10 s / exactly one matching node / displayed assertion
                    // as awaitVisible. Observe alternate outcomes during that wait.
                    compose.waitUntil(10_000) {
                        val nodes = compose.onAllNodes(tracked).fetchSemanticsNodes()
                        val state = markers.joinToString(" ") { (label, matcher) ->
                            val found = nodes.filter { matcher.matches(it) }
                            "$label=${found.size}"
                        }
                        if (state != previousState) {
                            android.util.Log.i(tag, "Clipboard repeat: $state")
                            previousState = state
                        }
                        nodes.count { duplicate.matches(it) } == 1
                    }
                    compose.onNode(duplicate).assertIsDisplayed()
                    assertEquals(1, store.read().size)
                } catch (failure: Throwable) {
                    // Collect after the original assertion fails; do not turn a
                    // diagnostic success into a test pass.
                    runCatching {
                        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                        val windows = ParcelFileDescriptor.AutoCloseInputStream(
                            automation.executeShellCommand("dumpsys window displays")
                        ).bufferedReader().useLines { lines ->
                            lines.filter {
                                it.contains("mCurrentFocus") || it.contains("mFocusedApp")
                            }.joinToString("\n")
                        }
                        android.util.Log.e(tag, "Clipboard repeat: window owner:\n$windows")
                    }.onFailure {
                        android.util.Log.e(tag, "Clipboard repeat: window diagnostic failed: ${it.javaClass.simpleName}")
                    }
                    runCatching {
                        scenario.onActivity { activity ->
                            val clip = clipboard.primaryClip
                            android.util.Log.e(tag, "Clipboard repeat: activityFocused=${activity.hasWindowFocus()}, " +
                                "clipPresent=${clip != null}, " +
                                "clipMatches=${clip?.getItemAt(0)?.text?.toString() == link}")
                        }
                        val saved = store.read()
                        android.util.Log.e(tag, "Clipboard repeat: savedCount=${saved.size}, " +
                            "sourceMatches=${saved.any { it.source.trim() == link }}")
                    }.onFailure {
                        android.util.Log.e(tag, "Clipboard repeat: state diagnostic failed: ${it.javaClass.simpleName}")
                    }
                    throw failure
                }
                // Explicit finish avoids ActivityScenario's synthetic DESTROYED transition
                // while a launcher transition may leave an otherwise healthy Activity
                // in PAUSED. Still require real Android onDestroy before passing.
                scenario.onActivity { it.finish() }
                compose.waitUntil(20_000) {
                    scenario.state == Lifecycle.State.DESTROYED
                }
                assertEquals(Lifecycle.State.DESTROYED, scenario.state)
            }
        } finally {
            store.write(previous)
            prefs.edit().putString("selected_subscription_id", previousSelectedSub)
                .putString("selected_server_id", previousSelectedServer).commit()
            if (oldClip != null) clipboard.setPrimaryClip(oldClip) else clipboard.clearPrimaryClip()
        }
    }
}
