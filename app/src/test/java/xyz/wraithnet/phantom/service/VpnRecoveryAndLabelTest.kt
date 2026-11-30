package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test

class VpnRecoveryAndLabelTest {
    @Test fun retriesEndAndLongHealthySessionsGetNewCrashBudget() {
        val waits = (0 until VpnReconnectPolicy.maxAttempts).map { requireNotNull(VpnReconnectPolicy.delayMs(it, 6L)) }
        assertTrue(waits.zipWithNext().all { (a, b) -> b > a })
        assertNull(VpnReconnectPolicy.delayMs(VpnReconnectPolicy.maxAttempts, 6L))
        assertEquals(3, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(3, 0L, 1_000_000L))
        assertEquals(3, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(3, 100L, 500L))
        assertEquals(0, SingBoxRecoveryPolicy.attemptsAfterHealthyPeriod(3, 100L,
            100L + SingBoxRecoveryPolicy.HEALTHY_RESET_MS))
        assertEquals(PhysicalHandoverPolicy.Decision.BOOTSTRAP,
            PhysicalHandoverPolicy.decide(true, false, "same-network", "same-network"))
        assertEquals(PhysicalHandoverPolicy.Decision.IGNORE,
            PhysicalHandoverPolicy.decide(false, false, "same-network", "same-network"))
    }

    @Test fun systemTileUsesRecognizableCountryWithoutBreakingUnicode() {
        assertEquals("🇩🇪 Германия", VpnServerLabel.short("Germany-TUIC-v5"))
        assertEquals("🇫🇮 Финляндия", VpnServerLabel.short("🇫🇮 FI – XHTTP"))
        assertEquals("Decoy", VpnServerLabel.short("Decoy"))
        val shortened = VpnServerLabel.short("🚀".repeat(30))
        assertEquals(24, shortened.codePointCount(0, shortened.length))
        assertTrue(shortened.endsWith("…"))
    }

    @Test fun compactTileOnlyUsesRecognizedCountryFromTheActiveShortLabel() {
        assertEquals("DE", VpnServerLabel.iconCountryCode(VpnServerLabel.short("Germany-TUIC-v5")))
        assertEquals("SE", VpnServerLabel.iconCountryCode(VpnServerLabel.short("Sweden-AnyTLS")))
        assertEquals("FI", VpnServerLabel.iconCountryCode("🇫🇮 Финляндия"))
        for (unknown in listOf("", "Phantom", "DE", "Decoy", "🇿🇿 Unknown", "🇪🇺 Europe", "🇩", "🚀🇩🇪")) {
            assertNull("Do not guess a country from '$unknown'", VpnServerLabel.iconCountryCode(unknown))
        }
    }

    @Test fun longSameNetworkOutageOnlyProbesLiveCoreWithBoundedFrequency() {
        for (attempt in listOf(4, 5, 100, Int.MAX_VALUE)) {
            assertNull("A stopped/crashing core must require manual retry after its finite budget",
                VpnReconnectPolicy.delayMs(attempt, 42L, liveCore = false))
            for (epoch in listOf(0L, 511L, Long.MAX_VALUE)) {
                val delay = requireNotNull(VpnReconnectPolicy.delayMs(attempt, epoch, liveCore = true))
                assertTrue(delay in 900_000L..900_511L)
            }
        }
        val probes = xyz.wraithnet.phantom.data.ConnectivityProbePlan.forConfig("{\"outbounds\":[]}")
        assertTrue("Primary egress proof has a finite HTTP budget",
            probes.sumOf { it.timeoutMs.toLong() + it.pauseBeforeMs } <= 13_000L)
        assertEquals(4, probes.size)
        val alternate = xyz.wraithnet.phantom.data.ConnectivityProbePlan.forEndpointCandidate("{\"outbounds\":[]}")
        assertEquals("A quiet tick may check only one alternate using two sites", 2, alternate.size)
        assertTrue(alternate.sumOf { it.timeoutMs.toLong() + it.pauseBeforeMs } <= 7_000L)
    }
}
