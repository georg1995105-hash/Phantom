package xyz.wraithnet.phantom.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class XrayTransportCountersTest {
    private val counters = XrayTransportCounters.fromConfig("""
        {"outbounds":[
          {"tag":"first","protocol":"vless","streamSettings":{"network":"raw"}},
          {"tag":"second","protocol":"vless","streamSettings":{"network":"xhttp"}},
          {"tag":"direct","protocol":"freedom"}
        ]}
    """.trimIndent())

    @Test fun labelFollowsTheOutboundThatCarriedTraffic() {
        assertEquals("TCP", counters.observed("second,downlink,0;first,uplink,83"))
        assertEquals("XHTTP", counters.observed("first,downlink,0;second,downlink,103"))
        assertEquals("TCP", counters.observed("first,downlink,44"))
    }

    @Test fun briefTcpSamplesDoNotReplaceAnEstablishedXhttpLabel() {
        assertEquals("XHTTP", counters.stableLabel("second,downlink,1000;first,downlink,21"))
        assertEquals("XHTTP", counters.stableLabel("first,downlink,83"))
        assertEquals("XHTTP", counters.stableLabel("second,uplink,18"))
        assertEquals("XHTTP", counters.stableLabel("first,uplink,200;second,downlink,100"))
        assertEquals("XHTTP", counters.stableLabel(""))
        assertEquals("TCP", counters.stableLabel("first,downlink,16384;second,uplink,21"))
        assertEquals("TCP", counters.stableLabel("second,uplink,80"))
        assertEquals("XHTTP", counters.stableLabel("second,downlink,95"))
    }

    @Test fun idleAndDirectTrafficProvideNoProxyTransport() {
        assertNull(counters.observed("first,downlink,0;second,downlink,0;direct,downlink,103"))
    }
}
