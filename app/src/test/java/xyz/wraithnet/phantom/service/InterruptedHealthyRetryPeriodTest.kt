package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test

class InterruptedHealthyRetryPeriodTest {
    @Test fun nativeDeathDuringPendingFailureCannotCompleteTheHealthyWindow() {
        val start = 1_000L
        val probeStart = start + 14 * 60_000L + 50_000L
        val interrupted = interruptedHealthyRetryPeriod(3, start, probeStart)
        val nativeDeath = start + 15 * 60_000L + 2_000L
        assertEquals(3, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(
            interrupted.first, interrupted.second, nativeDeath))
    }

    @Test fun waitingForNativeTeardownDoesNotEarnTheMissingSecond() {
        val start = 1_000L
        val failureReceivedAt = start + SingBoxRecoveryPolicy.HEALTHY_RESET_MS - 1_000L
        val interrupted = interruptedHealthyRetryPeriod(2, start, failureReceivedAt)
        assertEquals(2, interrupted.first)
        assertEquals(3, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(
            interrupted.first, interrupted.second, failureReceivedAt + 2_000L) + 1)
    }

    @Test fun longDegradedTimeDoesNotCompleteAnEarlierShortHealthyWindow() {
        val start = 1_000L
        val interrupted = interruptedHealthyRetryPeriod(3, start, start + 10 * 60_000L)
        assertEquals(3, interrupted.first)
        assertEquals(0L, interrupted.second)
        assertEquals(3, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(
            interrupted.first, interrupted.second, start + 24 * 60 * 60_000L))
    }

    @Test fun anAlreadyEarnedWindowSurvivesTheFollowingOutage() {
        val start = 1_000L
        val interrupted = interruptedHealthyRetryPeriod(3, start, start + 16 * 60_000L)
        assertEquals(0 to 0L, interrupted)
        assertEquals(interrupted, interruptedHealthyRetryPeriod(interrupted.first,
            interrupted.second, start + 30 * 60_000L))
    }

    @Test fun resumedHealthRequiresItsOwnContinuousWindow() {
        val interrupted = interruptedHealthyRetryPeriod(2, 1_000L, 601_000L)
        val resumedAt = 10_000_000L
        assertEquals(2, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(interrupted.first,
            resumedAt, resumedAt + SingBoxRecoveryPolicy.HEALTHY_RESET_MS - 1))
        assertEquals(0, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(interrupted.first,
            resumedAt, resumedAt + SingBoxRecoveryPolicy.HEALTHY_RESET_MS))
    }
}
