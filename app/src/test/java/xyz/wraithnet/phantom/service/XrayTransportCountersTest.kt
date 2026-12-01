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

    @Test fun concurrentTransportsAreNotReportedAsASingleRoute() {
        assertEquals("TCP / XHTTP", counters.observed("second,downlink,83;first,downlink,21"))
    }

    @Test fun idleAndDirectTrafficProvideNoProxyTransport() {
        assertNull(counters.observed("first,downlink,0;second,downlink,0;direct,downlink,103"))
    }
}
