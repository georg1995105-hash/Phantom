package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test

class StallRecoveryTest {
    private val policy = StallRecovery()
    private fun finish(now: Long, failed: Boolean = true, eligible: Boolean = true, quiet: Boolean = false) =
        policy.afterRound(now, failed, eligible, quiet)

    private fun stall(start: Long = 0L) {
        policy.arm(start)
        assertFalse(finish(start + 5_000L, quiet = true))
    }

    @Test fun oneProtectedReloadAfterTwoIndependentRounds() {
        assertFalse(finish(0L))
        stall()
        assertTrue(finish(20_000L))
        assertFalse(finish(40_000L))
        policy.cancel()
        stall(90_000L)
        assertFalse(finish(120_000L))
        stall(920_000L)
        assertTrue(finish(940_000L))
    }

    @Test fun quietTimerAndEarlyOrStaleRetriesCannotRestart() {
        stall()
        assertFalse(finish(25_000L, quiet = true))
        stall(100_000L)
        assertFalse(finish(119_999L))
        stall(200_000L)
        assertFalse(finish(290_001L))
    }

    @Test fun trafficSuccessOrLifecycleChangeRevokesPermission() {
        stall()
        policy.cancel()
        assertFalse(finish(30_000L))
        stall(40_000L)
        assertFalse(finish(62_000L, failed = false))
        stall(90_000L)
        assertFalse(finish(120_000L, eligible = false))
        assertFalse(finish(140_000L))
        policy.arm(160_000L)
        assertFalse(finish(165_000L, failed = false, quiet = true))
        assertFalse(finish(190_000L))
    }
}
