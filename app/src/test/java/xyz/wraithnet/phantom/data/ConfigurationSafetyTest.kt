package xyz.wraithnet.phantom.data

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConfigurationSafetyTest {
    private val link = "vless://00000000-0000-0000-0000-000000000001@example.org:443"

    @Test fun mergedBackupBudgetUsesTheSameByteLimitsAsItsWriter() {
        val budget = PhantomBackupArchive.Budget(2)
        budget.add(64L * 1024 * 1024)
        budget.add(64L * 1024 * 1024)
        assertThrows(IllegalArgumentException::class.java) { budget.add(1) }
        assertThrows(IllegalArgumentException::class.java) {
            PhantomBackupArchive.Budget(1).add(64L * 1024 * 1024 + 1)
        }
        assertThrows(IllegalArgumentException::class.java) { PhantomBackupArchive.Budget(20_001) }
        // Metadata is part of the aggregate; a 128 MiB payload alone cannot
        // consume space that its mandatory manifest also needs.
        val withManifest = PhantomBackupArchive.Budget(2)
        withManifest.add(1024)
        withManifest.add(64L * 1024 * 1024)
        assertThrows(IllegalArgumentException::class.java) { withManifest.add(64L * 1024 * 1024) }
    }

    @Test fun collectionBudgetCountsUtf8BytesAndKeepsLegacyDataExportable() {
        for (text in listOf("ascii", "Германия", "日本語", "🇩🇪", "\uD800")) {
            assertEquals(text.toByteArray(Charsets.UTF_8).size.toLong(), Utf8Size.of(text))
        }
        val records = listOf(SubscriptionParser.parse(link))
        CollectionBudget.requireMutation(emptyList(), records, CollectionBudget.MAX_SERIALIZED_BYTES, 0L)
        assertThrows(IllegalArgumentException::class.java) {
            CollectionBudget.requireMutation(emptyList(), records, CollectionBudget.MAX_SERIALIZED_BYTES + 1L, 0L)
        }
        // Existing larger collections are not erased or prevented from shrinking.
        CollectionBudget.requireMutation(records, records, 40L * 1024 * 1024, 41L * 1024 * 1024)
    }

    @Test fun unknownSecurityCannotSilentlyBecomePlaintext() {
        for (security in listOf("realty", "xtls", "unknown")) {
            val profile = SubscriptionParser.parse("$link?security=$security").servers.single()
            assertThrows(IllegalArgumentException::class.java) { XrayConfigBuilder.shareOutbound(profile) }
        }
        for ((query, expected) in listOf("" to "none", "?security=" to "none",
            "?security=none" to "none", "?security=tls" to "tls", "?security=reality" to "reality")) {
            val profile = SubscriptionParser.parse(link + query).servers.single()
            assertEquals(expected, XrayConfigBuilder.shareOutbound(profile)
                .getJSONObject("streamSettings").getString("security"))
        }
    }

    @Test fun rejectsDeepJsonBeforeRecursiveParsingIncludingEncodedVmess() {
        val nested = "[".repeat(JsonInputBudget.MAX_DEPTH + 1) + "0" + "]".repeat(JsonInputBudget.MAX_DEPTH + 1)
        assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse(nested) }
        val vmess = "vmess://" + Base64.getEncoder().encodeToString(nested.toByteArray())
        assertThrows(IllegalArgumentException::class.java) { ShareLinkCodec.vmess(vmess) }
        JsonInputBudget.validate("[".repeat(JsonInputBudget.MAX_DEPTH) + "0" + "]".repeat(JsonInputBudget.MAX_DEPTH))
        JsonInputBudget.validate(JSONObject().put("string", "[".repeat(1000) + "\\\"").toString())
    }

    @Test fun fullProviderConfigIsRetainedWithoutTruncatingLargeRoutes() {
        val domains = JSONArray((0 until 25_000).map { "domain:host$it.example.org" })
        val provider = JSONObject().put("remarks", "Large provider")
            .put("outbounds", JSONArray().put(JSONObject().put("tag", "proxy").put("protocol", "freedom")))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject().put("type", "field").put("domain", domains).put("outboundTag", "proxy"))))
        val saved = SubscriptionParser.parse(provider.toString()).servers.single()
        assertEquals(25_000, JSONObject(saved.raw).getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).getJSONArray("domain").length())
    }

    @Test fun subscriptionNodeBoundaryRejectsWholeImportWithoutTruncation() {
        assertEquals(5000, SubscriptionParser.parse((0 until 5000).joinToString("\n") { "$link#Node$it" }).servers.size)
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionParser.parse((0 until 5001).joinToString("\n") { "$link#Node$it" })
        }
    }

    @Test fun metadataRefreshKeepsOwnerNameWithoutCrossingSources() {
        val original = SubscriptionParser.parse(link).copy(source = "https://a.example/sub", accountTitle = "Account A")
        val response = DownloadedSubscription(link)
        assertEquals("Account A", SubscriptionMutations.downloaded(original, response, original.source, original).accountTitle)
        assertEquals("Account B", SubscriptionMutations.downloaded(original,
            response.copy(accountTitle = "Account B"), original.source, original).accountTitle)
        assertNull(SubscriptionMutations.downloaded(original, response, "https://b.example/sub", original).accountTitle)
    }

    @Test fun backupRoundTripsBeyondTheOldExportOnlyLimits() {
        fun item(index: Int) = JSONObject().put("id", "owner-$index").put("title", "Owner $index")
            .put("source", "https://example.org/$index").put("servers", JSONArray().put(
                JSONObject().put("id", "node-$index").put("name", "Node").put("scheme", "vless").put("raw", link)))
        val owners = JSONArray((0 until 201).map(::item))
        assertEquals(201, PhantomBackup.parse(PhantomBackup.encode(owners.toString(), JSONObject(), null)).count)
        val big = item(0).put("servers", JSONArray((0 until 5001).map { item(it).getJSONArray("servers").getJSONObject(0) }))
        assertEquals(5001, PhantomBackup.parse(PhantomBackup.encode(JSONArray().put(big).toString(), JSONObject(), null)).serverCount)
    }
}
