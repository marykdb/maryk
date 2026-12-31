package maryk.core.properties.graph

import kotlinx.datetime.LocalTime
import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.asValues
import maryk.core.models.graph
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.wrapper.FlexBytesDefinitionWrapper
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import maryk.core.query.RequestContext
import maryk.core.query.dsl.SelectedField
import maryk.core.query.dsl.requestedFields
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.values.ValueItem
import maryk.core.values.ValueItems
import kotlin.test.assertEquals
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.expect


class RootPropRefGraphTest {
    @Test
    fun largeFlatGraphsFindBoundaryFieldsAndRejectMissingIndexes() {
        val wide = TestMarykModel.graph { List(32) { string } + listOf(uint, reference) }
        assertTrue(wide.contains(TestMarykModel.ref { string }))
        assertTrue(wide.contains(TestMarykModel.ref { uint }))
        assertTrue(wide.contains(TestMarykModel.ref { reference }))
        assertFalse(wide.contains(TestMarykModel.ref { int }))
        assertFalse(wide.contains(alias(TestMarykModel.string.ref(), TestMarykModel.int.ref())))
    }

    @Test
    fun wideSelectionsDeduplicateStorageWithoutReorderingRequestedPaths() {
        val fields = TestMarykModel.graph {
            listOf(string, int, uint, double, dateTime, bool, enum, list, set, map, valueObject, reference)
        }.properties
        for (size in listOf(8, 9, fields.size)) {
            val ordered = fields.take(size)
            val requested = ordered.reversed() + ordered.first() + ordered.last()
            val selection = TestMarykModel.select { +requested }

            assertEquals(ordered, selection.properties)
            assertEquals(requested, selection.requestedFields(TestMarykModel).map { (it as SelectedField.Node).node })
            assertEquals(selection, RootPropRefGraph.asValues(selection).toDataObject())
        }
        val repeated = TestMarykModel.select { repeat(16) { +string } }
        assertEquals(TestMarykModel.graph { listOf(string) }, repeated)
        assertEquals(16, repeated.requestedFields(TestMarykModel).size)
    }

    @Test
    fun wideMixedSelectionsKeepDistinctMapKeys() {
        val selection = TestMarykModel.select {
            +string
            +int
            +uint
            +double
            +dateTime
            +bool
            +list
            +set
            +incMap[2u]
            +incMap[3u]
        }
        assertTrue(selection.contains(TestMarykModel.ref { incMap.at(2u) }))
        assertTrue(selection.contains(TestMarykModel.ref { incMap.at(3u) }))
        assertFalse(selection.contains(TestMarykModel.ref { incMap.at(4u) }))
    }

    @Test
    fun omittedAndExplicitlyEmptyGraphsKeepIndependentPlans() {
        val values = RootPropRefGraph.asValues(TestMarykModel.graph { emptyList() })
        val explicit = values.toDataObject()
        val omitted = values.copy(values = ValueItems()).toDataObject()
        assertTrue(explicit.properties.isEmpty())
        assertEquals(explicit, omitted)
        val adapter = RootPropRefGraph.Adapter<String>()
        assertEquals("explicit", explicit.prepared(adapter) { "explicit" })
        assertEquals("omitted", omitted.prepared(adapter) { "omitted" })
    }

    @Test
    fun decodedGraphOwnsItsSortedNodes() {
        val expected = TestMarykModel.graph { listOf(string, int) }
        val values = RootPropRefGraph.asValues(expected)
        for (order in listOf(expected.properties, expected.properties.reversed())) {
            val wire = requireNotNull(RootPropRefGraph.properties.toSerializable!!(order, null)).toMutableList()
            val decoded = values.copy(values = ValueItems(ValueItem(RootPropRefGraph.properties.index, wire))).toDataObject()
            wire.clear()
            assertEquals(expected, decoded)
        }
    }

    @Test
    fun rootGraphsRoundTripThroughObjectValues() {
        val expected = TestMarykModel.graph { listOf(string, int) }
        assertEquals(expected, RootPropRefGraph.asValues(expected).toDataObject())
        assertEquals(graph, RootPropRefGraph.asValues(graph).toDataObject())
    }

    @Test
    fun addingAPrebuiltSelectionPreservesTheFirstPathAndRequestOrder() {
        val other = TestMarykModel.select { +string }
        val selection = TestMarykModel.select {
            +int
            +other
            +int
        }

        assertEquals(TestMarykModel.graph { listOf(string, int) }, selection)
        val paths = selection.requestedFields(TestMarykModel).map { (it as SelectedField.Node).node }
        assertEquals(listOf(TestMarykModel.int, TestMarykModel.string, TestMarykModel.int), paths)
    }

