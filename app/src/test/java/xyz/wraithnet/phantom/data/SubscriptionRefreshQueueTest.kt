package xyz.wraithnet.phantom.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SubscriptionRefreshQueueTest {
    @Test fun delayedProviderDoesNotBlockAnotherOrLoseItsResultOnCancellation() = runBlocking {
        val queue = SubscriptionRefreshQueue()
        val saved = mutableListOf<String>()
        val hold = CompletableDeferred<Unit>()
        val slow = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.run("slow", true) { hold.await(); saved += "slow" }
        }
        assertFalse(queue.run("slow", false) { fail("duplicate download") })
        withTimeout(2000L) {
            assertTrue(queue.run("fast", true) { saved += "fast" })
            try {
                queue.run("broken", true) { throw java.io.IOException() }
                fail("failed downloads must not report success")
            } catch (_: java.io.IOException) { }
        }
        slow.cancelAndJoin()
        assertEquals(listOf("fast"), saved)
        assertTrue(queue.run("broken", true) {})
        assertTrue(queue.run("slow", false) {})
    }

    @Test fun automaticWorkIsBoundedAndCancellationReleasesQueuedOwner() = runBlocking {
        val queue = SubscriptionRefreshQueue(1)
        val hold = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { queue.run("a", true) { hold.await() } }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.run("b", true) { fail("exceeded background limit") }
        }
        assertTrue(queue.run("manual", false) {})
        assertTrue(queue.run("b", false) {})
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.run("c", true) { fail("cancelled request started") }
        }
        cancelled.cancelAndJoin()
        hold.complete(Unit)
        first.join()
        queued.join()
        assertTrue(queue.run("c", true) {})
    }
}
