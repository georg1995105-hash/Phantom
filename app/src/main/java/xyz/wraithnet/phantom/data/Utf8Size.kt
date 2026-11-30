package xyz.wraithnet.phantom.data

/** UTF-8 wire/storage size without a second large byte[] allocation. */
internal object Utf8Size {
    fun of(text: String): Long {
        var size = 0L
        var index = 0
        while (index < text.length) {
            val char = text[index++]
            size += when {
                char.code <= 0x7f -> 1
                char.code <= 0x7ff -> 2
                Character.isHighSurrogate(char) && index < text.length &&
                    Character.isLowSurrogate(text[index]) -> { index++; 4 }
                Character.isSurrogate(char) -> 1 // String.toByteArray replaces malformed UTF-16 with '?'
                else -> 3
            }
        }
        return size
    }
}
