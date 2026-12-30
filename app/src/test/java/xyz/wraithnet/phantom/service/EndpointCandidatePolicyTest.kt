package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.TrafficBytes

class EndpointCandidatePolicyTest {
    @Test fun replacementRequiresRepeatedFailureAndQuietTrafficAfterBothProbes() {
        val start = TrafficBytes(42, 23)
        val failure = Result.failure<Long>(java.net.SocketTimeoutException())
        val bothFailed = listOf(failure, failure)
        val mixed = listOf(failure, Result.success(123L))
        assertFalse(EndpointCandidatePolicy.mayReplace(mixed, false, start, start))
        assertFalse(EndpointCandidatePolicy.mayReplace(mixed.reversed(), false, start, start))
        assertFalse(EndpointCandidatePolicy.mayReplace(listOf(failure), false, start, start))
        assertFalse(EndpointCandidatePolicy.mayReplace(bothFailed, true, start, start))
        assertFalse(EndpointCandidatePolicy.mayReplace(bothFailed, false, null, null))
        assertFalse(EndpointCandidatePolicy.mayReplace(bothFailed, false, start, start.copy(upload = 24)))
        assertFalse(EndpointCandidatePolicy.mayReplace(bothFailed, false, start, start.copy(download = 43)))
        assertTrue(EndpointCandidatePolicy.mayReplace(bothFailed, false, start, start.copy()))
    }

    @Test fun blackholedFirstAIsNotRetriedBeforeAlternative() {
        assertEquals(listOf("127.0.0.1", "127.0.0.2"),
            EndpointCandidatePolicy.ordered(listOf("127.0.0.2", "127.0.0.1")))
    }

    @Test fun ipv6IsIncludedEvenWhenManyARecordsPrecedeIt() {
        val addresses = (1..8).map { "192.0.2.$it" } + listOf("2001:db8::1", "2001:db8::2")
        val candidates = EndpointCandidatePolicy.remaining(addresses, emptySet(), null)
        assertEquals(4, candidates.size)
        assertTrue(candidates.any { ':' in it })
        assertTrue(candidates.any { ':' !in it })
        assertEquals("2001:db8::1", candidates[1])
    }

    @Test fun singleFailedAOffersAvailableAaaaFirst() {
        assertEquals(listOf("2001:db8::1", "192.0.2.1"),
            EndpointCandidatePolicy.ordered(listOf("192.0.2.1", "2001:db8::1")))
    }

    @Test fun budgetIsSharedAcrossAllFailedProofsInOneNetworkEpoch() {
        val addresses = (1..8).map { "192.0.2.$it" }
        val attempted = linkedSetOf("192.0.2.2", "192.0.2.3", "192.0.2.4")
        assertEquals(1, EndpointCandidatePolicy.remaining(addresses, attempted, "192.0.2.1").size)
        attempted += "192.0.2.5"
        assertTrue(EndpointCandidatePolicy.remaining(addresses, attempted, null).isEmpty())
        assertEquals(4, EndpointCandidatePolicy.remaining(addresses, emptySet(), null).size)
    }

    @Test fun duplicatesAndCurrentlyWorkingPinAreNeverProbedAgain() {
        assertEquals(listOf("192.0.2.3"), EndpointCandidatePolicy.remaining(
            listOf("192.0.2.1", "192.0.2.1", "192.0.2.2", "192.0.2.3"),
            setOf("192.0.2.2"), "192.0.2.1"))
    }

    @Test fun quietTickRevisitsFormerlyFailedAddressWithoutResettingFastBudget() {
        val addresses = (1..4).map { "192.0.2.$it" }
        val exhausted = addresses.toSet()
        assertTrue(EndpointCandidatePolicy.remaining(addresses, exhausted, addresses[0]).isEmpty())
        var previous: String? = null
        val ticks = (1..4).map {
            EndpointCandidatePolicy.nextQuiet(addresses, addresses[0], previous).also { previous = it }
        }
        assertEquals(listOf("192.0.2.2", "192.0.2.3", "192.0.2.4", "192.0.2.2"), ticks)
        assertTrue("A quiet probe must not replenish the fast burst",
            EndpointCandidatePolicy.remaining(addresses, exhausted, addresses[0]).isEmpty())
    }

    @Test fun quietDnsRefreshUsesNewAddressesAndNeverReprobesActivePin() {
        assertEquals("2001:db8::2", EndpointCandidatePolicy.nextQuiet(
            listOf("192.0.2.1", "2001:db8::2"), "192.0.2.1", "192.0.2.99"))
        assertNull(EndpointCandidatePolicy.nextQuiet(emptyList(), "192.0.2.1", null))
        assertNull(EndpointCandidatePolicy.nextQuiet(listOf("192.0.2.1"), "192.0.2.1", null))
    }
}
