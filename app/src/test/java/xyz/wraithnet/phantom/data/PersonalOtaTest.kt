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
        val channel = if (xyz.wraithnet.phantom.BuildConfig.APPLICATION_ID.endsWith(".beta")) "beta" else "v1"
        assertEquals("https://phantom.veor.pro/personal-ota/$channel/$digest.apk", r.downloadUrl)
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

    @Test fun chooseNewestAndPreferStableOnTie() {
        val p = PersonalOta.parse(manifest().toString())
        val stable = PhantomRelease(p.version, "https://example.invalid", digest, p.sizeBytes, "")
        assertSame(p, PersonalOta.prefer(p, null))
        assertSame(p, PersonalOta.prefer(p, stable.copy(version = "0.3.66")))
        assertSame(stable, PersonalOta.prefer(p, stable))
        assertFalse(PersonalOta.prefer(p, stable.copy(version = "0.3.68")).isPersonal)
    }
}
