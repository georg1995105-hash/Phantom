package xyz.wraithnet.phantom.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import xyz.wraithnet.phantom.data.Subscription
import org.junit.Test

class SubscriptionPresentationTest {
    @Test fun alternateFormatMustDescribeTheSameSubscription() {
        val body = """[{"remarks":"Автовыбор","outbounds":[{"protocol":"vless"}]}]"""
        val fetcher = xyz.wraithnet.phantom.data.SubscriptionFetcher
        assertEquals(body, fetcher.matchingProviderJson(body, listOf("Автовыбор")))
        assertNull(fetcher.matchingProviderJson(body, listOf("Другой")))
        assertNull(fetcher.matchingProviderJson("[]", listOf("Автовыбор")))
        assertNull(fetcher.matchingProviderJson("invalid", listOf("Автовыбор")))
    }

    @Test fun automaticProfileHasAConfiguredDescriptionEvenWhenNotConnected() {
        val profile = xyz.wraithnet.phantom.data.ServerProfile("1", "Автовыбор", "xray",
            raw = """{"outbounds":[{"protocol":"shadowsocks"},{"protocol":"vless"}]}""")
        assertEquals("SHADOWSOCKS · TCP · JSON", protocolLabel(profile))
    }

    @Test fun updateIntervalsKeepTheirPrecision() {
        assertEquals("Каждый час", intervalLabel(3600))
        assertEquals("Каждые 2 ч.", intervalLabel(7200))
        assertEquals("Каждые 90 мин.", intervalLabel(5400))
        assertEquals("Интервал 95 с", intervalLabel(95))
    }

    @Test fun expiryRemainingDaysAreRoundedCorrectly() {
        assertEquals(0L, daysLeft(1000L, 1000L))
        assertEquals(0L, daysLeft(999L, 1000L))
        assertEquals(1L, daysLeft(1001L, 1000L))
        assertEquals(1L, daysLeft(87400L, 1000L))
        assertEquals(2L, daysLeft(87401L, 1000L))
    }
    @Test fun unknownSubscriptionMetadataNeverInventsAnActivePlan() {
        val item = Subscription(id = "a", title = "Моя подписка",
            source = "https://example.org/sub", servers = emptyList())
        val access = subscriptionAccessSnapshot(item, 1000L)
        assertNull(access.daysRemaining)
        assertNull(access.usedBytes)
        assertNull(access.limitBytes)
        assertNull(access.progress)
    }

    @Test fun trafficAndRemainingDaysUseProviderValues() {
        val item = Subscription(id = "a", title = "Моя подписка",
            source = "https://example.org/sub", servers = emptyList(),
            expiresAt = 87401L, uploadBytes = 10, downloadBytes = 20, totalBytes = 100)
        val access = subscriptionAccessSnapshot(item, 1000L)
        assertEquals(2L, access.daysRemaining)
        assertEquals(30L, access.usedBytes)
        assertEquals(100L, access.limitBytes)
        assertEquals(0.3f, access.progress!!, 0.00001f)
    }

    @Test fun unlimitedOrHugeTrafficNeverOverflowsOrProducesFakePercentage() {
        val unlimited = Subscription(id = "u", title = "∞",
            source = "https://example.org/u", servers = emptyList(),
            totalBytes = 0L, uploadBytes = 50L)
        val unlimitedAccess = subscriptionAccessSnapshot(unlimited, 1000L)
        assertEquals(50L, unlimitedAccess.usedBytes)
        assertNull(unlimitedAccess.limitBytes)
        assertNull(unlimitedAccess.progress)

        val huge = unlimited.copy(uploadBytes = Long.MAX_VALUE,
            downloadBytes = 500L, totalBytes = 1024L, expiresAt = 999L)
        val hugeAccess = subscriptionAccessSnapshot(huge, 1000L)
        assertEquals(Long.MAX_VALUE, hugeAccess.usedBytes)
        assertEquals(1f, hugeAccess.progress!!, 0.00001f)
        assertEquals(0L, hugeAccess.daysRemaining)
    }

