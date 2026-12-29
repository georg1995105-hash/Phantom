package xyz.wraithnet.phantom.service

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VpnCommandDispatchTest {
    @Test fun nullDispatchTriggersTheSameFailurePathAsARejectedServiceStart() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val command = Intent(app, PhantomVpnService::class.java).setAction(PhantomVpnService.ACTION_TILE_TOGGLE)
        var calls = 0
        val context = object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent): ComponentName? {
                assertSame(command, service)
                return when (++calls) {
                    1 -> null
                    2 -> throw SecurityException()
                    else -> service.component
                }
            }
        }
        assertThrows(IllegalStateException::class.java) { startVpnCommand(context, command) }
        assertThrows(SecurityException::class.java) { startVpnCommand(context, command) }
        startVpnCommand(context, command)
        assertEquals(3, calls)
    }
}
