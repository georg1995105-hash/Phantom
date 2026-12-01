package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class UpdatePromptPolicyTest {
    @Test fun firstOfferIsImmediateButRepeatedOffersWaitTwelveHours() {
        val first = 1_000_000L
        assertTrue(UpdatePromptPolicy.shouldShow(first, 0))
        assertFalse(UpdatePromptPolicy.shouldShow(first + 1, first))
        assertFalse(UpdatePromptPolicy.shouldShow(first + UpdatePromptPolicy.INTERVAL_MS - 1, first))
        assertTrue(UpdatePromptPolicy.shouldShow(first + UpdatePromptPolicy.INTERVAL_MS, first))
        assertTrue(UpdatePromptPolicy.shouldShow(first - 1, first))
    }
}
