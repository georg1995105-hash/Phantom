package xyz.wraithnet.phantom.ui

import android.content.Context
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.inspector.WindowInspector
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.pressBack
import androidx.test.espresso.matcher.RootMatchers.withDecorView
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.sameInstance
import xyz.wraithnet.phantom.MainActivity
import xyz.wraithnet.phantom.data.ServerProfile
import xyz.wraithnet.phantom.data.Subscription
import xyz.wraithnet.phantom.data.SubscriptionStore
import xyz.wraithnet.phantom.ui.home.orderedSubscriptions
import xyz.wraithnet.phantom.ui.home.vpnVerificationLabel

@RunWith(AndroidJUnit4::class)
class UnifiedHomeScrollUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun remoteSubscriptionsComeBeforeAllSingleKeysEvenWhenKeyIsPinned() {
        val remoteA = Subscription("remote-a", "Phantom", "https://vpn.example/sub", emptyList())
        val keyA = Subscription("solo-a", "DE TUIC", "tuic://secret@host.example:443", emptyList())
        val remoteB = Subscription("remote-b", "Backup", "http://vpn2.example/sub", emptyList())
        val keyB = Subscription("solo-b", "PL VLESS", "vless://id@host.example:443", emptyList())
        val result = orderedSubscriptions(listOf(keyA, remoteA, keyB, remoteB), keyA.id)
        assertEquals(listOf(remoteA.id, remoteB.id, keyA.id, keyB.id), result.map { it.id })
    }

    @Test fun selectingAndConnectingNeverReordersSubscriptionsButExplicitPinDoes() {
        val a = Subscription("a", "A", "https://a.example/sub", emptyList())
        val b = Subscription("b", "B", "https://b.example/sub", emptyList())
        val key = Subscription("key", "Key", "vless://test", emptyList())
        val list = listOf(key, a, b)
        // Connection state and selected owner are intentionally NOT sort inputs.
        assertEquals(listOf(a, b, key), orderedSubscriptions(list, null))
        assertEquals(listOf(b, a, key), orderedSubscriptions(list, b.id))
        assertEquals(listOf(a, b, key), orderedSubscriptions(list, key.id))
    }

    @Test fun pendingHttpsVerificationIsNotPresentedAsFailure() {
        assertEquals("Проверка связи…", vpnVerificationLabel(false))
        assertEquals("Связь не подтверждена", vpnVerificationLabel(true))
    }

    @Test fun phoneHasOneScrollingPageWithCompleteIndependentServerGroups() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SubscriptionStore(context)
        val original = store.read()
        val prefs = context.getSharedPreferences("phantom_preferences", Context.MODE_PRIVATE)
        val priorSub = prefs.getString("selected_subscription_id", null)
        val priorServer = prefs.getString("selected_server_id", null)
        val now = System.currentTimeMillis()
        val first = Subscription("unified-one", "Alpha VPN", "https://alpha.example/sub",
            listOf(ServerProfile("one", "Нидерланды тест", "vless",
                raw = "vless://00000000-0000-0000-0000-000000000001@alpha.example:443#Netherlands")),
            updatedAt = now, totalBytes = 0L)
        val second = Subscription("unified-two", "Beta VPN", "https://beta.example/sub",
            listOf(ServerProfile("two", "Германия тест", "hysteria2",
                raw = "hysteria2://test:secret@beta.example:443#Germany")),
            updatedAt = now)
        try {
            store.write(listOf(first, second))
            prefs.edit().putString("selected_subscription_id", first.id)
                .putString("selected_server_id", "one").commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.awaitVisible(hasContentDescription("Вкладка Главная"))
                compose.onAllNodes(hasContentDescription("Вкладка Серверы")).assertCountEquals(0)
                compose.awaitVisible(hasContentDescription("Вкладка Подписка"))
                compose.awaitVisible(hasContentDescription("Вкладка Настройки"))
                compose.onAllNodes(hasContentDescription("Обновить выбранную подписку"))
                    .assertCountEquals(0)
                // No duplicate current-country panel or decorative section heading.
                compose.onAllNodes(hasContentDescription("К серверам")).assertCountEquals(0)
                compose.onAllNodes(hasText("Серверы")).assertCountEquals(0)
                compose.onAllNodes(hasText("Время")).assertCountEquals(0)
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().size == 1
                }
                val wholePage = compose.onNode(hasScrollAction())
                // The selected title also appears in Carbon; the header's
                // refresh action identifies the owner without ambiguity.
                wholePage.performScrollToNode(hasContentDescription("Обновить подписку Alpha VPN"))
                compose.awaitVisible(hasContentDescription("Обновить подписку Alpha VPN"))
                // Each owner retains its own refresh button; no duplicate
                // global refresh lives above the country/server list.
                wholePage.performScrollToNode(
                    hasContentDescription("Обновить подписку Alpha VPN"))
                compose.awaitVisible(hasContentDescription("Обновить подписку Alpha VPN"))
                compose.onAllNodes(hasText("Обновлено", substring = true))[0].assertExists()
                wholePage.performScrollToNode(hasContentDescription("Выбрать сервер Нидерланды тест"))
                compose.awaitVisible(hasContentDescription("Выбрать сервер Нидерланды тест"))
                wholePage.performScrollToNode(hasText("Beta VPN"))
                compose.awaitVisible(hasText("Beta VPN"))
                // The final import/QR actions must be fully above the fixed
                // tab strip, and a real pointer tap must open the import sheet.
                val add = hasContentDescription("Добавить подписку или ключ")
                wholePage.performScrollToNode(add)
                val importButton = compose.awaitVisible(add)
                val navigationTop = compose.onNodeWithContentDescription("Вкладка Главная")
                    .getUnclippedBoundsInRoot().top
                assertTrue("Bottom navigation covers the final import action",
                    importButton.getUnclippedBoundsInRoot().bottom <= navigationTop)
                val qrAction = hasContentDescription("Сканировать QR-код подписки")
                val cameraAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
                    requireNotNull(context.getSystemService(CameraManager::class.java)).cameraIdList.isNotEmpty()
                if (cameraAvailable) {
                    compose.onAllNodes(qrAction).assertCountEquals(1)
                    val qr = compose.onNode(qrAction).assertIsDisplayed().assertIsEnabled()
                    assertTrue("Bottom navigation covers QR",
                        qr.getUnclippedBoundsInRoot().bottom <= navigationTop)
                } else {
                    compose.onAllNodes(qrAction).assertCountEquals(0)
                }
                importButton.performTouchInput { click() }
                compose.awaitVisible(hasText("Добавить конфигурацию"))
                fun importDecor(): View? =
                    (compose.onAllNodesWithText("Добавить конфигурацию").fetchSemanticsNodes()
                        .singleOrNull()?.root as? ViewRootForTest)?.view?.rootView
                var focusedDecor: View? = null
                var proofPhase = "focus"
                try {
                    recordImportWindowProof(scenario, "before-back", importDecor())
                    // Read the current title's owner on every poll: Espresso
                    // otherwise retains its initially picked root while waiting.
                    // Do not request focus, retry BACK, or accept another window.
                    compose.waitUntil(5_000) {
                        val decor = importDecor()
                        var ready = false
                        InstrumentationRegistry.getInstrumentation().runOnMainSync {
                            ready = decor != null && decor.isAttachedToWindow &&
                                decor.hasWindowFocus() && !decor.isLayoutRequested
                        }
                        if (ready) focusedDecor = decor
                        ready
                    }
                    proofPhase = "back"
                    onView(isRoot()).inRoot(withDecorView(sameInstance(requireNotNull(focusedDecor))))
                        .check { view, error ->
                            if (error != null) throw error
                            assertTrue("Import dialog must own window focus before BACK",
                                requireNotNull(view).hasWindowFocus())
                            Log.i("PhantomUiProof", "Import dialog focused; sending one system BACK; " +
                                "decor=${System.identityHashCode(view)}")
                        }.perform(pressBack())
                    compose.waitUntil(5_000) {
                        compose.onAllNodesWithText("Добавить конфигурацию").fetchSemanticsNodes().isEmpty()
                    }
                } catch (failure: Throwable) {
                    runCatching {
                        recordImportWindowProof(scenario, "$proofPhase-failure", importDecor() ?: focusedDecor)
                    }.onFailure { Log.e("PhantomUiProof", "Could not capture import failure", it) }
                    throw failure
                }
                compose.onAllNodes(hasScrollAction()).assertCountEquals(1)
                compose.awaitVisible(hasContentDescription("Вкладка Подписка"))
                    .performClick()
                compose.awaitVisible(hasText("Ваш доступ"))
                compose.onNode(hasText("Купить подписку Phantom")).assertExists()
                compose.onNode(hasText("Персональный")).assertDoesNotExist()
                compose.awaitVisible(hasContentDescription("Вкладка Главная"))
                    .performClick()
                compose.onAllNodes(hasScrollAction()).assertCountEquals(1)
                wholePage.performScrollToNode(hasContentDescription("Обновить подписку Alpha VPN"))
                compose.awaitVisible(hasContentDescription("Обновить подписку Alpha VPN"))
            }
        } finally {
            store.write(original)
            prefs.edit().putString("selected_subscription_id", priorSub)
                .putString("selected_server_id", priorServer).commit()
            assertEquals(original.size, store.read().size)
        }
    }

    private fun recordImportWindowProof(scenario: ActivityScenario<MainActivity>, phase: String,
        titleDecor: View?) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val tag = "PhantomUiProof"
        Log.i(tag, "$phase titleDecor=${titleDecor?.let(System::identityHashCode)} " +
            "scenario=${scenario.state}")
        scenario.onActivity { activity ->
            Log.i(tag, "$phase activity=${System.identityHashCode(activity)} " +
                "decor=${System.identityHashCode(activity.window.decorView)} " +
                "windowFocus=${activity.hasWindowFocus()} finishing=${activity.isFinishing} " +
                "destroyed=${activity.isDestroyed}")
            val roots = if (Build.VERSION.SDK_INT >= 29) WindowInspector.getGlobalWindowViews()
                else listOfNotNull(activity.window.decorView, titleDecor).distinct()
            roots.forEach { view ->
                Log.i(tag, "$phase root=${System.identityHashCode(view)} titleOwner=${view === titleDecor} " +
                    "attached=${view.isAttachedToWindow} windowFocus=${view.hasWindowFocus()} " +
                    "focus=${view.hasFocus()} layout=${view.isLayoutRequested} visibility=${view.visibility} " +
                    "size=${view.width}x${view.height} windowToken=${view.windowToken} " +
                    "applicationToken=${view.applicationWindowToken} params=${view.layoutParams}")
            }
        }
        val automation = instrumentation.uiAutomation
        for (command in listOf("dumpsys window displays", "dumpsys activity activities", "dumpsys power")) {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
                .bufferedReader().useLines { lines ->
                    lines.filter { line ->
                        listOf("mCurrentFocus", "mFocusedApp", "mFocusedWindow", "mResumedActivity",
                            "topResumedActivity", "mWakefulness", "mInteractive", "mScreenOn")
                            .any { line.contains(it) }
                    }.forEach { Log.i(tag, "$phase $command: $it") }
                }
        }
        val image = requireNotNull(automation.takeScreenshot()) { "No import window screenshot" }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = instrumentation.targetContext.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "unified-import-$phase.png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PhantomThemeProof")
                }
                val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
                requireNotNull(resolver.openOutputStream(uri)).use {
                    assertTrue("Could not save import window screenshot", image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        } finally {
            image.recycle()
        }
    }
}
