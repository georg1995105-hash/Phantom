package xyz.wraithnet.phantom.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OtaSignerAndroidTest {
    @Test fun archiveAndInstalledSignersMatchButDebugCannotAuthorizeOfficialOta() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = requireNotNull(OtaSignatures.installed(context))
        assertTrue(installed.signers.isNotEmpty())
        assertEquals(OtaSignatures.Status.OTHER_KEY, OtaSignatures.status(installed.signers))
        assertEquals(false, PhantomUpdates.hasOfficialSigningCertificate(context))
        val source = File(context.applicationInfo.sourceDir)
        val file = File.createTempFile("update-", ".checking.apk", context.cacheDir)
        try {
            source.copyTo(file, overwrite = true)
            val apk = requireNotNull(OtaSignatures.archive(context.packageManager, file))
            assertEquals(installed.info.packageName, apk.info.packageName)
            assertEquals(installed.signers, apk.signers)
            file.writeText("incomplete")
            assertTrue(OtaSignatures.archive(context.packageManager, file)?.signers.isNullOrEmpty())
        } finally { file.delete() }
    }
}
