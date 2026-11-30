package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test

class EndpointCandidatePolicyTest {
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
}
