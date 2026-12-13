package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class VpnResumeProfileTest {
    private val first = ServerProfile("shared", "FI", "vless", raw = "old")
    private val owner = Subscription("a", "One", "https://one.example", listOf(first))
    private val other = Subscription("b", "Two", "https://two.example", listOf(first))
    private val key = VpnResumeProfile.key(owner, first)

    @Test fun reloadsRefreshedEndpointButOnlyForTheRightOwnerAndServer() {
        val fresh = first.copy(raw = "new")
        val updated = owner.copy(servers = listOf(fresh))
        assertEquals(fresh, VpnResumeProfile.resolve(listOf(other, updated), first.raw, owner.id, key))
        assertNull(VpnResumeProfile.resolve(listOf(other), first.raw, owner.id, key))
        assertNull(VpnResumeProfile.resolve(listOf(owner.copy(source = "another")), first.raw, owner.id, key))
        assertNull(VpnResumeProfile.resolve(listOf(owner.copy(servers = listOf(first.copy(id = "changed")))),
            first.raw, owner.id, key))
    }

    @Test fun ambiguousOrDeletedLegacySnapshotNeverPicksADifferentSubscription() {
        assertNull(VpnResumeProfile.resolve(listOf(owner, other), first.raw, null, null))
        assertNull(VpnResumeProfile.resolve(emptyList(), first.raw, null, null))
        assertNull(VpnResumeProfile.resolve(listOf(owner), "stale", null, null))
        assertNull(VpnResumeProfile.resolve(listOf(owner), first.raw, owner.id, null))
        assertEquals(first, VpnResumeProfile.resolve(listOf(owner), first.raw, null, null))
        assertEquals(owner, VpnResumeProfile.match(listOf(other, owner), first.raw, owner to first)?.first)
    }

    @Test fun deletionStopsActualOwnerNotTheRejectedSelection() {
        assertFalse(VpnResumeProfile.shouldStopOnDelete("b","a","rawA","a","rawA",null))
        assertTrue(VpnResumeProfile.shouldStopOnDelete("a","a","rawA","a","rawA",null))
        assertTrue(VpnResumeProfile.shouldStopOnDelete("a",null,"rawA","a","rawA",null))
        assertTrue(VpnResumeProfile.shouldStopOnDelete("b",null,null,"a","rawA","b"))
        assertFalse(VpnResumeProfile.shouldStopOnDelete("a",null,null,"a","rawA","b"))
        assertFalse(VpnResumeProfile.shouldStopOnDelete("a","b","rawB","a","rawA",null))
    }
}
