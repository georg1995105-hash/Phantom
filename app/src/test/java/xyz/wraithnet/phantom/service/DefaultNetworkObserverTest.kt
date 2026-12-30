package xyz.wraithnet.phantom.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DefaultNetworkObserverTest {
    @Test fun bootWithoutNetworkRecoversEvenIfCallbackIsNotReplayed() = runBlocking {
        var attempts = 0
        var online = false
        var recovered = false
        observeDefaultNetwork(
            register = { if (++attempts == 1) error("unavailable") else online = true },
            current = { true }, signal = { recovered = online },
            unavailable = { fail() }, wait = { assertEquals(1_000L, it) })
        assertTrue(recovered)
        assertEquals(2, attempts)
    }

    @Test fun persistentFailureUsesPassiveSignalsAndReportsOnlyOnce() = runBlocking {
        var attempts = 0
        var signals = 0
        var warnings = 0
        val delays = mutableListOf<Long>()
        observeDefaultNetwork(
            register = { if (++attempts < 6) error("unavailable") },
            current = { true }, signal = { signals++ }, unavailable = { warnings++ },
            wait = { delays += it })
        assertEquals(6, attempts)
        assertEquals(1, warnings)
        assertEquals(listOf(1_000L, 4_000L, 15_000L) + List(20) { 30_000L }, delays)
        assertEquals(24, signals)
    }

    @Test fun destructionOrRevocationCannotRearmTheObserver() = runBlocking {
        for (limit in listOf(1, 4)) {
            var attempts = 0
            var alive = true
            observeDefaultNetwork(
                register = { attempts++; error("unavailable") },
                current = { alive }, signal = { assertTrue(alive) }, unavailable = {},
                wait = { if (attempts == limit) alive = false })
            assertEquals(limit, attempts)
        }
    }

    @Test fun ordinaryRegistrationUsesOnlyAndroidCallbacks() = runBlocking {
        var attempts = 0
        observeDefaultNetwork(register = { attempts++ }, current = { true },
            signal = { fail() }, unavailable = { fail() }, wait = { fail() })
        assertEquals(1, attempts)
    }
}
