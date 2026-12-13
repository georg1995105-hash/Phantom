package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.TrafficBytes

class SessionRecoveryTest {
    @Test fun mixedUploadStillChecksConnectivityButCannotArmXhttpRecovery() {
        val stall = TrafficStall()
        val counters = XrayTransportCounters(mapOf("x" to "XHTTP", "h" to "HY2"))
        assertFalse(counters.onlyXhttpUpload("direct,uplink,4;x,uplink,1"))
        assertFalse(counters.onlyXhttpUpload("x,uplink,64;h,uplink,1"))
        assertTrue(counters.onlyXhttpUpload("x,uplink,1;h,uplink,0"))
        assertFalse(stall.needsCheck(TrafficBytes(upload = 20), 0, false))
        assertTrue(stall.needsCheck(TrafficBytes(upload = 1), 12000, true))
        assertFalse(stall.xhttpOnly)
        assertFalse(stall.needsCheck(TrafficBytes(upload = 10), 100000, true))
        assertTrue(stall.needsCheck(TrafficBytes(upload = 10), 115000, true))
        assertTrue(stall.xhttpOnly)
    }

    @Test fun replacementRequiresAnEstablishedRequestedTunnelOnThisBoot() {
        fun resume(requested: Boolean = true, running: Boolean = true, status: String? = "connected",
            since: Long = 50L, saved: Int = 3) =
            VpnBootPolicy.resumeUpdate(requested, running, status, since, 100L, saved, 3)
        assertTrue(resume())
        assertTrue(resume(saved = -2)) // upgrade from 0.3.64
        assertTrue(resume(status = "degraded"))
        assertFalse(resume(requested = false))
        assertFalse(resume(running = false))
        assertFalse(resume(status = "starting"))
        assertFalse(resume(status = "error"))
        assertFalse(resume(status = null))
        assertFalse(resume(since = 0))
        assertFalse(resume(since = 101))
        assertFalse(resume(saved = 2))
        assertFalse(resume(saved = -1))
    }

    @Test fun idleAndRepliesResetTheSignalAndLiveChecksAreRateLimited() {
        val stall = TrafficStall()
        fun sample(now: Long, up: Long = 10L, down: Long = 0L) =
            stall.needsCheck(TrafficBytes(down, up), now)
        assertFalse(sample(0))
        assertFalse(sample(5000, up = 0))
        assertFalse(sample(15000))
        assertFalse(sample(30000, down = 1))
        assertFalse(sample(45000))
        assertTrue(sample(60000))
        assertFalse(sample(75000))
        assertFalse(sample(90000))
        assertFalse(stall.needsCheck(null, 100000))
        assertFalse(sample(150000))
        assertTrue(sample(165000))
    }
}
