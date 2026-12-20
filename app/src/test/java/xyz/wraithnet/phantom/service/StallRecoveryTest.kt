package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.TrafficBytes

class StallRecoveryTest {
    private val policy = StallRecovery()
    private fun finish(now: Long, failed: Boolean = true, eligible: Boolean = true, quiet: Boolean = false) =
        policy.afterRound(now, failed, eligible, quiet)

    private fun stall(start: Long = 0L) {
        policy.arm(start)
        assertFalse(finish(start + 5_000L, quiet = true))
    }

    @Test fun sustainedUploadIsNotAStallEvenWithoutAReply() {
        val detector = TrafficStall()
        for (i in 0..100)
            assertFalse(detector.needsCheck(TrafficBytes(upload = 8192), i * 1500L, true))
        assertTrue(detector.busy)
        assertFalse(detector.needsCheck(TrafficBytes(), 151_500L, true))
        assertFalse(detector.busy)
        assertFalse(detector.needsCheck(TrafficBytes(upload = 10), 153_000L, true))
        assertTrue(detector.needsCheck(TrafficBytes(upload = 10), 168_000L, true))
    }

    @Test fun sendStartingBetweenFailedProbeRoundsVetoesRecovery() {
        val detector = TrafficStall()
        assertFalse(detector.needsCheck(TrafficBytes(upload = 100), 0, true))
        assertTrue(detector.needsCheck(TrafficBytes(upload = 100), 15_000, true))
        stall(15_000)
        assertFalse(detector.needsCheck(TrafficBytes(upload = 65_336), 30_000, true))
        assertTrue(detector.busy)
        policy.onTraffic(TrafficBytes(upload = 65_336), true, detector.busy)
        assertFalse(policy.pending)
        assertFalse(finish(40_000))
    }

    @Test fun staleLargeTransferDoesNotPermanentlySuppressRecovery() {
        val detector = TrafficStall()
        assertFalse(detector.needsCheck(TrafficBytes(upload = Long.MAX_VALUE), 0, false))
        assertFalse(detector.needsCheck(TrafficBytes(upload = 1), 15_000, true))
        assertFalse(detector.needsCheck(TrafficBytes(upload = 1), 30_000, true))
        assertTrue(detector.needsCheck(TrafficBytes(upload = 1), 45_000, true))
        assertTrue(detector.xhttpOnly)
    }

    @Test fun lastMomentActivityOrMissingDataVetoesReload() {
        val first = TrafficBytes(10, 10)
        assertTrue(PhysicalHandoverPolicy.quiet(first, first.copy()))
        for (next in listOf(first.copy(upload = 11), first.copy(download = 11), TrafficBytes(), null))
            assertFalse(PhysicalHandoverPolicy.quiet(first, next))
        assertFalse(PhysicalHandoverPolicy.quiet(null, null))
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
