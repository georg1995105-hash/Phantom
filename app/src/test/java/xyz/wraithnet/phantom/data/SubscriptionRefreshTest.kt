package xyz.wraithnet.phantom.data

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class SubscriptionRefreshTest {
    @Test fun manualTimeoutIsNotAParentCancellation() = runBlocking {
        val failure = runCatching {
            SubscriptionRefresh.withBudget<Unit>(true, 50L) { awaitCancellation() }
        }.exceptionOrNull()
        assertTrue(failure is SocketTimeoutException)
        assertNull(withTimeoutOrNull(50L) {
            SubscriptionRefresh.withBudget<Unit>(true) { awaitCancellation() }
        })
    }

    @Test fun backgroundKeepsItsOwnBudgetAndManualCancellationPropagates() = runBlocking {
        assertEquals(42, SubscriptionRefresh.withBudget(false, 0L) { 42 })
        val cancellation = CancellationException("stop")
        val failure = runCatching {
            SubscriptionRefresh.withBudget<Unit>(true) { throw cancellation }
        }.exceptionOrNull()
        // JVM coroutine stack-trace recovery may copy the exception with the original as its cause.
        assertEquals(cancellation.javaClass, failure?.javaClass)
        assertEquals(cancellation.message, failure?.message)
        if (failure !== cancellation) assertSame(cancellation, failure?.cause)
    }

    @Test fun manualCancellationPreservesCustomState() = runBlocking {
        // Recovery cannot safely copy an exception with additional state.
        val cancellation = object : CancellationException("stop") {
            val requestId = 42
        }
        val failure = runCatching {
            SubscriptionRefresh.withBudget<Unit>(true) { throw cancellation }
        }.exceptionOrNull()
        assertSame(cancellation, failure)
    }
}
