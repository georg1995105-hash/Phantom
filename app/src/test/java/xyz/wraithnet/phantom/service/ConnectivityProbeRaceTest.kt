package xyz.wraithnet.phantom.service

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.ConnectivityProbePlan
import java.io.IOException

class ConnectivityProbeRaceTest {
    private val first = ConnectivityProbePlan.Step("https://first.invalid/", 204, 4000)
    private val second = ConnectivityProbePlan.Step("https://second.invalid/", 204, 3000)

    @Test fun aBlockedPrimaryDoesNotHoldUpTheWorkingSecondaryAndIsCancelled() = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        val results = withTimeout(2000) {
            ConnectivityProbeRace.check(listOf(first, second)) { step ->
                if (step == first) try {
                    awaitCancellation()
                } finally { cancelled.complete(Unit) }
                else 17L
            }
        }
        assertEquals(17L, results.single().getOrThrow())
        assertTrue("Unused HTTPS request must be cancelled before returning", cancelled.isCompleted)
    }

    @Test fun fastPrimaryDoesNotSendAnUnnecessarySecondRequest() = runBlocking {
        var requested = 0
        val results = ConnectivityProbeRace.check(listOf(first, second)) { requested++; 1L }
        assertEquals(1, requested)
        assertEquals(1L, results.single().getOrThrow())
    }

    @Test fun independentlyCancelledProbeCannotLeaveTheCallerWaitingForAMissingResult() = runBlocking {
        val cancelled = CancellationException("cancelled probe fixture")
        val result = runCatching {
            withTimeout(2_000) {
                ConnectivityProbeRace.check(listOf(first, second)) { throw cancelled }
            }
        }
        val failure = result.exceptionOrNull()
        // Coroutine stack-trace recovery may copy the exception. Its type and
        // cause/message, rather than object identity, define cancellation.
        assertTrue("Expected probe cancellation, got $failure", failure is CancellationException)
        assertFalse("A missing child result must not wait for the caller timeout", failure is TimeoutCancellationException)
        assertEquals(cancelled.message, failure?.message)
    }

    @Test fun allFailedChecksRemainFailuresAndLaterRetryDelayIsPreserved() = runBlocking {
        val results = ConnectivityProbeRace.check(listOf(first, second)) { throw IOException("fixture") }
        assertEquals(2, results.size)
        assertTrue(results.all { it.isFailure })
        var called = false
        val job = launch {
            ConnectivityProbeRace.check(listOf(first.copy(pauseBeforeMs = 60_000))) { called = true; 1L }
        }
        yield()
        job.cancelAndJoin()
        assertFalse("Cancelled observer retry must not send a request", called)
    }
}
