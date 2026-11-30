package xyz.wraithnet.phantom.data

import java.net.Inet6Address
import java.net.InetAddress
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class LanRoutingTest {
    private fun ip(value: String) = InetAddress.getByName(value)
    private val local = listOf("10.0.0.1", "172.16.0.0", "172.31.255.255",
        "192.168.1.2", "169.254.1.1", "224.0.0.251", "239.255.255.250",
        "255.255.255.255", "fc00::1", "fd12::54", "fe80::1", "ff02::fb")
    private val publicAndProtected = listOf("1.1.1.1", "8.8.8.8", "172.15.255.255",
        "172.32.0.0", "100.64.0.1", "192.167.255.255", "192.169.0.1",
        "2001:4860:4860::8888", "2606:4700:4700::1111",
        "10.111.0.1", "fd00:1111::2", "192.168.1.1", "fd12::53")

    @Test fun defaultCapturesBothAddressFamiliesWithoutLanExceptions() {
        val routes = LanRouting.routes(false)
        assertEquals(2, routes.size)
        (local + publicAndProtected).forEach { destination ->
            assertTrue(destination, routes.any { it.covers(ip(destination)) })
        }
    }

    @Test fun lanBypassNeverExcludesConfiguredDnsOrTunnelAddresses() {
        val routes = LanRouting.routes(true, listOf(ip("192.168.1.1"), ip("fd12::53")))
        local.forEach { destination ->
            assertFalse(destination, routes.any { it.covers(ip(destination)) })
        }
        publicAndProtected.forEach { destination ->
            assertTrue(destination, routes.any { it.covers(ip(destination)) })
        }
        assertTrue(routes.size < 160)
        assertTrue(routes.indices.all { i ->
            routes.indices.none { j -> i != j && routes[i].contains(routes[j]) }
        })
    }

    @Test fun randomAddressesMatchIndependentLocalRangeClassifier() {
        val routes = LanRouting.routes(true)
        val random = Random(42)
        repeat(10_000) { index ->
            val bytes = ByteArray(if (index % 2 == 0) 4 else 16).also(random::nextBytes)
            val address = if (bytes.size == 16) Inet6Address.getByAddress(null, bytes, -1)
                else InetAddress.getByAddress(bytes)
            val a = bytes.map { it.toInt() and 255 }
            val isLocal = if (a.size == 4) {
                a[0] == 10 || (a[0] == 172 && a[1] in 16..31) ||
                    (a[0] == 192 && a[1] == 168) || (a[0] == 169 && a[1] == 254) ||
                    (a.take(3) == listOf(224, 0, 0)) ||
                    a == listOf(239, 255, 255, 250) || a == listOf(255, 255, 255, 255)
            } else {
                a[0] in 252..253 || (a[0] == 254 && a[1] in 128..191) ||
                    (a[0] == 255 && a[1] == 2)
            }
            val isTun = if (a.size == 4) a.take(3) == listOf(10, 111, 0) && a[3] in 0..3
                else a.take(8) == listOf(253, 0, 17, 17, 0, 0, 0, 0)
            assertEquals(address.hostAddress, !isLocal || isTun, routes.any { it.covers(address) })
        }
    }
}
