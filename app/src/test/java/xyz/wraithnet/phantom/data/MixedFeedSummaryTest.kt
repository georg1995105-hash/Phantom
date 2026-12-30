package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class MixedFeedSummaryTest {
    @Test fun skippedLinksAreCountedWithoutDisclosingInputsOrCountingComments() {
        val summary = SubscriptionParser.ImportSummary()
        val feed = """#profile-title: Sample
            #announce: https://news.test
            vless://valid@one.test:443#First
            tuic://broken
            wg://secret@example.test
            ss://secret@two.test:443?plugin=obfs
            ss://test@two.test:443?%ZZ=1
        """.trimIndent()
        val result = SubscriptionParser.parseFeed(feed, null, false, summary)
        assertEquals(1, result.servers.size)
        assertEquals(2, summary.malformed)
        assertEquals(2, summary.unsupported)
        assertFalse(summary.message(1).contains("secret"))
        assertEquals("Подписка добавлена", SubscriptionParser.ImportSummary().message(1))
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionParser.parseFeed(feed, null, true)
        }
    }
}
