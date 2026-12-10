package xyz.wraithnet.phantom.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import xyz.wraithnet.phantom.data.PurchaseClient
import xyz.wraithnet.phantom.data.RenewalUnavailable
import xyz.wraithnet.phantom.ui.home.NativePurchaseScreen
import xyz.wraithnet.phantom.ui.home.SubscriptionOverview
import xyz.wraithnet.phantom.ui.home.isSberPayRedirect

@RunWith(AndroidJUnit4::class)
class NativePurchaseUiTest {
    @get:Rule val compose = createComposeRule()
    private class Store : PurchaseClient {
        var purchases = 0
        var resumes = 0
        var dismissals = 0
        var grantedSource: String? = null
        var recovered = false
        var expectedAccess = "owned"
        var expectRenewal = false
        var expectedPlanChange: Boolean? = null
        var expectedPlan = 27
        var expectedAmount = "349.00"
        var renewalError: String? = null
        val renewalResult = JSONObject().put("access_id", "owned").put("plan_id", 27)
        var draft: JSONObject? = null
        var checkoutUrl: String? = null
        var syncs = 0
        var pendingReadGate: CountDownLatch? = null
        val catalog = JSONObject("""{"sales_enabled":true,"payment_available":true,"cards":[],"plans":[{"id":27,"name":"Проверочный тариф","devices":8,"traffic_gb":987,"durations":[{"days":45,"amount":"349.00"}]}]}""")
        override suspend fun sync(): JSONObject {
            syncs++
            return catalog
        }
        override suspend fun renewal(source: String): JSONObject {
            grantedSource = source
            renewalError?.let { throw RenewalUnavailable(it) }
            return renewalResult
        }
        override suspend fun recover(code: String): JSONObject {
            assertEquals("a".repeat(64),code); recovered = true
            return JSONObject().put("access_id","recovered")
        }
        override suspend fun checkout(plan: JSONObject, duration: JSONObject, aid: String?, renew: Boolean,
            confirmPlanChange: Boolean?): JSONObject {
            assertEquals(expectedPlanChange, confirmPlanChange)
            assertEquals(expectedPlan, plan.getInt("id"))
            assertEquals(expectedAmount, duration.getString("amount"))
            assertEquals(expectRenewal,renew)
            if (expectRenewal) assertEquals(expectedAccess,aid) else assertNull(aid)
            purchases++
            draft = JSONObject().put("mode", if (renew) "renew" else "new")
                .put("days", duration.getInt("days")).put("amount", duration.getString("amount"))
            return JSONObject().put("access_id","owned").put("status","PENDING").put("payment_url", checkoutUrl)
        }
        override suspend fun resumeCheckout(): JSONObject? {
            if (draft == null) return null
            resumes++
            return JSONObject().put("access_id", "previous").put("status", "PENDING").put("payment_url", checkoutUrl)
        }
        override suspend fun dismissCheckout(requestId: String) {
            assertEquals(draft?.getString("request_id"), requestId)
            dismissals++
            draft = null
            catalog.remove("payment")
        }
        override fun pending(): JSONObject? {
            pendingReadGate?.let { gate ->
                check(Looper.myLooper() != Looper.getMainLooper()) { "Pending invoice read blocked Main" }
                check(gate.await(15, TimeUnit.SECONDS)) { "Pending invoice fixture was not released" }
            }
            return draft
        }
        override fun recoveryCode(access: String?) = ""
    }
    @Test fun sberPayRedirectRoutesOnlyTheBankDeepLink() {
        assertTrue(isSberPayRedirect(Uri.parse("sberpay://payment/confirmation")))
        assertTrue(isSberPayRedirect(Uri.parse("SBERPAY://payment/confirmation")))
        assertFalse(isSberPayRedirect(Uri.parse("https://yoomoney.ru/payments/confirmation")))
        assertFalse(isSberPayRedirect(Uri.parse("javascript:alert(1)")))
        assertFalse(isSberPayRedirect(Uri.parse("intent://arbitrary")))
    }

