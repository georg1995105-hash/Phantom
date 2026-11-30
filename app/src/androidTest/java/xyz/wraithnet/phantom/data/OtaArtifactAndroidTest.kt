package xyz.wraithnet.phantom.data

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.BuildConfig

/**
 * Targeted artifact proof, separate from the ordinary instrumentation suite.
 * Host CI supplies three verified release bases and real PHDELTA1 patches.
 * No release URL, signing check or production path is overridden for this test.
 */
@RunWith(AndroidJUnit4::class)
class OtaArtifactAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val fixtureRoot = "/data/local/tmp/phantom-ota-proof"
    private val hashPattern = Regex("[a-f0-9]{64}")

    private fun millis(start: Long) = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L
    private fun hash(file: File) = PhantomDelta.sha256(file).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun expectedHash(value: String): String = value.also {
        require(hashPattern.matches(it)) { "Fixture hash must be lowercase SHA-256" }
    }

    private fun fixture(name: String): ParcelFileDescriptor.AutoCloseInputStream {
        // Names are generated from the checked array index, never from manifest paths.
        require(name == "manifest.json" || Regex("base-[0-2]\\.apk|patch-[0-2]\\.phdelta").matches(name))
        return ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cat $fixtureRoot/$name"))
    }

    private fun copyFixture(name: String, target: File, expectedBytes: Long) {
        require(expectedBytes in 1..250L * 1024 * 1024)
        fixture(name).use { source ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(128 * 1024)
                var copied = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    copied += count
                    require(copied <= expectedBytes) { "Fixture exceeds its declared size" }
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
                assertEquals("Fixture copy was truncated: $name", expectedBytes, copied)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyArchiveIdentity(apk: File, certificateSha256: String) {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val archive = requireNotNull(context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)) {
            "Android cannot read the reconstructed APK"
        }
        assertEquals("APK package changed", "xyz.wraithnet.phantom", archive.packageName)
        val code = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        assertEquals("Fixture is not this candidate's version", BuildConfig.VERSION_CODE.toLong(), code)
        val signers = if (Build.VERSION.SDK_INT >= 28) archive.signingInfo?.apkContentsSigners
            else archive.signatures
        val actual = signers.orEmpty().map {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex()
        }.toSet()
        assertEquals("Reconstructed APK certificate differs from the host-verified target",
            setOf(certificateSha256), actual)
    }

    private fun rejectsCorruptBase(base: File, patch: File, target: File,
        expectedTargetHash: String, expectedTargetBytes: Long, expectedBaseHash: String) {
        val offset = base.length() / 2
        val original = RandomAccessFile(base, "rw").use { file ->
            file.seek(offset)
            val value = file.readUnsignedByte()
            file.seek(offset)
            file.writeByte(value xor 1)
            file.fd.sync()
            value
        }
        try {
            try {
                PhantomDelta.reconstruct(base, patch, target, expectedTargetHash, expectedTargetBytes)
                fail("A different same-size base must be rejected before reconstruction")
            } catch (error: IllegalArgumentException) {
                assertEquals("Failure must come from the production base SHA check",
                    "Установленная версия отличается от исходной", error.message)
            }
            assertFalse("Rejected delta must not publish an APK", target.exists())
            assertFalse("Rejected delta must remove its temporary output",
                File(target.parentFile, target.name + ".rebuild").exists())
        } finally {
            RandomAccessFile(base, "rw").use { file ->
                file.seek(offset)
                file.writeByte(original)
                file.fd.sync()
            }
        }
        assertEquals("Fault injection must preserve the original base", expectedBaseHash, hash(base))
    }

    private fun report(result: JSONObject) {
        val line = "PHANTOM_OTA_ARTIFACT $result"
        Log.i("PhantomOtaProof", line)
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$line\n") })
    }

    @Test fun restoresRealApksFromThreeSupportedReleaseBases() {
        val root = InstrumentationRegistry.getArguments().getString("otaProofRoot")
        assumeTrue("Run the targeted OTA artifact job with host fixtures", root != null)
        require(root == fixtureRoot) { "Unexpected OTA fixture directory" }
        val manifest = fixture("manifest.json").use {
            JSONObject(PhantomHttp.readUtf8Limited(it, 64 * 1024))
        }
        require(manifest.getInt("schema") == 1)
        val scope = manifest.getString("scope")
        require(scope in setOf("ci-temp-signed", "official-signed"))
        val targetHash = expectedHash(manifest.getString("target_sha256"))
        val certificate = expectedHash(manifest.getString("target_certificate_sha256"))
        val targetBytes = manifest.getLong("target_bytes")
        require(targetBytes in 1025..250L * 1024 * 1024)
        val bases = manifest.getJSONArray("bases")
        assertEquals("Proof must cover the three supported previous releases", 3, bases.length())
        val working = File(context.cacheDir, "ota-artifact-${UUID.randomUUID()}")
        check(working.mkdirs())
        try {
            repeat(bases.length()) { index ->
                val record = bases.getJSONObject(index)
                val tag = record.getString("tag")
                require(Regex("v[0-9]+\\.[0-9]+\\.[0-9]+").matches(tag))
                val baseHash = expectedHash(record.getString("base_sha256"))
                val patchHash = expectedHash(record.getString("patch_sha256"))
                val baseBytes = record.getLong("base_bytes")
                val patchBytes = record.getLong("patch_bytes")
                val base = File(working, "base.apk")
                val patch = File(working, "update.phdelta")
                val target = File(working, "restored.apk")
                val rejected = File(working, "rejected.apk")
                try {
                    val copyStart = SystemClock.elapsedRealtimeNanos()
                    copyFixture("base-$index.apk", base, baseBytes)
                    copyFixture("patch-$index.phdelta", patch, patchBytes)
                    val copyMs = millis(copyStart)
                    val inputHashStart = SystemClock.elapsedRealtimeNanos()
                    assertEquals("Base fixture differs from the supported release", baseHash, hash(base))
                    assertEquals("Patch fixture SHA mismatch", patchHash, hash(patch))
                    val inputHashMs = millis(inputHashStart)
                    val reconstructStart = SystemClock.elapsedRealtimeNanos()
                    PhantomDelta.reconstruct(base, patch, target, targetHash, targetBytes)
                    val reconstructMs = millis(reconstructStart)
                    assertEquals(targetBytes, target.length())
                    val outputHashStart = SystemClock.elapsedRealtimeNanos()
                    assertEquals("Reconstructed APK must be byte-identical", targetHash, hash(target))
                    val outputHashMs = millis(outputHashStart)
                    val identityStart = SystemClock.elapsedRealtimeNanos()
                    verifyArchiveIdentity(target, certificate)
                    val identityMs = millis(identityStart)
                    assertEquals("Reconstruction mutated the base APK", baseHash, hash(base))
                    assertEquals("Reconstruction mutated the patch", patchHash, hash(patch))
                    if (index == 0) rejectsCorruptBase(base, patch, rejected,
                        targetHash, targetBytes, baseHash)
                    report(JSONObject().put("scope", scope).put("base_tag", tag)
                        .put("target_sha256", targetHash).put("target_certificate_sha256", certificate)
                        .put("target_bytes", targetBytes).put("base_bytes", baseBytes)
                        .put("patch_bytes", patchBytes).put("fixture_copy_ms", copyMs)
                        .put("fixture_hash_ms", inputHashMs)
                        .put("reconstruct_including_builtin_hashes_ms", reconstructMs)
                        .put("independent_target_hash_ms", outputHashMs)
                        .put("android_archive_identity_ms", identityMs)
                        .put("base_and_patch_preserved", true)
                        .put("corrupt_base_check", if (index == 0) "passed" else "not_repeated")
                        .put("device_api", Build.VERSION.SDK_INT)
                        .put("device_abis", org.json.JSONArray(Build.SUPPORTED_ABIS.toList())))
                } finally {
                    listOf(base, patch, target, rejected, File(working, "restored.apk.rebuild"),
                        File(working, "rejected.apk.rebuild")).forEach { it.delete() }
                }
            }
        } finally { working.deleteRecursively() }
    }
}
