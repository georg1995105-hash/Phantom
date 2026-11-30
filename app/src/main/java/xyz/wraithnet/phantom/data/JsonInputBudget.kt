package xyz.wraithnet.phantom.data

/** Bounds recursive org.json parsing before any JSON objects are allocated. */
internal object JsonInputBudget {
    const val PROFILE_BYTES = 3 * 1024 * 1024
    const val MAX_DEPTH = 64
    private const val MAX_VALUES = 400_000

    fun validate(text: String, maxChars: Int = PROFILE_BYTES, maxStringChars: Int = PROFILE_BYTES,
        maxValues: Int = MAX_VALUES) {
        require(text.length <= maxChars) { "Конфигурация слишком большая" }
        var depth = 0
        var quoted = false
        var escaped = false
        var quote = '"'
        var stringLength = 0
        var values = 0
        for (char in text) {
            if (quoted) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == quote) quoted = false
                stringLength++
                require(stringLength <= maxStringChars) { "Слишком длинное поле конфигурации" }
                continue
            }
            when (char) {
                '"', '\'' -> { quoted = true; quote = char; stringLength = 0 }
                '{', '[' -> {
                    depth++
                    values++
                    require(depth <= MAX_DEPTH) { "Слишком большая вложенность конфигурации" }
                }
                '}', ']' -> depth--
                ',', ':' -> values++
            }
            require(values <= maxValues) { "Слишком много элементов конфигурации" }
        }
        // JSON syntax, closing types and literals remain org.json's concern.
    }
}
