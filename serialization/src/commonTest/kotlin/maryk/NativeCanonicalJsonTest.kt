package maryk

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import kotlin.test.Test
import kotlin.test.assertEquals

class NativeCanonicalJsonTest {
    @Test
    fun nativeSetsKeepCanonicalEscapedOrderAcrossSizesAndInsertionOrders() {
        val definition = SetDefinition(valueDefinition = StringDefinition())
        val strings = listOf("z", "a", "\n", " ", "\"", "\\", "Ω", "🙂")
        for (size in 1..strings.size) {
            val values = strings.take(size)
            val expected = JsonArray(values.map { JsonPrimitive(it) }.sortedBy { it.toString() })
            assertEquals(expected, definition.toJson(values.toSet()))
            assertEquals(expected, definition.toJson(values.reversed().toSet()))
        }
    }
}
