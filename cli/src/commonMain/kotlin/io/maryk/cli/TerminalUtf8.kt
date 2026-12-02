package io.maryk.cli

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal fun Flow<Int>.decodeTerminalUtf8(): Flow<Int> = flow {
    val sequence = ByteArray(4)
    val replacement = '\uFFFD'.code
    var pending = 0
    var width = 0

    collect { value ->
        val byte = value and 0xff
        if (pending > 0) {
            if (byte in 0x80..0xbf) {
                sequence[pending++] = byte.toByte()
                if (pending == width) {
                    for (character in sequence.decodeToString(endIndex = width)) emit(character.code)
                    pending = 0
                }
                return@collect
            }
            emit(replacement)
            pending = 0
        }

        width = when (byte) {
            in 0xc2..0xdf -> 2
            in 0xe0..0xef -> 3
            in 0xf0..0xf4 -> 4
            else -> 0
        }
        when {
            width > 0 -> {
                sequence[0] = byte.toByte()
                pending = 1
            }
            byte < 0x80 -> emit(byte)
            else -> emit(replacement)
        }
    }
    if (pending > 0) emit(replacement)
}
