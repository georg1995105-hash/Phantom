package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class UpdatePromptPolicyTest {
    @Test fun firstOfferIsImmediateButRepeatedOffersWaitTwentyFourHours() {
        val first = 1_000_000L
        assertTrue(UpdatePromptPolicy.shouldShow(first, 0))
        assertEquals(24L * 60 * 60 * 1000, UpdatePromptPolicy.INTERVAL_MS)
        assertFalse(UpdatePromptPolicy.shouldShow(first + 1, first))
        assertFalse(UpdatePromptPolicy.shouldShow(first + 12L * 60 * 60 * 1000, first))
        assertFalse(UpdatePromptPolicy.shouldShow(first + UpdatePromptPolicy.INTERVAL_MS - 1, first))
        assertTrue(UpdatePromptPolicy.shouldShow(first + UpdatePromptPolicy.INTERVAL_MS, first))
        assertTrue(UpdatePromptPolicy.shouldShow(first - 1, first))
    }
}
