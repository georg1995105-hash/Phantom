package xyz.wraithnet.phantom.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ColdVpnIntentTest {
    @Test fun oneUnavailableReadRecoversWithoutErasingTheOwnerChoice() = runBlocking {
        var calls = 0
        val pauses = mutableListOf<Long>()
        val r = readColdVpnIntent({ if (++calls == 1) error("temporary IPC") else "same-profile" },
            { true }, { pauses += it })
        assertEquals("same-profile", r.getOrThrow()); assertEquals(listOf(200L), pauses)
        assertEquals(2, calls)
    }

    @Test fun stoppedOrRevokedDuringWaitCannotBeRevived() = runBlocking {
        for (event in listOf("stop", "revoke")) {
            var stop = false; var revoke = false; var calls = 0
            val r = readColdVpnIntent<String>({ calls++; error("temporary IPC") },
                { !stop && !revoke }, { if (event == "stop") stop = true else revoke = true })
            assertTrue(r.isFailure); assertEquals(1, calls)
            assertEquals(false, requestedOnTeardown(revoke,false,false,known = stop))
        }
    }

    @Test fun persistentFailureIsBoundedAndNotUserStop() = runBlocking {
        var calls = 0; val waits = mutableListOf<Long>()
        val r = readColdVpnIntent<String>({ calls++; error("provider unavailable") }, { true }, { waits += it })
        assertTrue(r.isFailure); assertEquals(3, calls); assertEquals(listOf(200L,600L), waits)
        assertNull(requestedOnTeardown(false,false,false,false))
        assertEquals(false, requestedOnTeardown(false,false,false,true))
        assertNull(requestedOnTeardown(false,false,true,true))
        assertNull(requestedOnTeardown(false,true,false,true))
    }

    @Test fun authorizationFailureNeverRetries() = runBlocking {
        var calls = 0
        val r = readColdVpnIntent<String>({ calls++; throw SecurityException("not authorized") },
            { true }, { error("unexpected sleep") })
        assertTrue(r.exceptionOrNull() is SecurityException); assertEquals(1, calls)
    }

    @Test fun successfulFirstLookupNeverWaitsOrRetries() = runBlocking {
        var calls = 0
        val r = readColdVpnIntent({ calls++; false }, { true }, { error("unexpected sleep") })
        assertFalse(r.getOrThrow()); assertEquals(1, calls)
    }
}
