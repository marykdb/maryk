package maryk.core.properties.definitions.index

import maryk.core.models.RootDataModel
import maryk.core.processors.datastore.scanRange.ScanRange
import maryk.core.properties.definitions.string
import maryk.lib.extensions.compare.compareTo
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private object StringIndexEncodingModel : RootDataModel<StringIndexEncodingModel>() {
    val value by string(1u)
}

class StringIndexEncodingTest {
    @Test
    fun directAndEncodedStringsKeepFormatTwoBytes() {
        val reference = StringIndexEncodingModel.value.ref()
        val reversed = Reversed(reference)
        val fixtures = mapOf(
            "" to "0000",
            "A" to "00ff410000",
            "?" to "00ff3f0000",
            "\u0000" to "00ff00ff0000",
            "\u0100" to "0100ff0000",
            "\uFFFD" to "fffd0000",
            "😃" to "d83dde030000",
        )
        for ((text, hex) in fixtures) {
            val expected = hex.hexToByteArray()
            assertContentEquals(expected, reference.encodeIndexValue(text))
            assertContentEquals(expected, reference.encodeIndexComponent(text.encodeToByteArray()))
            assertContentEquals(expected.copyOfRange(0, expected.size - 2), reference.encodeIndexComponent(text.encodeToByteArray(), partial = true))
            assertContentEquals(expected.map { it.toInt().inv().toByte() }.toByteArray(), reversed.encodeIndexValue(text))
            assertContentEquals(reversed.encodeIndexValue(text), reversed.encodeIndexComponent(text.encodeToByteArray().map { it.toInt().inv().toByte() }.toByteArray()))
        }
    }

    @Test
    fun sameDirectionStringFramesPreserveExclusiveCursorBounds() {
        val reference = StringIndexEncodingModel.value.ref()
        val range = ScanRange(byteArrayOf(), startInclusive = true, endInclusive = false)
        val texts = listOf("", "A", "A\u0000", "AA", "\u0100", "\uFFFF\u01FF")
        for (direction in listOf(reference, Reversed(reference))) {
            val entries = texts.flatMap { text ->
                listOf(0, 1, 254, 255).map { key ->
                    direction.toStorageByteArrayForIndexValue(text, byteArrayOf(key.toByte()))
                }
            }
            for (cursor in entries) {
                val upper = requireNotNull(range.getDescendingStartKey(cursor, inclusiveStartKey = false))
                val lower = range.getAscendingStartKey(cursor, inclusiveStartKey = false)
                for (row in entries) {
                    assertEquals(row < cursor, row <= upper)
                    assertEquals(cursor < row, lower <= row)
                }
            }
        }
    }

    @Test
    fun oppositeDirectionsCanEncodeAnEntryInThePredecessorGap() {
        val reference = StringIndexEncodingModel.value.ref()
        val cursor = Reversed(reference).toStorageByteArrayForIndexValue("", byteArrayOf(0))
        val row = reference.toStorageByteArrayForIndexValue("\uFFFF\u01FF", byteArrayOf(1))
        val range = ScanRange(byteArrayOf(), startInclusive = true, endInclusive = false)
        val seek = requireNotNull(range.getDescendingStartKey(cursor, inclusiveStartKey = false))

        assertContentEquals("ffff01ff".hexToByteArray(), seek)
        assertTrue(seek < row)
        assertTrue(row < cursor)
    }

    @Test
    fun directStringsKeepMalformedSurrogateValidation() {
        val reference = StringIndexEncodingModel.value.ref()
        for (unit in listOf(0xD800, 0xDC00)) {
            val value = charArrayOf(unit.toChar()).concatToString()
            assertEquals(unit, value.single().code)
            assertFailsWith<IllegalArgumentException> { reference.encodeIndexValue(value) }
        }
    }
}
