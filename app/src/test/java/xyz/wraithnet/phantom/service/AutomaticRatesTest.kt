package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test

class AutomaticRatesTest {
    private val tags = setOf("x", "x-2", "x-3", "x-4")

    @Test fun onlyAnUnambiguousPoolDownloadProducesARate() {
        fun sample(report: String, ms: Long = 1_500L, total: Long = 1_500_000L) =
            AutomaticRates.measure(report, tags, total, ms)
        assertEquals(AutomaticRates.Sample("x-2", 1_000_000L),
            sample("x-2,downlink,1500000;x,uplink,93000;"))
        assertEquals(AutomaticRates.Sample("x", 100_000L),
            sample("x,downlink,1500000;", 15_000L))
        assertNull(sample("x,downlink,800000;x-2,downlink,700000"))
        assertNull(sample("direct,downlink,1500000;"))
        assertNull(sample("x,downlink,1000;", total = 1000))
        assertNull(sample("x,downlink,1500000;", 0))
        assertNull(sample("x,downlink,1500000;", 30_000L))
        assertNull(sample("x,downlink,overflow;"))
        assertNull(sample("x,downlink,1700000;"))
        assertNull(sample("x,uplink,1500000;"))
        assertNull(AutomaticRates.measure("x,downlink,400000;", emptySet(), 400_000L, 1500))
    }

    @Test fun historyDropsMixedNetworkIntervalIgnoresSpikesAndExpires() {
        val rates = AutomaticRates()
        fun add(t: Long, rate: Long) = rates.record(AutomaticRates.Sample("x", rate), t)
        add(1_500, 7_000_000)
        add(3_000, 300_000)
        add(4_500, 9_000_000)
        assertTrue(rates.estimates(4_500).isEmpty())
        rates.record(null, 5_000)
        add(6_000, 400_000)
        assertEquals(mapOf("x" to 400_000L), rates.estimates(6_000))
        add(7_500, 500_000)
        assertEquals(mapOf("x" to 500_000L), rates.estimates(7_500))
        assertTrue(rates.estimates(305_000).isEmpty())
        rates.clear()
        add(306_500, 1_000_000)
        add(308_000, 1_000_000)
        add(309_500, 1_000_000)
        assertTrue(rates.estimates(309_500).isEmpty())
    }
}