    @Test fun bankBrowserUsesSameSavedInvoiceAndRechecksWhenClosed() {
        val store = Store().apply { checkoutUrl = "https://yookassa.ru/checkout/fixture" }
        val browser = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            var lastRequest = -1
            val launched = mutableListOf<Intent>()

            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                lastRequest = requestCode
                launched += contract.createIntent(InstrumentationRegistry.getInstrumentation().targetContext, input)
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides browser) {
                MaterialTheme { NativePurchaseScreen(back = {}, client = store) }
            }
        }
        compose.awaitVisible(hasText("45 дней · 349 ₽") and isEnabled()).performScrollTo().performClick()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 349 ₽").performScrollTo().performClick()
        compose.waitUntil(5_000) { browser.launched.size == 1 }
        compose.runOnIdle {
            val intent = browser.launched.single()
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(store.checkoutUrl, intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
            assertTrue(intent.getBooleanExtra(CustomTabsIntent.EXTRA_SEND_TO_EXTERNAL_DEFAULT_HANDLER, false))
            assertEquals(1, store.purchases)
        }

        val readsBeforeReturn = compose.runOnIdle {
            store.syncs.also { browser.dispatchResult(browser.lastRequest, Activity.RESULT_OK, Intent()) }
        }
        compose.waitUntil(5_000) { store.syncs > readsBeforeReturn }
        compose.onNodeWithText("Подписка добавлена. Можно подключаться к VPN.").assertDoesNotExist()
        compose.awaitVisible(hasText("Продолжить оплату") and isEnabled()).performScrollTo().performClick()
        compose.waitUntil(5_000) { browser.launched.size == 2 }
        compose.runOnIdle {
            assertEquals(listOf(store.checkoutUrl, store.checkoutUrl), browser.launched.map { it.dataString })
            assertEquals(1, store.purchases)
            assertEquals(1, store.resumes)
        }
    }

    @Test fun actualServerOfferNeedsConsentAndDoesNotRequireCredentials() {
        val store = Store()
        compose.setContent { MaterialTheme { NativePurchaseScreen({},store) } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Проверочный тариф").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Устройств: 8 · 987 ГБ / месяц").assertExists()
        compose.awaitVisible(hasText("45 дней · 349 ₽") and isEnabled()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 349 ₽").performScrollTo().assertIsNotEnabled()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 349 ₽").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5000) { store.purchases == 1 }
        compose.awaitVisible(hasText("Продолжить оплату")).assertExists()
        compose.onNodeWithText("Пароль").assertDoesNotExist()
        compose.onNodeWithText("Электронная почта").assertDoesNotExist()
        compose.onNodeWithText("Подписка добавлена. Можно подключаться к VPN.").assertDoesNotExist()
    }
    @Test fun purchaseEntryOpensBothCardsWithTheirTermsAlreadyVisible() {
        val pendingRead = CountDownLatch(1)
        val store = Store().apply {
            pendingReadGate = pendingRead
            expectedPlan = 16
            expectedAmount = "650.00"
            catalog.getJSONArray("plans").put(JSONObject(
                """{"id":16,"name":"Семейный","devices":6,"traffic_gb":1500,"durations":[{"days":30,"amount":"250.00"},{"days":90,"amount":"650.00"}]}"""
            ))
        }
        val open = mutableStateOf(false)
        compose.setContent { MaterialTheme {
            if (open.value) NativePurchaseScreen({ open.value = false }, store)
            else SubscriptionOverview(false, openPurchase = { open.value = true }, openRecovery = {}) {
                Text("Подключённые устройства")
            }
        } }
        compose.onNodeWithText("Подключённые устройства").assertIsDisplayed()
        compose.onNodeWithText("Семейный").assertDoesNotExist()
        compose.onNodeWithText("Купить подписку Phantom").performClick()
        try {
            // Compose idleness does not await Keystore/disk work on IO. Hold
            // that read deliberately, require responsive loading, then wait
            // for the same ready UI a user can interact with. No plan click
            // is allowed just to expose the already-expanded term cards.
            compose.awaitVisible(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            compose.onNodeWithText("45 дней · 349 ₽").assertDoesNotExist()
        } finally { pendingRead.countDown() }
        compose.awaitVisible(hasText("45 дней · 349 ₽") and isEnabled())
        compose.onNodeWithText("45 дней · 349 ₽").assertExists()
        compose.onNodeWithText("Одна подписка для всей семьи").assertExists()
        compose.onNodeWithText("30 дней · 250 ₽").assertExists()
        compose.onNodeWithText("90 дней · 650 ₽").performScrollTo().performClick()
        compose.onNodeWithText("Семейный").assertIsDisplayed()
        compose.onNodeWithText("Оплатить · 650 ₽").performScrollTo().assertIsNotEnabled()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 650 ₽").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5000) { store.purchases == 1 }
    }

    @Test fun dismissingAnUnpaidInvoiceRequiresConfirmation() {
        val store = Store().apply {
            draft = JSONObject("""{"request_id":"saved-order","mode":"new","days":90,"amount":"400.00"}""")
            catalog.put("payment", JSONObject().put("status", "PENDING")
                .put("payment_url", "https://yookassa.ru/checkout/fixture"))
        }
        compose.setContent { MaterialTheme { NativePurchaseScreen({}, store) } }
        compose.awaitVisible(hasText("Убрать счёт") and isEnabled()).performScrollTo().performClick()
        compose.onNodeWithText("Оставить").performClick()
        compose.runOnIdle { assertEquals(0, store.dismissals) }
        compose.onNodeWithText("Убрать счёт").performScrollTo().performClick()
        compose.onNode(hasAnyAncestor(isDialog()) and hasText("Убрать счёт")).performClick()
        compose.awaitVisible(hasText("Счёт убран.")).assertIsDisplayed()
        compose.onNodeWithText("Продолжить оплату").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, store.dismissals) }
    }

    @Test fun importedSubscriptionRenewsItsOriginalOwner() {
        val eligible = Store().apply { expectRenewal = true }
        val admin = Store().apply { renewalError = "В магазине нет тарифа для продления этой подписки." }
        val store = mutableStateOf(admin)
        var reason: String? = null
        val source = "https://sub2.wraithnet.xyz/abcdefgh12345678"
        compose.setContent { MaterialTheme {
            key(store.value) {
                NativePurchaseScreen({}, store.value, renewSource = source, renewTitle = "Подписка клиента",
                    onRenewalUnavailable = { reason = it },
                )
            }
        } }
        compose.waitUntil(5000) { reason == admin.renewalError }
        compose.runOnIdle {
            assertEquals(0, admin.purchases)
            store.value = eligible
        }
        compose.onNodeWithText("Подписка клиента").assertExists()
        compose.onNodeWithText("Купить подписку Phantom").assertDoesNotExist()
        compose.waitUntil(5000) { eligible.grantedSource == source }
        compose.awaitVisible(hasText("45 дней · 349 ₽") and isEnabled()).performScrollTo().performClick()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 349 ₽").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5000) { eligible.purchases == 1 }
    }

    @Test fun manuallyIssuedSubscriptionUsesOnlyEligiblePlansAndKeepsItsAccess() {
        val store = Store().apply {
            expectRenewal = true
            expectedPlan = 16
            expectedAmount = "650.00"
            catalog.getJSONArray("plans").put(JSONObject(
                """{"id":16,"name":"Семейный","devices":6,"traffic_gb":1500,"durations":[{"days":30,"amount":"250.00"},{"days":90,"amount":"650.00"}]}"""
            ))
            expectedPlanChange = true
            renewalResult.put("eligible_plan_ids", JSONArray()).put("requires_plan_confirmation", true)
        }
        val source = "https://sub2.wraithnet.xyz/abcdefgh12345678"
        compose.setContent { MaterialTheme { NativePurchaseScreen({}, store, renewSource = source) } }
        compose.awaitVisible(hasText("Сейчас для этой подписки нет доступных тарифов продления."))
        compose.onNodeWithText("Проверочный тариф").assertDoesNotExist()
        compose.onNodeWithText("Купить новую").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, store.purchases)
            store.renewalResult.put("eligible_plan_ids", JSONArray().put(16))
        }
        compose.awaitVisible(hasText("Повторить") and isEnabled()).performScrollTo().performClick()
        compose.awaitVisible(hasText("30 дней · 250 ₽") and isEnabled()).assertExists()
        compose.onNodeWithText("Проверочный тариф").assertDoesNotExist()
        compose.onNodeWithText("90 дней · 650 ₽").performScrollTo().performClick()
        compose.onNodeWithText("После оплаты начнут действовать условия выбранного тарифа. Ссылка и оставшиеся дни сохранятся.").assertExists()
        compose.onNodeWithText("Оплатить · 650 ₽").assertIsNotEnabled()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 650 ₽").performScrollTo().performClick()
        compose.waitUntil(5000) { store.purchases == 1 }
        compose.runOnIdle {
            assertEquals(source, store.grantedSource)
            assertEquals(90, store.draft?.getInt("days"))
        }
    }

    @Test fun recoveredShopCardRenewsWithItsCanonicalAccess() {
        val store = Store().apply {
            expectRenewal = true
            expectedAccess = "canonical-shop-access"
            renewalResult.put("access_id", "different-native-alias")
            catalog.getJSONArray("cards").put(JSONObject().put("access_id", expectedAccess)
                .put("subscription", JSONObject().put("plan_id", 27).put("expire_at", "2030-01-01")
                    .put("url", "https://sub2.wraithnet.xyz/abcdefgh12345678")))
        }
        compose.setContent { MaterialTheme { NativePurchaseScreen({}, store, startRecovery = true) } }
        compose.awaitVisible(hasText("Продлить · до 2030-01-01") and isEnabled()).performScrollTo().performClick()
        compose.awaitVisible(hasText("45 дней · 349 ₽") and isEnabled()).performScrollTo().performClick()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Оплатить · 349 ₽").performScrollTo().performClick()
        compose.waitUntil(5000) { store.purchases == 1 }
        compose.runOnIdle { assertNull(store.grantedSource) }
    }

    @Test fun guestRecoveryIsAnIndependentAction() {
        val store = Store()
        compose.setContent { MaterialTheme { NativePurchaseScreen({},store) } }
        compose.onNodeWithText("Восстановить покупку").performScrollTo().performClick()
        compose.onNodeWithText("Код восстановления").performTextInput("a".repeat(64))
        compose.awaitVisible(hasText("Восстановить") and isEnabled()).performClick()
        compose.waitUntil(5000) { store.recovered }
        compose.runOnIdle { assertEquals(0,store.purchases) }
    }

    @Test fun pendingNewPurchaseStaysSeparateFromRenewalOfAnotherSubscription() {
        val store = Store().apply {
            draft = JSONObject().put("mode", "new").put("days", 90).put("amount", "400.00")
        }
        compose.setContent { MaterialTheme {
            NativePurchaseScreen({}, store,
                renewSource = "https://sub2.wraithnet.xyz/abcdefgh12345678",
                renewTitle = "Подписка для продления",
            )
        } }
        compose.awaitVisible(hasText("Новая подписка · 90 дней · 400 ₽")).assertExists()
        compose.onNodeWithText("Оплатить · 349 ₽").assertDoesNotExist()
        compose.awaitVisible(hasText("Продолжить оплату") and isEnabled()).performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5000) { store.resumes == 1 }
        compose.runOnIdle {
            assertNull(store.grantedSource)
            assertEquals(0, store.purchases)
        }
    }
}
