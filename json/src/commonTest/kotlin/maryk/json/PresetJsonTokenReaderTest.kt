package maryk.json

import maryk.json.JsonToken.EndArray
import maryk.json.JsonToken.EndObject
import maryk.json.JsonToken.FieldName
import maryk.json.JsonToken.SimpleStartArray
import maryk.json.JsonToken.SimpleStartObject
import maryk.json.JsonToken.Stopped
import maryk.json.JsonToken.Value
import maryk.json.ValueType.String
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.expect

class PresetJsonTokenReaderTest {
    @Test
    fun skippingAnObjectCapturesOnlyItsValueAndLeavesThePeerFieldReady() {
        val nested = listOf(SimpleStartObject, FieldName("inside"), SimpleStartArray, EndArray, EndObject)
        val peer = FieldName("next")
        val tokens = listOf(SimpleStartObject, FieldName("skip")) + nested + peer + nested + EndObject
        val reader = PresetJsonTokenReader(tokens)
        reader.nextToken()
        for (boundary in listOf(peer, EndObject)) {
            val skipped = mutableListOf<JsonToken>()
            reader.skipUntilNextField { skipped += it }
            assertEquals(nested, skipped)
            assertEquals(boundary, reader.currentToken)
        }
    }

    @Test
    fun returnPresetJsonTokens() {
        val tokens = listOf(
            SimpleStartObject,
            FieldName("a"),
            Value("1", String),
            FieldName("b"),
            SimpleStartArray,
            Value(1, ValueType.Int),
            Value(2, ValueType.Int),
            Value(3, ValueType.Int),
            EndArray,
            FieldName("c"),
            Value("3", String)
        )

        val tokenReader = PresetJsonTokenReader(
            tokens
        )

        var index = 0

        do {
            if (tokens.lastIndex > index) {
                tokenReader.currentToken.let {
                    expect(tokens[index]) { it }

                    if (it is FieldName && it.value == "b") {
                        tokenReader.skipUntilNextField()
                        index += 6
                    }
                }
            }

            tokenReader.nextToken()

            index++
        } while (tokenReader.currentToken !is Stopped)
    }
}
