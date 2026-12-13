package xyz.wraithnet.phantom.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class ProviderIdentityTest {
    @Test fun scopeIsCanonicalAndExcludesCredentials() {
        val first = ProviderIdentity.key("https://ExAmple.org:443/user?token=x")
        assertNotNull(first)
        assertEquals(first, ProviderIdentity.key("https://example.org/another/json"))
        assertNotEquals(first, ProviderIdentity.key("https://example.org:8443/user"))
        assertNotEquals(first, ProviderIdentity.key("http://example.org/user"))
        assertNotEquals(first, ProviderIdentity.key("https://other.example.org/user"))
        assertNull(ProviderIdentity.key("vless://key@example.org"))
    }

    @Test fun redirectsCannotForwardIdentifiersToAnotherOrigin() {
        val origin = "https://a.example/user".toHttpUrl()
        val fields = listOf("x-hwid", "x-device-os", "x-device-model", "x-ver-os")
        val builder = Request.Builder().header("Accept", "application/json")
        fields.forEach { builder.header(it, "private") }
        val hop = ProviderIdentity.forHop(origin, builder.url("https://b.example/user").build())
        fields.forEach { assertNull(hop.header(it)) }
        assertEquals("application/json", hop.header("Accept"))
        val same = ProviderIdentity.forHop(origin, builder.url("https://a.example/other").build())
        fields.forEach { assertEquals("private", same.header(it)) }
    }
}