    @Test fun carbonBadgeUsesRealProviderTitleForAnySubscription() {
        assertEquals("V", connectionSubscriptionMonogram("VpnKavkaz 🚀"))
        assertEquals("P", connectionSubscriptionMonogram("Phantom VPN"))
        assertEquals("М", connectionSubscriptionMonogram("  Моя подписка"))
        assertEquals("•", connectionSubscriptionMonogram("🚀"))
    }

    @Test fun customProviderTitleIsDisplayedWithoutAnyBrandOverride() {
        val original = Subscription(id = "provider-1", title = "Phantom VPN",
            customTitle = "Мой выбранный провайдер",
            source = "https://example.org/1", servers = emptyList())
        val other = Subscription(id = "provider-2", title = "VpnKavkaz",
            source = "https://example.org/2", servers = emptyList())
        assertEquals("Мой выбранный провайдер", subscriptionDisplayName(original, listOf(original, other)))
        assertEquals("VpnKavkaz", subscriptionDisplayName(other, listOf(original, other)))
        assertEquals("Phantom VPN", subscriptionDisplayName(original.copy(customTitle = null),
            listOf(original.copy(customTitle = null), other)))
    }

    @Test fun duplicateCustomLabelsRemainDistinguishable() {
        val first = Subscription(id = "one", title = "Provider 1", customTitle = "Общий",
            source = "https://example.org/a", servers = emptyList())
        val second = Subscription(id = "two", title = "Provider 2", customTitle = "Общий",
            source = "https://example.org/b", servers = emptyList())
        assertEquals("Общий · 1", subscriptionDisplayName(first, listOf(first, second)))
        assertEquals("Общий · 2", subscriptionDisplayName(second, listOf(first, second)))
    }

    @Test fun personalizedAccountNameAffectsOnlyAccountPageNotHomeServerTitle() {
        val sub = Subscription(id = "s", title = "🛡️ Phantom VPN",
            accountTitle = "Phantom VPN — ADMIN",
            source = "https://sub2.wraithnet.xyz/abcdefgh12345678", servers = emptyList())
        assertEquals("Phantom VPN — ADMIN", subscriptionAccountLabel(sub))
        assertEquals("🛡️ Phantom VPN", subscriptionDisplayName(sub, listOf(sub)))
        val external = sub.copy(source = "https://example.org/sub", title = "Other")
        assertEquals("Other", subscriptionAccountLabel(external))
        assertEquals("🛡️ Phantom VPN", subscriptionAccountLabel(sub.copy(accountTitle = null)))
    }

    @Test fun devicePortalLinkRequiresStrictFirstPartySubscriptionUrl() {
        assertTrue(supportsDeviceManagement("https://sub2.wraithnet.xyz/abcdefgh12345678"))
        assertTrue(supportsDeviceManagement("https://sub2.wraithnet.xyz/abcdefgh12345678/json"))
        assertFalse(supportsDeviceManagement("http://sub2.wraithnet.xyz/demo123"))
        assertFalse(supportsDeviceManagement("https://sub2.wraithnet.xyz.evil.test/demo123"))
        assertFalse(supportsDeviceManagement("https://sub2.wraithnet.xyz:8443/demo123"))
        assertFalse(supportsDeviceManagement("https://example.org/demo123"))
        assertFalse(supportsDeviceManagement("vless://key@example.org:443"))
    }

    @Test fun perUserSubscriptionTitleIsNeverHardcoded() {
        val admin = Subscription(id = "admin", title = "Phantom VPN — ADMIN",
            source = "https://sub2.wraithnet.xyz/admin", servers = emptyList())
        val guest = Subscription(id = "guest", title = "Phantom VPN — Клиент",
            source = "https://sub2.wraithnet.xyz/guest", servers = emptyList())
        assertEquals("Phantom VPN — ADMIN", subscriptionDisplayName(admin, listOf(admin, guest)))
        assertEquals("Phantom VPN — Клиент", subscriptionDisplayName(guest, listOf(admin, guest)))
    }

}
