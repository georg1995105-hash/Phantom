package xyz.wraithnet.phantom.service
import org.junit.Assert.*
import org.junit.Test

class QuickTileCommandPolicyTest {
    @Test fun offAfterFailedStartRestartsWithOneTapAndRetainsRapidCancellation() {
        assertFalse(QuickTileCommandPolicy.shouldStop(true, true, false, false, failed = true))
        assertTrue(QuickTileCommandPolicy.shouldStop(true, true, false, false, failed = true, startPending = true))
        assertTrue(QuickTileCommandPolicy.shouldStop(true, true, true, false, failed = true))
    }

    @Test fun coldAndStaleStatesCannotDisableClick() {
        assertFalse(QuickTileCommandPolicy.displayedActive(false,true,true,true))
        assertFalse(QuickTileCommandPolicy.shouldStop(true,false,false,false))
        assertTrue(QuickTileCommandPolicy.displayedActive(true,false,true,false))
        assertTrue(QuickTileCommandPolicy.displayedActive(true,false,false,true))
        assertTrue(QuickTileCommandPolicy.shouldStop(false,false,true,false))
    }
    @Test fun rapidTapsAlternateDesiredStateEvenBeforeNativeTransition() {
        assertFalse(QuickTileCommandPolicy.shouldStop(false,true,false,false))
        assertTrue(QuickTileCommandPolicy.shouldStop(true,true,false,false))
        assertFalse(QuickTileCommandPolicy.shouldStop(false,true,true,true))
    }
}
