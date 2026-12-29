package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class SubscriptionRefreshTimingTest {
    @Test fun providerHoursCannotWrapIntoAnImmediateRefresh() {
        assertEquals(3600L, SubscriptionRefreshTiming.providerIntervalSeconds("1"))
        assertEquals(0L, SubscriptionRefreshTiming.providerIntervalSeconds("0"))
        assertNull(SubscriptionRefreshTiming.providerIntervalSeconds("-1"))
        val maxHours = Long.MAX_VALUE / 3600L
        assertEquals(maxHours * 3600L, SubscriptionRefreshTiming.providerIntervalSeconds(maxHours.toString()))
        assertNull(SubscriptionRefreshTiming.providerIntervalSeconds((maxHours + 1L).toString()))
        assertNull(SubscriptionRefreshTiming.providerIntervalSeconds(Long.MAX_VALUE.toString()))
        assertNull(SubscriptionRefreshTiming.providerIntervalSeconds("not an interval"))
    }

    @Test fun foregroundAndWorkerNeverTreatExtremeStoredIntervalsAsDue() {
        assertFalse(SubscriptionRefreshTiming.isDue(900_000L, 0L, Long.MAX_VALUE))
        assertFalse(SubscriptionRefreshTiming.isDue(Long.MAX_VALUE, 0L, Long.MAX_VALUE))
        assertFalse(SubscriptionRefreshTiming.isDue(50_000L, 60_000L, 900L))
        assertFalse(SubscriptionRefreshTiming.isDue(899_999L, Long.MIN_VALUE, 0L))
    }

    @Test fun normalIntervalsAndExistingFifteenMinuteMinimumHaveExactBoundaries() {
        assertFalse(SubscriptionRefreshTiming.isDue(900_999L, 1_000L, 0L))
        assertTrue(SubscriptionRefreshTiming.isDue(901_000L, 1_000L, 0L))
        assertFalse(SubscriptionRefreshTiming.isDue(3_600_999L, 1_000L, 3600L))
        assertTrue(SubscriptionRefreshTiming.isDue(3_601_000L, 1_000L, 3600L))
    }
}
