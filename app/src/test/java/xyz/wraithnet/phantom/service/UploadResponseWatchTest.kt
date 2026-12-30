package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.TrafficBytes

class UploadResponseWatchTest {
    private val counters = XrayTransportCounters.fromConfig("""
        {"outbounds":[
          {"tag":"block","protocol":"vless","streamSettings":{"network":"xhttp"}},
          {"tag":"other","protocol":"vless","streamSettings":{"network":"xhttp"}},
          {"tag":"direct","protocol":"freedom"},
          {"tag":"deny","protocol":"blackhole"}
        ]}
    """.trimIndent())

    private fun hint(report: String?, now: Long) = counters.sample(report, now).checkResponse

    @Test fun droppedCountersFollowProtocolInsteadOfProviderTagName() {
        val report = "block,uplink,4096;deny,uplink,99999;deny,downlink,16;"
        assertEquals(TrafficBytes(upload = 4096), counters.sample(report, 0).delta)
        assertTrue(counters.onlyXhttpUpload(report))
        assertFalse(counters.onlyXhttpUpload(report + "direct,uplink,1;"))
    }

    @Test fun completedLargeSendWithoutReplyRequestsOneObservationWithoutArmingRecovery() {
        val detector = TrafficStall()
        val upload = counters.sample("block,uplink,262144;", 0)
        assertFalse(upload.checkResponse)
        assertFalse(detector.needsCheck(upload.delta, 0, true))
        for (i in 1..40) {
            val idle = counters.sample("", 1_500L * i)
            assertEquals(i == 8, idle.checkResponse)
            assertFalse(detector.needsCheck(idle.delta, 1_500L * i))
        }
    }

    @Test fun transferInProgressAndNormalResponseAreQuiet() {
        for (i in 0..20) assertFalse(hint("block,uplink,65536;", 1_500L * i))
        assertFalse(hint("block,downlink,1;", 31_500))
        assertFalse(hint("", 48_000))
    }

    @Test fun anotherOutboundCannotHideTheUnansweredPath() {
        for (i in 0..8) assertEquals(i == 8,
            hint("block,uplink,500;other,downlink,1;", i * 1_500L))
        assertFalse(hint("block,uplink,65536;", 15_000))
        assertFalse(hint("direct,downlink,1;", 30_000)) // cooldown
        assertFalse(hint("block,uplink,65536;", 120_000))
        assertTrue(hint("direct,downlink,1;", 135_000))
    }

    @Test fun missingInvalidOrStaleSamplesDoNotCreateEvidence() {
        for ((i, missing) in listOf(null, "broken", "block,uplink,-1").withIndex()) {
            val now = i * 45_000L
            assertFalse(hint("block,uplink,65536;", now))
            assertFalse(hint(missing, now + 15_000))
            assertFalse(hint("", now + 30_000))
        }
        assertFalse(hint("block,uplink,65536;", 150_000))
        assertFalse(hint("", 210_000))
        assertFalse(hint("direct,uplink,262144;", 225_000))
        assertFalse(hint("", 240_000))
    }
}
