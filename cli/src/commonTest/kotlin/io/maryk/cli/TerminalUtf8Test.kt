package io.maryk.cli

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class TerminalUtf8Test {
    @Test
    fun decodesMultibyteInputAndPreservesTerminalKeys() = runBlocking {
        val input = "café 東京 🧪\u001b[D\r"
        val decoded = input.encodeToByteArray().map(Byte::toInt).asFlow().decodeTerminalUtf8().toList()

        assertEquals(input.map(Char::code), decoded)
    }

    @Test
    fun malformedBytesDoNotConsumeFollowingKeys() = runBlocking {
        val input = listOf(0xe2, 0x80, 0x1b, '['.code, 'D'.code, 0xff, 0xc3)
        val decoded = input.asFlow().decodeTerminalUtf8().toList()

        assertEquals("\uFFFD\u001b[D\uFFFD\uFFFD".map(Char::code), decoded)
    }
}
