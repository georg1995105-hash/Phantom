package xyz.wraithnet.phantom.data

/** Limits unsolicited prompts; manual checks and ongoing installs are unaffected. */
internal object UpdatePromptPolicy {
    const val LAST_SHOWN = "ota_prompt_last_shown_ms"
    const val INTERVAL_MS = 24L * 60 * 60 * 1000
    fun shouldShow(now: Long, lastShown: Long): Boolean =
        lastShown <= 0L || now < lastShown || now - lastShown >= INTERVAL_MS
}
