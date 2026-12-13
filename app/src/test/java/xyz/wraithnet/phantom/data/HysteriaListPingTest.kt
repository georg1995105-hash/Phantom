package xyz.wraithnet.phantom.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HysteriaListPingTest {
    private fun profile(raw: String) = SubscriptionParser.parse(raw).servers.single()

    @Test fun linksUseXrayWithTheirOriginalCredentialsAndTransportOptions() {
        for (scheme in listOf("hy2", "Hysteria2", "hysteria")) {
            val row = profile("$scheme://secret@edge.test:443?sni=server.test&obfs=salamander&obfs-password=test")
            assertEquals(row, LatencyProbe.hysteriaEntries(row).single())
            assertTrue(ProtocolSupport.shouldAutoProbe(row.scheme, false))
            assertTrue(TcpEndpoint.listEntries(row).isEmpty())
        }
    }

    @Test fun aMixedLoopbackPoolChecksOnlyTheConfiguredHysteriaMembers() {
        val raw = """{"inbounds":[{"protocol":"socks","tag":"client"}],"outbounds":[
            {"protocol":"vless","tag":"fallback","streamSettings":{"network":"xhttp"}},
            {"protocol":"loopback","tag":"pool","settings":{"inboundTag":"route"}},
            {"protocol":"hysteria","tag":"quic-1","settings":{"address":"first.test","port":443},
                "streamSettings":{"network":"hysteria","hysteriaSettings":{"version":2,"auth":"fixture"}}},
            {"protocol":"hysteria","tag":"quic-2"},
            {"protocol":"freedom","tag":"direct"}
        ],"routing":{"rules":[
            {"type":"field","domain":["domain:example.org"],"outboundTag":"direct"},
            {"type":"field","inboundTag":["client"],"outboundTag":"pool"},
            {"type":"field","inboundTag":["route"],"balancerTag":"auto"}
        ],"balancers":[{"tag":"auto","selector":["quic-"],"fallbackTag":"fallback"}]},
        "burstObservatory":{"subjectSelector":["quic-"]}}"""
        val row = profile(raw)
        val source = row.raw
        val members = LatencyProbe.hysteriaEntries(row)
        assertEquals(listOf("quic-1", "quic-2"), members.map {
            JSONObject(it.raw).getJSONArray("outbounds").getJSONObject(0).getString("tag")
        })
        val entry = members.first()
        val ping = JSONObject(XrayConfigBuilder.build(entry))
        assertEquals(1, ping.getJSONArray("outbounds").length())
        val isolated = ping.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("quic-1", isolated.getString("tag"))
        assertEquals("fixture", isolated.getJSONObject("streamSettings")
            .getJSONObject("hysteriaSettings").getString("auth"))
        assertFalse(ping.has("routing"))
        assertFalse(ping.has("burstObservatory"))
        assertEquals(source, row.raw)
        assertTrue(JSONObject(XrayConfigBuilder.build(row)).has("burstObservatory"))
        val tcpFirst = raw.replace("""["quic-"]""", """["fallback"]""")
        assertNull(LatencyProbe.hysteriaEntries(profile(tcpFirst)).firstOrNull())
    }

    @Test fun aBackupHysteriaDoesNotChangeTheTcpPrimary() {
        val raw = """{"outbounds":[{"protocol":"vless","tag":"main"},
            {"protocol":"hysteria","tag":"fallback"}]}"""
        assertNull(LatencyProbe.hysteriaEntries(profile(raw)).firstOrNull())
    }

    @Test fun aSingleHysteriaOutboundWithoutAWrapperAlsoUsesTheTunnel() {
        val raw = """{"protocol":"hysteria","streamSettings":{"network":"hysteria"}}"""
        assertNotNull(LatencyProbe.hysteriaEntries(profile(raw)).firstOrNull())
    }
}
