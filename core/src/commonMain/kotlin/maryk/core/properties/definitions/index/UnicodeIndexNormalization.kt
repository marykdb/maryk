package maryk.core.properties.definitions.index

internal fun String.indexCodePointAt(offset: Int): Int {
    val first = this[offset]
    if (!first.isHighSurrogate() || offset + 1 == length) return first.code
    val second = this[offset + 1]
    return if (second.isLowSurrogate()) 0x10000 + ((first.code - 0xd800) shl 10) + second.code - 0xdc00 else first.code
}

internal fun StringBuilder.appendIndexCodePoint(codePoint: Int) {
    if (codePoint < 0x10000) {
        append(codePoint.toChar())
    } else {
        val supplementary = codePoint - 0x10000
        append((0xd800 + (supplementary shr 10)).toChar())
        append((0xdc00 + (supplementary and 0x3ff)).toChar())
    }
}

internal val Int.indexCodePointWidth get() = if (this < 0x10000) 1 else 2

internal fun lowercaseUnicodeForIndex(value: String): String = buildString(value.length) {
    var offset = 0
    var afterCased = false
    while (offset < value.length) {
        val codePoint = value.indexCodePointAt(offset)
        offset += codePoint.indexCodePointWidth
        if (codePoint == 0x03a3 && afterCased && !value.isBeforeCased(offset)) {
            append('\u03c2')
        } else {
            appendMapping(codePoint, unicodeIndexLowercaseSources, unicodeIndexLowercaseOffsets, unicodeIndexLowercaseValues)
        }
        if (!unicodeIndexCaseIgnorable.containsCodePoint(codePoint)) {
            afterCased = unicodeIndexCased.containsCodePoint(codePoint)
        }
    }
}

private fun String.isBeforeCased(start: Int): Boolean {
    var offset = start
    while (offset < length) {
        val codePoint = indexCodePointAt(offset)
        if (!unicodeIndexCaseIgnorable.containsCodePoint(codePoint)) return unicodeIndexCased.containsCodePoint(codePoint)
        offset += codePoint.indexCodePointWidth
    }
    return false
}

internal fun decomposeUnicodeForIndex(value: String): String = buildString(value.length) {
    var offset = 0
    while (offset < value.length) {
        val codePoint = value.indexCodePointAt(offset)
        offset += codePoint.indexCodePointWidth
        val syllable = codePoint - 0xac00
        if (syllable in 0 until 11172) {
            // Algorithmic Hangul decomposition, Unicode Standard Annex #15.
            appendIndexCodePoint(0x1100 + syllable / 588)
            appendIndexCodePoint(0x1161 + syllable % 588 / 28)
            val trailing = syllable % 28
            if (trailing != 0) appendIndexCodePoint(0x11a7 + trailing)
        } else {
            appendMapping(codePoint, unicodeIndexDecompositionSources, unicodeIndexDecompositionOffsets, unicodeIndexDecompositionValues)
        }
    }
}

internal fun isRemovedByIndexNormalization(codePoint: Int): Boolean = unicodeIndexRemoved.containsCodePoint(codePoint)

private fun StringBuilder.appendMapping(codePoint: Int, sources: String, offsets: String, values: String) {
    var low = 0
    var high = offsets.length - 2
    while (low <= high) {
        val middle = (low + high).ushr(1)
        val source = sources.unpackCodePoint(middle * 2)
        when {
            source < codePoint -> low = middle + 1
            source > codePoint -> high = middle - 1
            else -> {
                append(values, offsets[middle].code, offsets[middle + 1].code)
                return
            }
        }
    }
    appendIndexCodePoint(codePoint)
}

private fun String.containsCodePoint(codePoint: Int): Boolean {
    var low = 0
    var high = length / 4 - 1
    while (low <= high) {
        val middle = (low + high).ushr(1)
        val offset = middle * 4
        when {
            codePoint < unpackCodePoint(offset) -> high = middle - 1
            codePoint > unpackCodePoint(offset + 2) -> low = middle + 1
            else -> return true
        }
    }
    return false
}

private fun String.unpackCodePoint(offset: Int): Int = (this[offset].code shl 16) or this[offset + 1].code
