package xyz.wraithnet.phantom.service

import java.util.Locale
import xyz.wraithnet.phantom.data.SubscriptionParser

internal object VpnServerLabel {
    private val countryCodes = Locale.getISOCountries().toSet()

    fun fromRaw(raw: String): String = runCatching {
        SubscriptionParser.parse(raw).servers.firstOrNull()?.name.orEmpty()
            .filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
            .trim().take(160)
    }.getOrDefault("").ifBlank { "Сервер VPN" }

    fun short(name: String): String {
        // Regional-indicator codepoints are used instead of UTF-16 character slicing.
        val points = name.codePoints().toArray()
        for (i in 0 until points.size - 1) {
            if (points[i] in 0x1F1E6..0x1F1FF && points[i + 1] in 0x1F1E6..0x1F1FF) {
                val code = "${('A'.code + points[i] - 0x1F1E6).toChar()}${('A'.code + points[i + 1] - 0x1F1E6).toChar()}"
                return country(code)
            }
        }
        val lower = name.lowercase(Locale.ROOT)
        for (code in Locale.getISOCountries()) {
            val region = Locale.Builder().setRegion(code).build()
            val candidates = listOf(code, region.getDisplayCountry(Locale.ENGLISH), region.getDisplayCountry(Locale("ru")))
            if (candidates.any { text -> text.isNotBlank() && Regex("(?<![\\p{L}])${Regex.escape(text.lowercase(Locale.ROOT))}(?![\\p{L}])")
                    .containsMatchIn(lower) }) return country(code)
        }
        return if (points.size <= 24) name else String(points, 0, 23) + "…"
    }

    /** Only a recognized flag in the active session's short label identifies its icon. */
    fun iconCountryCode(shortLabel: String): String? {
        val points = shortLabel.codePoints().limit(2).toArray()
        if (points.size != 2 || points.any { it !in 0x1F1E6..0x1F1FF }) return null
        val code = points.map { ('A'.code + it - 0x1F1E6).toChar() }.joinToString("")
        return code.takeIf { it in countryCodes }
    }

    private fun country(code: String): String {
        val flag = code.map { String(Character.toChars(0x1F1E6 + it.code - 'A'.code)) }.joinToString("")
        return "$flag ${Locale.Builder().setRegion(code).build().getDisplayCountry(Locale("ru"))}"
    }
}
