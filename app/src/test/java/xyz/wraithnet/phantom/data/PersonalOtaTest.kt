package xyz.wraithnet.phantom.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PersonalOtaTest {
    private val digest = "f".repeat(64)
    private fun manifest() = JSONObject().put("version", "0.3.67").put("code", 94)
        .put("sha256", digest).put("size", 120000000).put("notes", "Fixture")

    @Test fun personalIsOptInAndCannotRedirect() {
        val r = PersonalOta.parse(manifest().put("url", "https://example.invalid").toString())
        assertEquals("https://phantom.veor.pro/personal-ota/beta/$digest.apk", r.downloadUrl)
        assertEquals(94L, requireNotNull(r.personalCode))
        assertTrue(r.isBeta && r.isPersonal)
        assertFalse(PhantomUpdates.channelAllows(r, UpdateChannel.STABLE))
        assertTrue(PhantomUpdates.channelAllows(r, UpdateChannel.BETA))
        assertNull(r.delta)
        assertTrue(PhantomUpdates.isNewer(r.version, "0.3.66"))
        assertFalse(PhantomUpdates.isNewer(r.version, "0.3.67"))
        assertEquals(86400000L, UpdatePromptPolicy.INTERVAL_MS)
    }

    @Test fun rejectMalformedCandidatesAndCredentials() {
        for ((key, value) in listOf("version" to "v0.3.67", "version" to "0.3.67-beta.1",
            "code" to 0, "sha256" to digest.drop(1), "sha256" to "../$digest",
            "size" to 1024, "size" to 262144000)) {
            assertThrows(IllegalArgumentException::class.java) {
                PersonalOta.parse(manifest().put(key, value).toString())
            }
        }
        assertTrue(PersonalOta.valid("b".repeat(32)))
        assertFalse(PersonalOta.valid("b".repeat(31)))
        assertFalse(PersonalOta.valid("b".repeat(32) + "\n"))
    }

    @Test fun channelIsFixedByTheInstalledPackage() {
        val personal = PersonalOta.parse(manifest().toString())
        val stable = PhantomRelease(personal.version, "https://example.invalid", digest, personal.sizeBytes, "")
        val standalone = xyz.wraithnet.phantom.BuildConfig.APPLICATION_ID.endsWith(".beta")
        assertEquals(standalone, PhantomUpdates.channelAllows(personal))
        assertEquals(!standalone, PhantomUpdates.channelAllows(stable))
        assertFalse(PhantomUpdates.channelAllows(personal.copy(
            downloadUrl = personal.downloadUrl.replace("/beta/", "/v1/")), UpdateChannel.BETA))
        assertFalse(PhantomUpdates.channelAllows(personal.copy(isBeta = false), UpdateChannel.STABLE))
        assertFalse(PhantomUpdates.channelAllows(personal.copy(personalCode = null), UpdateChannel.BETA))
    }
}
