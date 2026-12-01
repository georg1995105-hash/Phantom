package xyz.wraithnet.phantom.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class XrayOutboundLabelsTest {
    @Test fun labelsComeFromEachProtocolsOwnSettings() {
        val examples = listOf(
            "vless" to "tcp", "vmess" to "ws", "trojan" to "grpc",
            "shadowsocks" to "tcp", "hysteria" to "hysteria", "vless" to "xhttp",
        )
        for ((protocol, network) in examples) {
            val outbound = JSONObject().put("protocol", protocol).put("streamSettings",
                JSONObject().put("network", network).put("security", "tls"))
            val label = XrayOutboundLabels.describe(outbound)!!
            assertTrue(label.startsWith(protocol.uppercase() + " · "))
            assertTrue(label.endsWith(" · TLS"))
            assertTrue(label.contains(XrayOutboundLabels.transport(outbound)))
        }
        assertEquals("WIREGUARD · UDP", XrayOutboundLabels.describe(JSONObject("""{"protocol":"wireguard"}""")))
        assertNull(XrayOutboundLabels.describe(JSONObject("""{"protocol":"freedom"}""")))
        assertEquals("VLESS · TCP", XrayOutboundLabels.describe(JSONObject("""{"protocol":"vless"}""")))
    }

    @Test fun configuredDefaultIgnoresAuxiliaryRoutesAndFollowsLoopbackBalancer() {
        val root = JSONObject("""{"outbounds":[
          {"tag":"loop","protocol":"loopback","settings":{"inboundTag":"balanced"}},
          {"tag":"aux","protocol":"shadowsocks"},
          {"tag":"proxy-a","protocol":"vless","streamSettings":{"network":"xhttp","security":"reality"}},
          {"tag":"proxy-b","protocol":"vless","streamSettings":{"network":"raw","security":"reality"}}
        ],"routing":{"balancers":[{"tag":"balance","selector":["proxy-"]}],"rules":[
          {"type":"field","domain":["domain:example.invalid"],"outboundTag":"aux"},
          {"type":"field","inboundTag":["balanced"],"balancerTag":"balance"}
        ]}}""")
        val before = root.toString()
        assertEquals("VLESS · XHTTP · REALITY", XrayOutboundLabels.configured(root))
        assertEquals("Presentation must not mutate provider routing", before, root.toString())
    }

    @Test fun loopbackCycleIsBoundedAndOtherProxyStillHasADescription() {
        val root = JSONObject("""{"outbounds":[
          {"tag":"loop","protocol":"loopback","settings":{"inboundTag":"again"}},
          {"tag":"proxy","protocol":"trojan","streamSettings":{"security":"tls"}}
        ],"routing":{"rules":[{"type":"field","inboundTag":["again"],"outboundTag":"loop"}]}}""")
        assertEquals("TROJAN · TCP · TLS", XrayOutboundLabels.configured(root))
    }
}
