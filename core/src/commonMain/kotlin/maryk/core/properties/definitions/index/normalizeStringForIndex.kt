package maryk.core.properties.definitions.index

fun normalizeStringForIndex(value: String): String {
    var firstChange = 0
    while (firstChange < value.length) {
        val character = value[firstChange]
        if (character.code >= 128) return normalizeNonAsciiForIndex(value)
        if (character in 'A'..'Z' || character.isRemovedFromAsciiIndex()) break
        firstChange++
    }
    if (firstChange == value.length) return value
    for (offset in firstChange + 1 until value.length) {
        if (value[offset].code >= 128) return normalizeNonAsciiForIndex(value)
    }
    return buildString(value.length) {
        appendRange(value, 0, firstChange)
        for (offset in firstChange until value.length) {
            val character = value[offset]
            when {
                character in 'A'..'Z' -> append(character + ('a' - 'A'))
                !character.isRemovedFromAsciiIndex() -> append(character)
            }
        }
    }
}

private fun Char.isRemovedFromAsciiIndex(): Boolean = this in ' '..'/' || this in ':'..'@' || this in '['..'`' || this in '{'..'~'

private fun normalizeNonAsciiForIndex(value: String): String {
    val decomposed = decomposeUnicodeForIndex(lowercaseUnicodeForIndex(value))
    return buildString(decomposed.length) {
        var offset = 0
        while (offset < decomposed.length) {
            val codePoint = decomposed.indexCodePointAt(offset)
            offset += codePoint.indexCodePointWidth
            if (isRemovedByIndexNormalization(codePoint)) continue
            val replacement = if (codePoint < 0x10000) normalizedReplacement(codePoint.toChar()) else null
            if (replacement == null) appendIndexCodePoint(codePoint) else append(replacement)
        }
    }
}

private fun normalizedReplacement(character: Char): String? = when (character) {
    'à', 'á', 'â', 'ã', 'ä', 'å', 'ā', 'ă', 'ą', 'ǎ', 'ȁ', 'ȃ', 'ạ', 'ả', 'ấ', 'ầ', 'ẩ', 'ẫ', 'ậ', 'ắ', 'ằ', 'ẳ', 'ẵ', 'ặ' -> "a"
    'ç', 'ć', 'ĉ', 'ċ', 'č' -> "c"
    'ď', 'đ' -> "d"
    'è', 'é', 'ê', 'ë', 'ē', 'ĕ', 'ė', 'ę', 'ě', 'ẹ', 'ẻ', 'ẽ', 'ế', 'ề', 'ể', 'ễ', 'ệ' -> "e"
    'ƒ' -> "f"
    'ĝ', 'ğ', 'ġ', 'ģ' -> "g"
    'ĥ', 'ħ' -> "h"
    'ì', 'í', 'î', 'ï', 'ĩ', 'ī', 'ĭ', 'į', 'ı', 'ǐ', 'ị', 'ỉ' -> "i"
    'ĵ' -> "j"
    'ķ', 'ĸ' -> "k"
    'ĺ', 'ļ', 'ľ', 'ŀ', 'ł' -> "l"
    'ñ', 'ń', 'ņ', 'ň', 'ŉ', 'ŋ' -> "n"
    'ò', 'ó', 'ô', 'õ', 'ö', 'ø', 'ō', 'ŏ', 'ő', 'ǒ', 'ọ', 'ỏ', 'ố', 'ồ', 'ổ', 'ỗ', 'ộ', 'ơ', 'ớ', 'ờ', 'ở', 'ỡ', 'ợ' -> "o"
    'ŕ', 'ŗ', 'ř' -> "r"
    'ś', 'ŝ', 'ş', 'š', 'ș' -> "s"
    'ß' -> "ss"
    'ţ', 'ť', 'ŧ', 'ț' -> "t"
    'ù', 'ú', 'û', 'ü', 'ũ', 'ū', 'ŭ', 'ů', 'ű', 'ų', 'ǔ', 'ụ', 'ủ', 'ứ', 'ừ', 'ử', 'ữ', 'ự' -> "u"
    'ŵ' -> "w"
    'ý', 'ÿ', 'ŷ', 'ỳ', 'ỵ', 'ỷ', 'ỹ' -> "y"
    'ź', 'ż', 'ž' -> "z"
    'æ' -> "ae"
    'œ' -> "oe"
    'ð' -> "d"
    'þ' -> "th"
    else -> null
}
