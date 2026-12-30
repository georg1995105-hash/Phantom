package xyz.wraithnet.phantom.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class XrayTransportCountersTest {
    @Test fun directAndBlockAliasesAreNeverLiveProxyTransports() {
        val sample = XrayTransportCounters.fromConfig("""{"outbounds":[
            {"tag":"d","protocol":"direct"}, {"tag":"b","protocol":"block"},
            {"tag":"block","protocol":"vless"}]}""")
        assertNull(sample.observed("d,downlink,10;b,uplink,33"))
        assertEquals(7L, sample.sample("b,uplink,33;block,uplink,7", 0L).delta?.upload)
        assertEquals("TCP", sample.observed("block,uplink,7"))
    }

    private val counters = XrayTransportCounters.fromConfig("""
        {"outbounds":[
          {"tag":"first","protocol":"vless","streamSettings":{"network":"raw"}},
          {"tag":"second","protocol":"vless","streamSettings":{"network":"xhttp"}},
          {"tag":"direct","protocol":"freedom"}
        ]}
    """.trimIndent())

    @Test fun methodOverridesNetworkForUploadClassification() {
        val sample = XrayTransportCounters.fromConfig("""{"outbounds":[
            {"tag":"p","protocol":"vless","streamSettings":{"method":"xhttp","network":"tcp"}}]}""")
        assertEquals("XHTTP", sample.observed("p,uplink,100"))
        assertEquals(true, sample.onlyXhttpUpload("p,uplink,100"))
    }

    @Test fun labelFollowsTheOutboundThatCarriedTraffic() {
        assertEquals("TCP", counters.observed("second,downlink,0;first,uplink,83"))
        assertEquals("XHTTP", counters.observed("first,downlink,0;second,downlink,103"))
        assertEquals("TCP", counters.observed("first,downlink,44"))
    }

    @Test fun briefTcpSamplesDoNotReplaceAnEstablishedXhttpLabel() {
        assertEquals("VLESS · XHTTP · JSON", counters.stableLabel("second,downlink,1000;first,downlink,21"))
        assertEquals("VLESS · XHTTP · JSON", counters.stableLabel("first,downlink,83"))
        assertEquals("VLESS · XHTTP · JSON", counters.stableLabel("second,uplink,18"))
        assertEquals("VLESS · XHTTP · JSON", counters.stableLabel("first,uplink,200;second,downlink,100"))
        assertEquals("VLESS · XHTTP · JSON", counters.stableLabel(""))
        assertEquals("VLESS · TCP · JSON", counters.stableLabel("first,downlink,16384;second,uplink,21"))
        assertEquals("VLESS · TCP · JSON", counters.stableLabel("second,uplink,80"))
        assertEquals("VLESS · XHTTP · JSON", counters.stableLabel("second,downlink,95"))
    }

    @Test fun configuredDescriptionIsPresentBeforeTraffic() {
        assertEquals("VLESS · TCP · JSON", counters.stableLabel(""))
    }

    @Test fun differentProtocolsAndSecurityComeFromTheActualOutbound() {
        val sample = XrayTransportCounters.fromConfig("""{"outbounds":[
            {"tag":"x","protocol":"vless","streamSettings":{"network":"xhttp","security":"reality"}},
            {"tag":"h","protocol":"hysteria","streamSettings":{"network":"hysteria","security":"tls"}},
            {"tag":"w","protocol":"vmess","streamSettings":{"network":"ws","security":"tls"}}
        ]}""")
        assertEquals("VLESS · XHTTP · REALITY · JSON", sample.stableLabel(""))
        assertEquals("HYSTERIA · HYSTERIA · TLS · JSON", sample.stableLabel("h,downlink,10000"))
        assertEquals("VMESS · WS · TLS · JSON", sample.stableLabel("w,downlink,10000"))
        assertEquals("VMESS · WS · TLS · JSON", sample.stableLabel(""))
    }

    @Test fun idleAndDirectTrafficProvideNoProxyTransport() {
        assertNull(counters.observed("first,downlink,0;second,downlink,0;direct,downlink,103"))
    }
}
