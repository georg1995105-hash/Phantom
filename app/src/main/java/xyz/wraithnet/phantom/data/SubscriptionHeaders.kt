package xyz.wraithnet.phantom.data

/** Decodes the optional standard profile-title response header, plain or base64 encoded. */
object SubscriptionHeaders {
    private val inlineKeys = setOf("profile-title", "profile-update-interval", "subscription-userinfo", "announce")

    // Read only leading comment lines. Inline data cannot introduce a URL, a device
    // identity, a personal account label or an instruction to change the subscription.
    internal fun inline(decoded: String): Map<String, String> {
        if (!decoded.startsWith('#')) return emptyMap()
        val values = mutableMapOf<String, String>()
        val seen = mutableSetOf<String>()
        for (line in decoded.lineSequence().take(32)) {
            if (line.length > 2048) break
            val comment = line.trim()
            if (comment.isEmpty()) continue
            if (!comment.startsWith('#')) break
            val name = comment.drop(1).substringBefore(':', "").trim().lowercase()
            if (name !in inlineKeys) continue
            val value = comment.substringAfter(':').trim()
            if (!seen.add(name)) {
                values.remove(name)
                continue
            }
            if (value.isBlank() || value.any { it.isISOControl() || it == '\uFFFD' }) continue
            when (name) {
                "profile-title" -> {
                    val title = decodeTitle(value) ?: continue
                    if (title.length > 256 || title.any { it.isISOControl() || it in '\u202A'..'\u202E' ||
                            it in '\u2066'..'\u2069' } ||
                        value.startsWith("base64:", ignoreCase = true) && title == value) continue
                }
                "profile-update-interval" -> if ((value.toLongOrNull() ?: 0L) !in 1L..168L) continue
                "announce" -> if (value != "0" && decodeAnnouncement(value) == null) continue
            }
            values[name] = value
        }
        return values
    }

    internal fun userInfo(value: String?, key: String): Long? = value
        ?.splitToSequence(';')
        ?.firstOrNull { it.trim().startsWith("$key=", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.toLongOrNull()?.takeIf { it >= 0 }

    /**
     * First-party subscription-tab label, not a second profile-title.
     * Rejects plain text, malformed bytes and unreplaced templates. The existing
     * profile-title remains untouched for all other VPN clients and the Home tab.
     */
    fun decodeAccountTitle(value: String?): String? {
        val raw = value?.trim()?.takeIf {
            it.startsWith("base64:", ignoreCase = true) && it.length <= 1024
        } ?: return null
        val decoded = runCatching { ShareLinkCodec.base64Text(raw.substringAfter(':')) }
            .getOrNull()?.trim() ?: return null
        return decoded.takeIf {
            it.length in 1..96 && !it.contains("\uFFFD") &&
                !it.contains("{{") && !it.contains("}}") &&
                it.none { ch -> ch.isISOControl() }
        }
    }

    /** Provider announcement is optional and may be Base64 encoded. "0" removes it. */
    fun decodeAnnouncement(value: String?): String? {
        val raw = value?.trim()?.takeIf { it.isNotBlank() && it != "0" } ?: return null
        val decoded = if (raw.startsWith("base64:", ignoreCase = true))
            runCatching { ShareLinkCodec.base64Text(raw.substringAfter(':')) }.getOrNull() ?: return null
        else raw
        return decoded.trim().takeIf { it.isNotBlank() && it != "0" &&
            !it.contains('\uFFFD') && it.none { ch -> ch.code < 32 && ch != '\n' && ch != '\t' }
        }?.take(200)
    }

    /** Never forward credentials or script/file schemes from a provider into Intent.ACTION_VIEW. */
    fun safeHttpUrl(value: String?): String? {
        val text = value?.trim()?.takeIf { it.isNotBlank() && it.length <= 2048 &&
            it.none { c -> c.isWhitespace() || c.code < 32 }
        } ?: return null
        val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("https", "http") ||
            uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
        return text
    }

    fun decodeTitle(value: String?): String? {
        val raw = value?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val prefixed = raw.startsWith("base64:", ignoreCase = true)
        val payload = if (prefixed) raw.substringAfter(':') else raw
        if (!prefixed && !payload.matches(Regex("[A-Za-z0-9+/=_-]{8,}"))) return raw
        return runCatching {
            ShareLinkCodec.base64Text(payload)
                .takeIf { it.isNotBlank() && !it.contains('\uFFFD') &&
                    it.none { ch -> ch.code < 32 && ch != '\n' && ch != '\t' } }
                ?: raw
        }.getOrDefault(raw)
    }
}
