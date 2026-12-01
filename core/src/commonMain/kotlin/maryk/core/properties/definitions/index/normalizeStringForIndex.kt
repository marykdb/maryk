package maryk.core.properties.definitions.index

fun normalizeStringForIndex(value: String): String {
    if (value.all { it.code < 128 }) {
        return buildString(value.length) {
            for (character in value) {
                when (character) {
                    in 'A'..'Z' -> append(character + ('a' - 'A'))
                    in ' '..'/', in ':'..'@', in '['..'`', in '{'..'~' -> Unit
                    else -> append(character)
                }
            }
        }
    }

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
