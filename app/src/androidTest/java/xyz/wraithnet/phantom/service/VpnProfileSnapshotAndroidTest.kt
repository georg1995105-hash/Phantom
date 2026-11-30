package xyz.wraithnet.phantom.service

import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VpnProfileSnapshotAndroidTest {
    @Test fun largeImmutableProfilesUseOnlySmallBinderReferences() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (bytes in listOf(600_000, 1_500_000, 2_500_000)) {
            val secret = UUID.randomUUID().toString()
            val original = "{\"remarks\":\"$secret\",\"payload\":\"${"x".repeat(bytes)}\"}"
            val intent = VpnProfileSnapshotStore.startIntent(context, original)
            val reference = requireNotNull(intent.getStringExtra(PhantomVpnService.EXTRA_PROFILE_REF))
            val file = File(context.noBackupFilesDir, "vpn-profiles/$reference")
            try {
                assertNull(intent.getStringExtra(PhantomVpnService.EXTRA_PROFILE))
                val parcel = Parcel.obtain()
                try {
                    intent.writeToParcel(parcel, 0)
                    assertTrue("The command must remain small for a $bytes-byte profile", parcel.dataSize() < 4096)
                } finally { parcel.recycle() }
                assertEquals(original, VpnProfileSnapshotStore.read(context, reference))
                assertFalse("A durable snapshot must not contain credentials", file.readText().contains(secret))
                val replacement = original.replace(secret, UUID.randomUUID().toString())
                val next = VpnProfileSnapshotStore.save(context, replacement)
                try {
                    assertNotEquals(reference, next)
                    assertEquals("Updating a subscription must not mutate a pending command", original,
                        VpnProfileSnapshotStore.read(context, reference))
                } finally { File(context.noBackupFilesDir, "vpn-profiles/$next").delete() }
                file.writeText("encrypted:v1:damaged")
                assertThrows(Exception::class.java) { VpnProfileSnapshotStore.read(context, reference) }
            } finally { file.delete() }
        }
    }
}
