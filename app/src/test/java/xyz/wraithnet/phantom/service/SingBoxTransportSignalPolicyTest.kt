package xyz.wraithnet.phantom.service

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import xyz.wraithnet.phantom.data.SingBoxBridgeConfig

class SingBoxTransportSignalPolicyTest {
    private val failure = "connection: open connection to example.invalid:443 " +
        "using outbound/tuic[proxy]: open connection: timeout: no recent network activity"

    private fun livePolicy(): SingBoxTransportSignalPolicy = SingBoxTransportSignalPolicy().apply {
        assertFalse("The first log batch is historical", beginLiveBatch())
        assertTrue(beginLiveBatch())
    }

    @Test fun savedHistoryAndResetNeverBecomeFreshFailure() {
        val policy = SingBoxTransportSignalPolicy()
        assertFalse(policy.consume(2, failure, 0))
        assertFalse(policy.beginLiveBatch())
        assertTrue(policy.beginLiveBatch())
        assertTrue(policy.consume(2, failure, 0))
        policy.resetHistory()
        assertFalse(policy.consume(2, failure, 60_000))
        assertFalse(policy.beginLiveBatch())
        assertTrue(policy.beginLiveBatch())
        assertTrue(policy.consume(2, failure, 60_000))
    }

    @Test fun productionWarnLevelContainsErrorsWithoutDebug() {
        val raw = "tuic://11111111-1111-4111-8111-111111111111:fixture@node.invalid:443?sni=node.invalid"
        val config = JSONObject(SingBoxBridgeConfig.fromShareLink(raw, 23456, bridgePassword = "test-only"))
        assertEquals("warn", config.getJSONObject("log").getString("level"))
        val policy = livePolicy()
        assertFalse("Unfiltered native info/debug messages must be skipped before JNI string copy", policy.mayConsume(4, 1))
        assertFalse(policy.mayConsume(5, 1))
        assertTrue(policy.mayConsume(2, 1))
        assertTrue(policy.consume(2, failure, 1))
    }

    @Test fun timestampAndConnectionIdDoNotHideTheTypedTransportCause() {
        assertTrue(livePolicy().consume(2, "+0000 2026-11-30 \u001b[31m[123 15s]\u001b[0m $failure", 10))
        assertTrue(livePolicy().consume(2,
            "connection: listen packet connection using  using outbound/tuic[proxy]: open connection: timeout", 10))
    }

    @Test fun destinationOrAnotherOutboundFailureDoesNotStartNetworkChecks() {
        val policy = livePolicy()
        assertFalse(policy.consume(2, failure.replace("tuic[proxy]", "direct[direct]"), 10))
        assertFalse(policy.consume(2, failure.replace("tuic[proxy]", "tuic[other]"), 10))
        assertFalse(policy.consume(2, "connection: copy: remote closed stream", 10))
        assertFalse(policy.consume(2, "connection: open connection to example.invalid:443 using outbound/tuic[proxy]: connection refused", 10))
        assertFalse(policy.consume(2, failure.substringBefore("timeout:") + "context canceled", 10))
        assertFalse(policy.consume(2, failure.substringBefore("timeout:") + "operation was canceled", 10))
        assertFalse(policy.consume(3, failure, 10))
        assertFalse(policy.consume(2, "x".repeat(4097) + failure, 10))
        assertTrue(policy.consume(2, failure, 10))
    }

    @Test fun aBurstAndHistoryResetCannotRefillOneMinuteSignalBudget() {
        val policy = livePolicy()
        assertTrue(policy.consume(2, failure, 0))
        repeat(100) { assertFalse(policy.consume(2, failure, 59_999)) }
        policy.resetHistory()
        assertFalse(policy.beginLiveBatch())
        assertTrue(policy.beginLiveBatch())
        assertFalse(policy.consume(2, failure, 59_999))
        assertTrue(policy.consume(2, failure, 60_000))
        assertFalse(SingBoxTransportSignalPolicy.intervalElapsed(60_000, 59_999))
        assertTrue(SingBoxTransportSignalPolicy.intervalElapsed(60_000, 120_000))
    }
}
