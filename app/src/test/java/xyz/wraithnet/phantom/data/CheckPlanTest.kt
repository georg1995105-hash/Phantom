package xyz.wraithnet.phantom.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CheckPlanTest {
    @Test fun neverInventAPath() {
        assertTrue(CheckPlan.steps(false, false).isEmpty())
        assertEquals(listOf(CheckPath.PROFILE, CheckPath.PROFILE),
            CheckPlan.steps(true, false).map { it.path })
        assertEquals(listOf(CheckPath.DIRECT, CheckPath.DIRECT),
            CheckPlan.steps(false, true).map { it.path })
        val both = CheckPlan.steps(true, true)
        assertEquals(4, both.size)
        for (pair in both.chunked(2)) {
            assertEquals(pair.first().target, pair.last().target)
            assertEquals(listOf(CheckPath.PROFILE, CheckPath.DIRECT), pair.map { it.path })
        }
    }

    @Test fun noFallbackAndNoFalseSuccess() = runBlocking {
        var requests = 0
        val results = CheckPlan.run(CheckPlan.steps(true, false), { true }, { _, _ -> }) {
            assertEquals(CheckPath.PROFILE, it.path)
            if (++requests == 1) throw IOException("offline")
            -1L
        }
        assertEquals(2, requests)
        assertTrue(results.all { it.millis == null })
    }

    @Test fun changingSessionInvalidatesResultsBeforeDirectRequest() = runBlocking {
        var connected = true
        var requests = 0
        try {
            CheckPlan.run(CheckPlan.steps(true, true), { connected }, { _, _ -> }) {
                requests++
                connected = false
                12L
            }
            fail("stale run")
        } catch (_: CheckInterrupted) {
            assertEquals(1, requests)
        }
    }

    @Test fun cancellationStopsTheSequence() = runBlocking {
        var requests = 0
        try {
            CheckPlan.run(CheckPlan.steps(true, true), { true }, { _, _ -> }) {
                requests++
                throw CancellationException("screen closed")
            }
            fail("cancel swallowed")
        } catch (_: CancellationException) {
            assertEquals(1, requests)
        }
    }

    @Test fun changeDuringProgressDoesNotSend() = runBlocking {
        var valid = true
        try {
            CheckPlan.run(CheckPlan.steps(false, true), { valid }, { _, _ -> valid = false }) {
                error("route changed")
            }
            fail("stale run")
        } catch (_: CheckInterrupted) {
            assertFalse(valid)
        }
    }

    @Test fun parentCancellationStopsPendingRequest() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var attempts = 0
        val job = launch {
            CheckPlan.run(CheckPlan.steps(true, true), { true }, { _, _ -> }) {
                attempts++
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertEquals(1, attempts)
    }

    @Test fun partialFailureKeepsOtherMeasurements() = runBlocking {
        val steps = CheckPlan.steps(true, true)
        val counts = mutableListOf<Int>()
        val readings = CheckPlan.run(steps, { true }, { _, partial -> counts += partial.size }) {
            if (it == steps.first()) null else 25L
        }
        assertEquals(listOf(0, 1, 2, 3), counts)
        assertEquals(listOf(null, 25L, 25L, 25L), readings.map { it.millis })
    }
}
