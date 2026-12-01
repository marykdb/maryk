package maryk.core.values

import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import kotlin.test.Test
import kotlin.test.assertEquals

class MutableValueItemsJvmTest {
    @Test
    fun concreteCopyMethodsLinkAcrossModuleBoundaries() {
        val source = MutableValueItems(ValueItem(2u, "two"), ValueItem(4u, "four"))
        val added = MutableValueItems().copyAdding(source)
        val projected = source.copySelecting(Projection.graph { listOf(first) })

        source[2u] = "changed"
        assertEquals(listOf(ValueItem(2u, "two"), ValueItem(4u, "four")), added.toList())
        assertEquals(listOf(ValueItem(2u, "two")), projected.toList())
    }

    private object Projection : RootDataModel<Projection>() {
        val first by string(2u)
        val second by string(4u)
    }
}
