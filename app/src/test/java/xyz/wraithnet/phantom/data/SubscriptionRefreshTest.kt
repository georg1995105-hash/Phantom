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
        assertSame(cancellation, runCatching {
            SubscriptionRefresh.withBudget<Unit>(true) { throw cancellation }
        }.exceptionOrNull())
    }
}
