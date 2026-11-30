package xyz.wraithnet.phantom.data

import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress

/** Android 8+ route policy: subtract only explicitly local address ranges.
 * Keep public traffic, VPN-internal addresses and configured DNS in the TUN.
 * The same CIDR implementation works before and after Android 13 excludeRoute.
 */
internal object LanRouting {
    const val PREF_KEY = "allow_lan"

    data class Route(val address: InetAddress, val prefixLength: Int) {
        private val bits = address.address.size * 8
        private val prefix = BigInteger(1, address.address).shiftRight(bits - prefixLength)

        fun contains(other: Route): Boolean = bits == other.bits &&
            prefixLength <= other.prefixLength &&
            prefix == other.prefix.shiftRight(other.prefixLength - prefixLength)

        fun covers(destination: InetAddress): Boolean =
            contains(Route(destination, destination.address.size * 8))

        fun children(): List<Route> {
            check(prefixLength < bits)
            val next = prefixLength + 1
            val left = prefix.shiftLeft(bits - prefixLength)
            val right = left.add(BigInteger.ONE.shiftLeft(bits - next))
            return listOf(fromNumber(left, bits, next), fromNumber(right, bits, next))
        }
    }

    private fun fromNumber(number: BigInteger, bits: Int, length: Int): Route {
        val raw = ByteArray(bits / 8)
        val bytes = number.toByteArray()
        val count = minOf(bytes.size, raw.size)
        bytes.copyInto(raw, raw.size - count, bytes.size - count)
        val address = if (bits == 128) Inet6Address.getByAddress(null, raw, -1)
            else InetAddress.getByAddress(raw)
        return Route(address, length)
    }

    private fun cidr(address: String, length: Int) = Route(InetAddress.getByName(address), length)

    private val defaults = listOf(cidr("0.0.0.0", 0), cidr("::", 0))
    private val local = listOf(
        cidr("10.0.0.0", 8), cidr("172.16.0.0", 12), cidr("192.168.0.0", 16),
        cidr("169.254.0.0", 16), cidr("224.0.0.0", 24),
        cidr("239.255.255.250", 32), cidr("255.255.255.255", 32),
        cidr("fc00::", 7), cidr("fe80::", 10), cidr("ff02::", 16),
    )
    private val internal = listOf(cidr("10.111.0.0", 30), cidr("fd00:1111::", 64))

    fun routes(allowLan: Boolean, dns: List<InetAddress> = emptyList()): List<Route> {
        if (!allowLan) return defaults
        val result = mutableListOf<Route>()
        fun subtract(prefix: Route) {
            if (local.any { it.contains(prefix) }) return
            if (local.none { prefix.contains(it) }) result += prefix
            else prefix.children().forEach(::subtract)
        }
        defaults.forEach(::subtract)
        val protected = internal + dns.map { Route(it, it.address.size * 8) }
        protected.forEach { route ->
            if (result.none { it.contains(route) }) result += route
        }
        return result
    }
}
