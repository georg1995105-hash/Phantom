package xyz.wraithnet.phantom.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.security.MessageDigest
import java.util.Base64

/** Use the canonical HTTP origin only. Neither paths nor subscription credentials are persisted. */
internal object ProviderIdentity {
    fun key(source: String): String? {
        val url = source.toHttpUrlOrNull() ?: return null
        val origin = "${url.scheme}://${url.host}:${url.port}"
        val hash = MessageDigest.getInstance("SHA-256").digest(origin.toByteArray())
        return "provider_hwid_" + Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
    }

    /** OkHttp forwards custom headers across redirects unless explicitly filtered. */
    fun forHop(origin: HttpUrl, request: Request): Request {
        val target = request.url
        if (target.host == origin.host && target.port == origin.port && target.scheme == origin.scheme) return request
        return request.newBuilder().removeHeader("x-hwid").removeHeader("x-device-os")
            .removeHeader("x-device-model").removeHeader("x-ver-os").build()
    }
}
