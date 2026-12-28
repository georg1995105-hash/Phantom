package xyz.wraithnet.phantom.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class PhysicalHandoverPolicyTest {
    @Test fun losingOldWifiDuringAnUnsettledDefaultDoesNotDiscardTheObserver() {
        val cell = "17|rmnet0"
        assertEquals(PhysicalHandoverPolicy.Loss.WAIT,
            PhysicalHandoverPolicy.observeLoss("17", cell, null) { error("no usable path") })
        // A short gap ends before the default callback settles, so no replacement job is scheduled.
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE,
            PhysicalHandoverPolicy.decide(true, true, cell, cell))
        assertEquals(PhysicalHandoverPolicy.Loss.NOTIFY,
            PhysicalHandoverPolicy.observeLoss("17", cell, cell) { true })
    }

    @Test fun noSignalForOverlapUnknownPathOrSupersededDestination() {
        val wait = PhysicalHandoverPolicy.Loss.WAIT
        assertEquals(wait, PhysicalHandoverPolicy.observeLoss("17", null, "17") { true })
        assertEquals(wait, PhysicalHandoverPolicy.observeLoss("17", "17", "18") { true })
        assertEquals(wait, PhysicalHandoverPolicy.observeLoss("17", "17", "17") { false })
        assertEquals(PhysicalHandoverPolicy.Loss.STALE,
            PhysicalHandoverPolicy.observeLoss("17", "18", "17") { error("stale") })
    }

    @Test fun oneRetryOnlyForTheObservedCurrentRouteAndCommand() {
        assertTrue(PhysicalHandoverPolicy.shouldRetry(true, "mobile", "mobile", true))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(true, "mobile", null, true))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(true, "wifi", "mobile", true))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(true, null, null, true))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(false, "mobile", "mobile", true))
        assertFalse(PhysicalHandoverPolicy.shouldRetry(true, "mobile", "mobile", false))
    }

    @Test fun wifiToLteDoesNotStopRunningTun() {
        assertEquals(PhysicalHandoverPolicy.Decision.PRESERVE_TUN, PhysicalHandoverPolicy.decide(true, true, "mobile", "wifi"))
    }

    @Test fun lteToWifiDoesNotStopRunningTun() {
        assertEquals(PhysicalHandoverPolicy.Decision.PRESERVE_TUN, PhysicalHandoverPolicy.decide(true, true, "wifi", "mobile"))
    }

    @Test fun initialValidNetworkBootstrapsStoppedCore() {
        assertEquals(PhysicalHandoverPolicy.Decision.BOOTSTRAP, PhysicalHandoverPolicy.decide(true, false, "wifi", null))
    }

    @Test fun newValidNetworkCanRestartAlreadyStoppedCore() {
        assertEquals(PhysicalHandoverPolicy.Decision.BOOTSTRAP, PhysicalHandoverPolicy.decide(true, false, "mobile", "wifi"))
    }

    @Test fun repeatedCallbackDoesNotRestartOrTouchCore() {
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE, PhysicalHandoverPolicy.decide(true, true, "wifi", "wifi"))
    }

    @Test fun lossOfPhysicalRoutePreservesTunAndRequiresNewProof() {
        assertEquals(PhysicalHandoverPolicy.Decision.NETWORK_LOST,
            PhysicalHandoverPolicy.decide(true, true, null, "wifi"))
        assertEquals(PhysicalHandoverPolicy.Decision.NETWORK_LOST,
            PhysicalHandoverPolicy.decide(true, true, null, "mobile"))
        assertEquals(PhysicalHandoverPolicy.Decision.PRESERVE_TUN,
            PhysicalHandoverPolicy.decide(true, true, "wifi", null))
    }

    @Test fun offlineAndUserDisconnectNeverStartCore() {
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE, PhysicalHandoverPolicy.decide(true, true, null, null))
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE, PhysicalHandoverPolicy.decide(true, false, null, null))
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE, PhysicalHandoverPolicy.decide(false, false, "wifi", "mobile"))
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE, PhysicalHandoverPolicy.decide(false, true, "wifi", "mobile"))
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE, PhysicalHandoverPolicy.decide(false, true, null, "wifi"))
    }
}
