package xyz.wraithnet.phantom.service

import org.junit.Assert.*
import org.junit.Test

class UpdateRecoveryTest {
    @Test fun onlyEarlierSessionOnSameBootCanResumeOnOpen() {
        fun allow(saved: Int, boot: Boolean = true) =
            UpdateRecovery.eligible(saved, 95, true, 10, 500, 300, boot)
        assertTrue(allow(94))
        assertFalse(allow(95))
        assertFalse(allow(96))
        assertFalse(allow(94, false))
    }

    @Test fun legacySessionMustPredateRecentInstallWhenBroadcastWasMissing() {
        fun allow(age: Long, knownBoot: Boolean = true) =
            UpdateRecovery.eligible(0, 95, true, 500, 2000000, age, knownBoot)
        assertTrue(allow(500))
        assertFalse(allow(500, false))
        assertFalse(allow(-1))
        assertFalse(allow(900001))
        assertFalse(UpdateRecovery.eligible(0, 95, true, 400, 500, 110, true))
        assertTrue(UpdateRecovery.eligible(0, 95, false, 400, 500, -1, false))
    }

    @Test fun teardownMustCoincideWithRecentPackageReplacement() {
        assertTrue(UpdateRecovery.endedAtUpdate(99000, 100000, 110000))
        assertTrue(UpdateRecovery.endedAtUpdate(101000, 100000, 110000))
        assertFalse(UpdateRecovery.endedAtUpdate(1000, 100000, 110000))
        assertFalse(UpdateRecovery.endedAtUpdate(0, 100000, 110000))
        assertFalse(UpdateRecovery.endedAtUpdate(99000, 100000, 1100000))
    }
}