    @Test
    fun singleLeafSnapshotsTheSourceAndPreservesListBounds() {
        val source = mutableListOf<IsPropRefGraphNode<TestMarykModel>>(TestMarykModel.string)
        val snapshot = TestMarykModel.graph { source }
        source[0] = TestMarykModel.int

        assertEquals(TestMarykModel.select { +string }, snapshot)
        assertEquals(1, snapshot.properties.size)
        assertSame(TestMarykModel.string, snapshot.properties[0])
        assertFailsWith<IndexOutOfBoundsException> { snapshot.properties[-1] }
        assertFailsWith<IndexOutOfBoundsException> { snapshot.properties[1] }
    }

    @Test
    fun singleLeafPlansStayLocalToTheGraphAndAdapter() {
        val selected = TestMarykModel.select { +string }
        val adapter = RootPropRefGraph.Adapter<Any>()
        val plan = Any()
        assertSame(plan, selected.prepared(adapter) { plan })
        assertEquals("other", selected.prepared(RootPropRefGraph.Adapter<String>()) { "other" })
        assertSame(plan, selected.prepared(adapter) { error("Expected the cached plan") })
        assertEquals("new", TestMarykModel.graph { listOf(string) }.prepared(adapter) { "new" })
    }

    @Test
    fun rootScalarSubclassesRetainTheirCustomReferencePaths() {
        val selected = TestMarykModel.graph { listOf(string) }
        assertFalse(selected.contains(alias(TestMarykModel.string.ref(), TestMarykModel.int.ref())))
        val unselected = TestMarykModel.graph { listOf(int) }
        assertTrue(unselected.contains(alias(TestMarykModel.string.ref(), TestMarykModel.int.ref())))
    }

    private fun <T : Any, TO : Any, D : FlexBytesDefinitionWrapper<T, TO, *, *, *>, P : AnyPropertyReference> alias(
        reference: ValueWithFlexBytesPropertyReference<T, TO, D, P>,
        target: AnyPropertyReference,
    ): ValueWithFlexBytesPropertyReference<T, TO, D, P> =
        object : ValueWithFlexBytesPropertyReference<T, TO, D, P>(reference.propertyDefinition, reference.parentReference) {
            override fun unwrap(listToUse: MutableList<IsPropertyReference<*, *, *>>?): List<IsPropertyReference<*, *, in Any>> =
                target.unwrap(listToUse)
        }

    private val graph = TestMarykModel.graph {
        listOf(
            string,
            set,
            map[LocalTime(12, 34, 56)],
            incMap[2u],
            graph(embeddedValues) {
                listOf(
                    value,
                    graph(model) {
                        listOf(value)
                    }
                )
            }
        )
    }

    private val context = RequestContext(
        dataModels = mapOf(
            TestMarykModel.Meta.name to DataModelReference(TestMarykModel),
        ),
        dataModel = TestMarykModel
    )

    @Test
    fun selectionKeepsTheOriginalWireGraph() {
        val selected = TestMarykModel.select { +graph.properties }
        assertEquals(graph, selected)
        assertEquals(selected, graph)
        assertEquals(graph.hashCode(), selected.hashCode())
        checkProtoBufConversion(selected, RootPropRefGraph, { context })
        assertEquals(checkJsonConversion(graph, RootPropRefGraph, { context }),
            checkJsonConversion(selected, RootPropRefGraph, { context }))
        assertEquals(checkYamlConversion(graph, RootPropRefGraph, { context }),
            checkYamlConversion(selected, RootPropRefGraph, { context }))
    }

    @Test
    fun containsReference() {
        assertTrue(graph.contains(TestMarykModel.ref { string }))
        assertFalse(graph.contains(TestMarykModel.ref { int }))

        assertTrue(graph.contains(TestMarykModel.ref { map }))
        assertTrue(graph.contains(TestMarykModel.ref { map.at(LocalTime(12, 34, 56)) }))
        assertFalse(graph.contains(TestMarykModel.ref { map.at(LocalTime(1, 2, 3)) }))

        assertTrue(graph.contains(TestMarykModel.ref { incMap }))
        assertTrue(graph.contains(TestMarykModel.ref { incMap.at(2u) }))
        assertFalse(graph.contains(TestMarykModel.ref { incMap.at(3u) }))

        assertTrue(graph.contains(TestMarykModel.ref { embeddedValues }))
        assertTrue(graph.contains(TestMarykModel.ref { embeddedValues { value } }))
    }

    @Test
    fun convertToProtoBufAndBack() {
        checkProtoBufConversion(this.graph, RootPropRefGraph, { this.context })
    }

    @Test
    fun convertToJSONAndBack() {
        checkJsonConversion(this.graph, RootPropRefGraph, { this.context })
    }

    @Test
    fun convertToYAMLAndBack() {
        expect(
            """
            - string
            - set
            - 'map[12:34:56]'
            - embeddedValues:
              - value
              - model:
                - value
            - incMap[2]

            """.trimIndent()
        ) {
            checkYamlConversion(this.graph, RootPropRefGraph, { this.context })
        }
    }
}
