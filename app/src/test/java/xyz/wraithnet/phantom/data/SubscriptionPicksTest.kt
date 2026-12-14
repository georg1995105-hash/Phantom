package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class SubscriptionPicksTest {
    private val a = ServerProfile("a", "One", "vless", raw = "private-one")
    private val b = ServerProfile("b", "Two", "vless", raw = "private-two")
    private val first = Subscription("one", "First", "source", listOf(a, b), selectedServerId = "a")
    private val second = first.copy(id = "two")
    private val items = listOf(first, second)

    @Test fun picksAreOwnerBoundAndContainNoProfileData() {
        val next = SubscriptionPicks.select(items, second, b)
        val json = SubscriptionPicks.encode(next)
        assertFalse(json.contains("private"))
        assertEquals(listOf(first, second.copy(selectedServerId = "b")), SubscriptionPicks.applyTo(items, json))
        assertSame(next, SubscriptionPicks.select(next, second, b))
        val fresh = listOf(first, second.copy(servers = listOf(a)))
        assertEquals(fresh, SubscriptionPicks.applyTo(fresh, json))
    }

    @Test fun staleSelectionCannotReplaceRefreshedProfile() {
        assertTrue(runCatching { SubscriptionPicks.select(items, first.copy(source = "other"), b) }.isFailure)
        assertTrue(runCatching { SubscriptionPicks.select(items, first, b.copy(raw = "changed")) }.isFailure)
        assertTrue(runCatching { SubscriptionPicks.select(listOf(first), second, b) }.isFailure)
    }
}
