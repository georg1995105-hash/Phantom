package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class OtaSignaturesTest {
    private val official = setOf("86bc0b32349dec451d94ed402a1addc1ad3ec6084439cb8dc05aee88e5d8a4ca")
    private val foreign = setOf("a".repeat(64))

    @Test fun missingInformationNeverMeansMismatchOrPermissionToInstall() {
        assertEquals(OtaSignatures.Status.UNKNOWN, OtaSignatures.status(emptySet()))
        assertEquals(OtaSignatures.Status.OFFICIAL_KEY, OtaSignatures.status(official))
        assertEquals(OtaSignatures.Status.OTHER_KEY, OtaSignatures.status(foreign))
        assertEquals(OtaSignatures.Status.OTHER_KEY, OtaSignatures.status(foreign + official))
    }

    @Test fun retryUnreadableResultsButNeverOverrideAnotherKey() {
        fun read(first: () -> Set<String>?, retry: () -> Set<String>?) =
            OtaSignatures.read(first, retry) { it.isNotEmpty() }
        assertEquals(official, read({ emptySet() }, { official }))
        assertEquals(official, read({ error("provider unavailable") }, { official }))
        assertEquals(foreign, read({ foreign }, { throw AssertionError("foreign key ignored") }))
        assertNull(read({ null }, { null }))
        assertNull(read({ error("first") }, { error("second") }))
    }

    @Test fun recoverySurvivesLossOfDeltaMetadataAndIsSeparateFromVerifiedCache() {
        val release = PhantomRelease("0.3.63", "", "b".repeat(64), 10000, "")
        val withPatch = release.copy(delta = PhantomDeltaAsset("0.3.62", "", "a".repeat(64), 500))
        val names = PhantomUpdates.recoveryNames(release)
        assertEquals(names, PhantomUpdates.recoveryNames(withPatch))
        assertTrue(names.contains(PhantomUpdates.checkingName(release)))
        assertTrue(PhantomUpdates.checkingName(release).endsWith(".apk"))
        assertTrue(names.any { it.startsWith("delta-rebuilt-") && it.endsWith(".apk") })
        assertFalse(names.contains(PhantomUpdates.cacheName(release)))
    }
}
