package xyz.wraithnet.phantom.data

import org.junit.Assert.*
import org.junit.Test

class LinkRotationTest {
    private val source = "https://example.org/list"
    private val first = "vless://key@fi.example:443#FI"
    private val old = "vless://old@de.example:443#DE"
    private val rotated = "vless://new@second.example:443#DE"

    private fun parse(vararg links: String): Subscription =
        SubscriptionParser.parse(links.joinToString("\n")).copy(source = source)

    private fun refresh(a: Subscription, b: Subscription) =
        SubscriptionMutations.replaceDownloaded(listOf(a), a, b).single()

    @Test fun rotatedLinkKeepsSelectionAndRetryWithinOwner() {
        val original = parse(first, old)
        val chosen = original.servers.last()
        val before = original.copy(selectedServerId = chosen.id)
        val after = refresh(before, parse(first, rotated))
        assertEquals(rotated, ProfileSelection.resolve(listOf(after), after.id, null, null)?.second?.raw)
        assertEquals(rotated, QuickTileProfileSelector.choose(listOf(after), chosen.id, before.id)?.raw)
        assertEquals(rotated, VpnResumeProfile.resolve(listOf(after), old, before.id,
            VpnResumeProfile.key(before, chosen))?.raw)
        assertEquals(chosen.id, refresh(after, parse(rotated, first)).servers.first().id)
    }

    @Test fun duplicatesAndImplicitNamesNeverGiveAReplacementTheOldIdentity() {
        val other = "vless://other@other.example:443#DE"
        val pairs = listOf(
            parse(old, other) to parse(rotated, other),
            parse(old) to parse(rotated, other),
            parse(old) to parse(rotated.replace("vless:", "trojan:")),
            parse(old) to parse(rotated).copy(source = "https://example.org/different"),
            parse("vless://one@host.example:443") to parse("vless://two@host.example:443"),
        )
        for ((a, b) in pairs) {
            assertNotEquals(a.servers.first().id, refresh(a, b).servers.first().id)
        }
    }

    @Test fun distinctProtocolsAndVmessDisplayNamesRemainIndependent() {
        val other = old.replace("vless:", "trojan:")
        val a = parse(old, other)
        val after = refresh(a, parse(other, rotated))
        assertEquals(a.servers.map { it.id }.reversed(), after.servers.map { it.id })
        fun vmess(host: String): String {
            val json = """{"ps":"DE","add":"$host","port":443,"id":"fixture"}"""
            return "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toByteArray()) + "#%20"
        }
        val before = parse(vmess("one.example"))
        val next = refresh(before, parse(vmess("two.example")))
        assertEquals(before.servers.single().id, next.servers.single().id)
    }

    @Test fun collidingNamesDoNotReclaimARemovedProfile() {
        val a = parse(first.replace("#FI", "#Aa"))
        val b = parse(first.replace("#FI", "#BB"))
        val id = a.servers.single().id
        assertEquals(id, b.servers.single().id)
        val after = refresh(a.copy(selectedServerId = id), b)
        assertNotEquals(id, after.servers.single().id)
        assertNull(VpnResumeProfile.resolve(listOf(after), a.servers.single().raw, a.id,
            VpnResumeProfile.key(a, a.servers.single())))
    }

    @Test fun rotatedMixedJsonKeepsOwnerTileAndResumeBinding() {
        fun json(host: String) = """{"remarks":"DE","protocol":"vless","address":"$host"}"""
        fun feed(body: String) = SubscriptionParser.parseFeed(body, null, true).copy(source = source)
        val a = feed("""["$first",${json("one.example")}]""")
        val selected = a.servers.last()
        val before = a.copy(selectedServerId = selected.id)
        val next = feed("""[${json("two.example")},"$first"]""")
        ProviderSubscriptionFormat.requirePreserved(before, next.servers)
        val after = refresh(before, next)
        val route = after.servers.first()
        assertEquals(selected.id, route.id)
        assertEquals(route, QuickTileProfileSelector.choose(listOf(after), selected.id, before.id))
        assertEquals(route, ProfileSelection.resolve(listOf(after), after.id, null, null)?.second)
        assertEquals(route, VpnResumeProfile.resolve(listOf(after), selected.raw,
            before.id, VpnResumeProfile.key(before, selected)))
        val duplicate = feed("""[${json("three.example")},${json("four.example")},"$first"]""")
        assertFalse(refresh(after, duplicate).servers.any { it.id == selected.id })
    }

    @Test fun protocolMustBeAStringBeforeReplacingSavedJson() {
        for (invalid in listOf("null", "42", "false", "[]", "{}", "\"  \"")) {
            val item = """{"protocol":$invalid}"""
            for (body in listOf(item, """[{"remarks":"DE","outbounds":[$item]}]""")) {
                assertTrue(runCatching { SubscriptionParser.parseFeed(body, null, true) }.isFailure)
            }
        }
    }

    @Test fun partialCorruptionCannotTurnMixedSubscriptionIntoJsonOnly() {
        val json = """{"remarks":"DE","protocol":"vless"}"""
        for (broken in listOf("vmess://%%%", "vless://host.example:443#FI",
            "trojan://@host.example:443", "hy2://pass@host.example:70000")) {
            val partial = """[$json,"$broken"]"""
            assertEquals("DE", SubscriptionParser.parse(partial).servers.single().name)
            assertTrue(runCatching { SubscriptionParser.parseFeed(partial, null, true) }.isFailure)
            assertTrue(runCatching { SubscriptionParser.parse(broken) }.isFailure)
        }
        for (invalid in listOf("null", "42", "false", "\"  vmess://%%%\"",
            "\"vless://key@host.example:443?type=quic\"", "\"trojan://pass@host.example?security=none\"")) {
            val damaged = """{"servers":[$json,$invalid]}"""
            assertTrue(runCatching { SubscriptionParser.parseFeed(damaged, null, true) }.isFailure)
        }
        assertEquals(2, SubscriptionParser.parseFeed("""[$json,"$first"]""", null, true).servers.size)
    }
}
