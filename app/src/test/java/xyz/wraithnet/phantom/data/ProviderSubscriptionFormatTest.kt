package xyz.wraithnet.phantom.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class ProviderSubscriptionFormatTest {
    private fun config(name: String) = JSONObject("""{
        "remarks":"$name",
        "inbounds":[{"tag":"client","protocol":"socks","port":1080}],
        "outbounds":[{"tag":"pool-a","protocol":"vless","settings":{"vnext":[{
            "address":"192.0.2.1","port":443,"users":[{"id":"00000000-0000-4000-8000-000000000001"}]}]}},
            {"tag":"pool-b","protocol":"vless"},{"tag":"block","protocol":"blackhole"}],
        "routing":{"balancers":[{"tag":"auto","selector":["pool-"]}],
            "rules":[{"type":"field","network":"tcp,udp","balancerTag":"auto"}]},
        "burstObservatory":{"subjectSelector":["pool-"]},
        "dns":{"servers":["1.1.1.1"]}
    }""")

    @Test fun thirdPartyBalancersDnsAndRoutesSurviveNegotiationAndTunAdaptation() {
        val original = config("Automatic")
        val body = JSONArray().put(original).toString()
        val result = ProviderSubscriptionFormat.matchingJson(body, listOf("Automatic"))!!
        val profile = SubscriptionParser.parse(result).servers.single()
        assertEquals("xray", profile.scheme)
        val adapted = JSONObject(XrayConfigBuilder.build(profile))
        for (field in listOf("outbounds", "routing", "dns", "burstObservatory")) {
            assertEquals(field, original.get(field).toString(), adapted.get(field).toString())
        }
    }

    @Test fun providerWrappersSingleObjectsAndBase64JsonAreAccepted() {
        val original = config("A")
        val array = JSONArray().put(original)
        val forms = listOf(original.toString(), JSONObject().put("configs", array).toString(),
            JSONObject().put("servers", array).toString(),
            Base64.getEncoder().encodeToString(array.toString().toByteArray()))
        for (body in forms) {
            val result = ProviderSubscriptionFormat.matchingJson(body, listOf("A"))!!
            assertEquals(original.toString(), JSONObject(SubscriptionParser.parse(result).servers.single().raw).toString())
        }
    }

    @Test fun alternateEndpointOrderFollowsTheOriginalSubscriptionWithoutDroppingProfiles() {
        val result = ProviderSubscriptionFormat.matchingJson(
            JSONArray().put(config("B")).put(config("A")).toString(), listOf("A", "B"))!!
        assertEquals(listOf("A", "B"), SubscriptionParser.parse(result).servers.map { it.name })
        assertNull(ProviderSubscriptionFormat.matchingJson(
            JSONArray().put(config("A")).put(config("A")).toString(), listOf("A", "B")))
        assertNull(ProviderSubscriptionFormat.matchingJson(
            JSONArray().put(config("A")).toString(), listOf("A", "B")))
    }

    @Test fun errorObjectsEmptyOutboundsAndSingBoxJsonAreRejectedBeforeSaving() {
        for (body in listOf("""{"error":"expired"}""", """{"message":"sign in"}""",
            """{"outbounds":[]}""", """{"outbounds":[{"type":"tuic"}]}""",
            """[{"remarks":"A","outbounds":[{}]}]""")) {
            assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse(body) }
            assertNull(ProviderSubscriptionFormat.matchingJson(body, listOf("A")))
        }
    }

    @Test fun rawXrayOutboundUsesJsonEngineAndBomWhitespaceIsAccepted() {
        val body = """{"protocol":"vless","settings":{"vnext":[]}}"""
        assertEquals("xray", SubscriptionParser.parse("\uFEFF \n$body").servers.single().scheme)
        val array = JSONArray().put(config("A")).toString()
        assertNotNull(ProviderSubscriptionFormat.matchingJson("\uFEFF \n$array", listOf("A")))
    }

    @Test fun structurallyValidUnsupportedTransportIsRejectedByPreflight() {
        val body = """{"remarks":"Rejected provider","outbounds":[{"protocol":"vless",
            "streamSettings":{"network":"quic"}}]}"""
        val imported = SubscriptionParser.parse(body).servers.single()
        assertEquals("xray", imported.scheme)
        assertThrows(IllegalArgumentException::class.java) { XrayConfigBuilder.build(imported) }
    }

    @Test fun genericProviderSavedJsonCannotDowngradeToLinksRegardlessOfUrlShape() {
        val saved = SubscriptionParser.parse(config("A").toString())
        val links = SubscriptionParser.parse("vless://id@192.0.2.1:443#A").servers
        for (source in listOf("https://other.example/", "https://other.example/sub/json", "http://other.example/sub")) {
            assertThrows(IllegalArgumentException::class.java) {
                ProviderSubscriptionFormat.requirePreserved(saved.copy(source = source), links)
            }
        }
        ProviderSubscriptionFormat.requirePreserved(saved, saved.servers)
        ProviderSubscriptionFormat.requirePreserved(null, links)
    }

    @Test fun mixedRefreshKeepsEachJsonProfileIncludingDuplicateNames() {
        val link = "vless://id@192.0.2.1:443#FI"
        fun feed(vararg rows: Any) = SubscriptionParser.parse(
            rows.fold(JSONArray()) { array, row -> array.put(row) }.toString())
        val saved = feed(config("DE"), link, config("DE"))
        ProviderSubscriptionFormat.requirePreserved(saved, saved.servers)
        val rotated = config("DE").put("dns", JSONObject().put("servers", JSONArray().put("8.8.8.8")))
        ProviderSubscriptionFormat.requirePreserved(saved, feed(link, rotated, config("DE")).servers)
        for (next in listOf(feed(link), feed(config("DE"), link), feed(config("DE"), config("US"), link))) {
            assertThrows(IllegalArgumentException::class.java) {
                ProviderSubscriptionFormat.requirePreserved(saved, next.servers)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProviderSubscriptionFormat.requirePreserved(feed(config("DE")), saved.servers)
        }
    }

    @Test fun allJsonUpdateAndNegotiationMustRetainSavedMixedJsonProfiles() {
        val link = "vless://id@192.0.2.1:443#FI"
        val saved = SubscriptionParser.parse(JSONArray().put(config("DE")).put(link).toString())
        val removed = JSONArray().put(config("US")).toString()
        assertThrows(IllegalArgumentException::class.java) {
            ProviderSubscriptionFormat.requirePreserved(saved, SubscriptionParser.parse(removed).servers)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SubscriptionFetcher.matchingProviderJson(removed, listOf("US"), saved)
        }
        val retained = JSONArray().put(config("DE")).toString()
        ProviderSubscriptionFormat.requirePreserved(saved, SubscriptionParser.parse(retained).servers)
        assertNotNull(SubscriptionFetcher.matchingProviderJson(retained, listOf("DE"), saved))
        // Providers can still rotate a feed that already consisted solely of JSON.
        ProviderSubscriptionFormat.requirePreserved(
            SubscriptionParser.parse(retained), SubscriptionParser.parse(removed).servers)
    }

    @Test fun unnamedJsonProfileKeepsItsIdentityWhenMixedFeedIsReordered() {
        val full = config("ignored").apply { remove("remarks") }
        val link = "vless://id@192.0.2.1:443#FI"
        val original = SubscriptionParser.parse(JSONArray().put(full).put(link).toString())
        val reversed = JSONObject()
        full.keys().asSequence().toList().asReversed().forEach { reversed.put(it, full.get(it)) }
        val reordered = SubscriptionParser.parse(JSONArray().put(link).put(reversed).toString())
        assertNotEquals(original.servers.first().name, reordered.servers.last().name)
        ProviderSubscriptionFormat.requirePreserved(original, reordered.servers)
        val outbounds = reversed.getJSONArray("outbounds")
        val differentOrder = JSONArray()
        for (index in outbounds.length() - 1 downTo 0) differentOrder.put(outbounds.get(index))
        reversed.put("outbounds", differentOrder)
        assertThrows(IllegalArgumentException::class.java) {
            ProviderSubscriptionFormat.requirePreserved(
                original, SubscriptionParser.parse(JSONArray().put(link).put(reversed).toString()).servers)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProviderSubscriptionFormat.requirePreserved(
                original, SubscriptionParser.parse(JSONArray().put(config("Сервер 1")).put(link).toString()).servers)
        }
    }

    @Test fun mixedThirdPartyLinksAndBase64RemainUsableWithoutAJsonEndpoint() {
        val text = "vless://id@192.0.2.1:443#A\n" +
            "hysteria2://secret@192.0.2.2:443#B\n" +
            "tuic://00000000-0000-4000-8000-000000000002:secret@192.0.2.3:443#C\n" +
            "anytls://secret@192.0.2.4:443#D"
        for (input in listOf(text, Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray()))) {
            val parsed = SubscriptionParser.parse(input)
            assertEquals(listOf("vless", "hysteria2", "tuic", "anytls"), parsed.servers.map { it.scheme })
            ProviderSubscriptionFormat.requirePreserved(parsed, parsed.servers)
        }
    }
}
