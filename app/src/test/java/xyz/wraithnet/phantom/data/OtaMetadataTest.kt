package xyz.wraithnet.phantom.data

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OtaMetadataTest {
    @Test fun compactCacheKeepsSelectionAndDeltaWithLessMetadata() {
        val prefix = "https://github.com/georg1995105-hash/Phantom/releases/download/v0.3.48/"
        fun asset(name: String, size: Long) = JSONObject().put("name", name).put("state", "uploaded")
            .put("size", size).put("digest", "sha256:" + "a".repeat(64))
            .put("browser_download_url", prefix + name).put("uploader", JSONObject().put("irrelevant", "x".repeat(6000)))
        val release = JSONObject().put("tag_name", "v0.3.48").put("draft", false).put("prerelease", false)
            .put("body", "release notes ".repeat(2000)).put("assets", JSONArray()
                .put(asset(PhantomUpdates.UNIVERSAL_APK, 10_000_000))
                .put(asset("phantom-delta-from-v0.3.47.apkdelta", 100_000)))
        val original = JSONArray().put(release)
        val compact = PhantomUpdates.compactMetadata(original)
        assertEquals(PhantomUpdates.findAvailableRelease(original, "0.3.47", UpdateChannel.STABLE,
            listOf(PhantomUpdates.UNIVERSAL_APK)), PhantomUpdates.findAvailableRelease(compact,
            "0.3.47", UpdateChannel.STABLE, listOf(PhantomUpdates.UNIVERSAL_APK)))
        assertTrue(compact.toString().length < original.toString().length / 10)
        assertFalse(compact.toString().contains("uploader"))
    }

    @Test fun cacheRejectsMissingReleaseStateInsteadOfGuessingPublishedStable() {
        val item = JSONObject().put("tag_name", "v0.3.48").put("assets", JSONArray())
        assertThrows(IllegalArgumentException::class.java) {
            PhantomUpdates.compactMetadata(JSONArray().put(item))
        }
    }

    @Test fun staticGithubReleaseManifestKeepsVerifiedFullAndDeltaReferences() {
        val tag = "v0.3.56"
        val base = "https://github.com/georg1995105-hash/Phantom/releases/download/$tag/"
        fun asset(name: String, size: Long, hash: Char) = JSONObject()
            .put("name", name).put("state", "uploaded")
            .put("size", size).put("digest", "sha256:" + hash.toString().repeat(64))
            .put("browser_download_url", base + name)
        val metadata = JSONObject().put("tag_name", tag).put("draft", false)
            .put("prerelease", false).put("body", "test release")
            .put("assets", JSONArray().put(asset(PhantomUpdates.UNIVERSAL_APK, 100000000, 'a'))
                .put(asset("phantom-delta-from-v0.3.55.apkdelta", 2000000, 'b')))
        val parsed = PhantomUpdates.compactMetadata(JSONArray().put(metadata))
        val update = PhantomUpdates.findAvailableRelease(parsed, "0.3.55", UpdateChannel.STABLE,
            listOf(PhantomUpdates.UNIVERSAL_APK))
        assertNotNull(update)
        assertEquals("0.3.56", update!!.version)
        assertEquals(base + PhantomUpdates.UNIVERSAL_APK, update.downloadUrl)
        assertEquals("a".repeat(64), update.sha256)
        assertEquals("0.3.55", update.delta?.fromVersion)
        assertEquals("b".repeat(64), update.delta?.sha256)
        assertNull(PhantomUpdates.findAvailableRelease(parsed, "0.3.56", UpdateChannel.STABLE,
            listOf(PhantomUpdates.UNIVERSAL_APK)))
        assertTrue(PhantomUpdates.STABLE_METADATA_URL.endsWith("/releases/latest/download/phantom-ota-metadata.json"))
    }

    @Test fun incompleteNewerReleaseCannotBeReportedAsCurrent() {
        val tag = "v0.3.64"
        val file = PhantomUpdates.UNIVERSAL_APK
        val base = "https://github.com/georg1995105-hash/Phantom/releases/download/$tag/"
        val apk = JSONObject().put("name", file).put("state", "uploaded")
            .put("size", 120_000_000).put("browser_download_url", base + file)
        val assets = JSONArray()
        val entry = JSONObject().put("tag_name", tag).put("draft", false)
            .put("prerelease", false).put("assets", assets)
        fun check(installed: String = "0.3.63") = PhantomUpdates.checkedRelease(
            PhantomUpdates.compactMetadata(JSONArray().put(entry)), installed,
            UpdateChannel.STABLE, listOf(file))
        assertThrows(IOException::class.java) { check() } // empty upload
        assets.put(apk)
        assertThrows(IOException::class.java) { check() } // missing SHA
        apk.put("digest", "sha256:" + "a".repeat(64)).put("state", "starter")
        assertThrows(IOException::class.java) { check() }
        apk.put("state", "uploaded").put("browser_download_url", base.replace(tag, "v0.3.63") + file)
        assertThrows(IOException::class.java) { check() }
        apk.put("browser_download_url", base + file)
        assertEquals("0.3.64", check()?.version)
        assertNull(check("0.3.64"))
        assertNull(check("0.3.65-beta.1"))
        assertThrows(IOException::class.java) { check("") }
        entry.put("draft", true)
        assertThrows(IOException::class.java) { check() }
    }

    @Test fun manualRecoveryDoesNotDependOnGithubAvailability() {
        assertEquals("https://phantom.veor.pro/download/phantom-universal-release.apk",
            PhantomUpdates.STABLE_MIRROR_URL)
    }

    @Test fun checkFailureDistinguishesGithubLimitsAndRealNetworkErrors() {
        for (code in listOf(403, 429)) {
            val limited = PhantomHttp.HttpStatusException(code)
            assertTrue(PhantomUpdates.isRateLimited(limited))
            assertTrue(PhantomUpdates.checkErrorMessage(limited).contains("HTTP $code"))
            assertFalse(PhantomUpdates.checkErrorMessage(limited).contains("Проверьте соединение"))
        }
        val serverDown = PhantomHttp.HttpStatusException(503)
        assertFalse(PhantomUpdates.isRateLimited(serverDown))
        assertTrue(PhantomUpdates.checkErrorMessage(serverDown).contains("HTTP 503"))
        val offline = PhantomHttp.Failure("Нет доступа к интернету", IOException("DNS failed"))
        assertFalse(PhantomUpdates.isRateLimited(offline))
        assertEquals("Нет доступа к интернету", PhantomUpdates.checkErrorMessage(offline))
    }

    @Test fun storageFailuresNeverBecomeNetworkRetryLoops() {
        val full = IOException("write failed: ENOSPC (No space left on device)")
        assertFalse(PhantomUpdates.retryDeltaAfter(full))
        assertFalse(PhantomUpdates.transientUpdateFailure(full))
        assertFalse(PhantomUpdates.retryDeltaAfter(OtaStorageBudget.InsufficientSpace(100, 10)))
        for (failure in listOf(FileSystemException(java.io.File("verified.apk"), reason = "rename failed"),
            java.io.SyncFailedException("sync failed"), java.io.FileNotFoundException("Permission denied"))) {
            assertFalse(PhantomUpdates.retryDeltaAfter(failure))
            assertFalse(PhantomUpdates.transientUpdateFailure(failure))
        }
    }
}
