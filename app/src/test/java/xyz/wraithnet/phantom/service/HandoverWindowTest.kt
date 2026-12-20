package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.TrafficBytes
import xyz.wraithnet.phantom.data.ConnectivityProbePlan

class HandoverWindowTest {
    @Test fun physicalDefaultsAreDistinctFromAddressRefreshes() {
        val wifi = "100|wlan0|dns|v4"
        val mobile = "101|rmnet0|dns|v6"
        assertTrue(PhysicalHandoverPolicy.changedNetwork(wifi, mobile))
        assertTrue(PhysicalHandoverPolicy.changedNetwork(mobile, wifi))
        assertTrue(PhysicalHandoverPolicy.changedNetwork(wifi, "102|wlan0|dns|v4"))
        assertTrue(PhysicalHandoverPolicy.changedNetwork(null, wifi))
        assertFalse(PhysicalHandoverPolicy.changedNetwork(wifi, null))
        assertFalse(PhysicalHandoverPolicy.changedNetwork(wifi, "100|wlan0|new|v6"))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(true, wifi, mobile, true))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(true, wifi, wifi, false))
    }

    @Test fun observationIsTemporaryEvenWithTheScreenOff() {
        val end = 100L + PhysicalHandoverPolicy.WATCH_MS
        assertEquals(1_500L, PhysicalHandoverPolicy.sampleDelay(false, 100, end))
        assertEquals(15_000L, PhysicalHandoverPolicy.sampleDelay(false, end, end))
        assertEquals(1_500L, PhysicalHandoverPolicy.sampleDelay(true, end, end))
    }

    @Test fun neverCountTrafficFromThePreviousNetworkOrSmallControlReplies() {
        val p = PhysicalHandoverPolicy.Progress()
        p.sample(TrafficBytes(9_000_000))
        assertFalse(p.observed)
        p.sample(TrafficBytes(9_004_000))
        assertTrue(p.observed)
        assertFalse(p.busy)
        p.sample(TrafficBytes(9_100_000))
        assertTrue(p.busy)
        p.sample(TrafficBytes(9_100_000))
        assertTrue(p.busy)
        val next = PhysicalHandoverPolicy.Progress()
        next.sample(TrafficBytes(9_100_000))
        next.sample(TrafficBytes(0))
        assertFalse(next.observed)
        assertFalse(next.busy)
    }

    @Test fun uploadsProtectAgainstReloadWithoutProvingConnectivity() {
        val p = PhysicalHandoverPolicy.Progress()
        p.sample(TrafficBytes(upload = 1_000_000))
        p.sample(TrafficBytes(upload = 1_065_535))
        assertTrue(p.observed)
        assertFalse(p.busy)
        p.sample(TrafficBytes(upload = 1_065_536))
        assertTrue(p.busy)
        p.sample(null)
        assertFalse(p.observed)
        assertTrue(p.busy)
    }

    @Test fun missingOrResetCountersAreNotEvidenceOfAnIdleRoute() {
        val p = PhysicalHandoverPolicy.Progress()
        p.sample(TrafficBytes(2, 100))
        p.sample(TrafficBytes(3, 99))
        assertFalse(p.observed)
        p.sample(null)
        p.sample(TrafficBytes(500_000, 500_000))
        assertFalse(p.observed)
        assertFalse(p.busy)
        p.sample(TrafficBytes(500_001, 500_001))
        assertTrue(p.observed)
    }

    @Test fun acceleratedChecksKeepAllTargetsAndCapConcurrency() {
        for (config in listOf("{}", """{"burstObservatory":{}}""")) {
            val checks = ConnectivityProbePlan.forConfig(config)
            val normal = ConnectivityProbePlan.batches(checks, false)
            assertEquals(checks, normal.flatten())
            assertTrue(normal.drop(1).all { it.size == 1 })
            val fast = ConnectivityProbePlan.batches(checks, true)
            assertTrue(fast.all { it.size == 2 })
            assertEquals(checks.map { it.copy(timeoutMs = 2500) }, fast.flatten())
            val bound = fast.sumOf { pair ->
                maxOf(pair[0].pauseBeforeMs + pair[0].timeoutMs,
                    200L + pair[1].pauseBeforeMs + pair[1].timeoutMs)
            }
            assertEquals(if (checks.size == 4) 5400L else 8600L, bound)
        }
    }
}
