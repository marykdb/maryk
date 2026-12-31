package maryk.core.values

import maryk.core.models.graph
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.MutableTypedValue
import maryk.core.properties.types.TypedValue
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.SimpleMarykTypeEnum
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ValueItemsTest {
    @Test
    fun stagedReplacementsMatchSequentialWritesAndKeepSourceRowsIntact() {
        val random = kotlin.random.Random(712)
        val indices = (1..96).map { it.toUInt() } + listOf(0u, Int.MAX_VALUE.toUInt(), UInt.MAX_VALUE)
        repeat(300) {
            val original = MutableValueItems()
            val staged = MutableValueItems()
            val expected = mutableMapOf<UInt, Any>()
            for (index in indices.shuffled(random)) {
                if (random.nextBoolean()) {
                    original[index] = "original-$index"
                    expected[index] = "original-$index"
                }
            }
            val before = original.list.toList()
            repeat(random.nextInt(1, 120)) {
                val index = indices.random(random)
                if (random.nextBoolean()) {
                    staged[index] = Unit
                    expected.remove(index)
                } else {
                    val value = "replacement-$it"
                    staged[index] = value
                    expected[index] = value
                }
            }
            val copy = original.mutableCopy()
            copy.applyReplacements(staged)
            assertEquals(expected.keys.sorted(), copy.map { it.index })
            assertEquals(expected, copy.associate { it.index to it.value })
            assertEquals(before, original.list)
        }
    }

    @Test
    fun narrowFlatSelectionsSkipMissingValuesAndRepeatedIndexes() {
        val fields = Sparse.graph { listOf(late, missing, early, early) }
        val dense = MutableValueItems((1..128).map { ValueItem(it.toUInt(), "v$it") }.toMutableList())
        val sparse = MutableValueItems(dense.list.filter { it.index % 2u == 0u }.toMutableList())
        assertEquals(listOf(2u, 119u, 121u), dense.copySelecting(fields).map { it.index })
        assertEquals(listOf(2u), sparse.copySelecting(fields).map { it.index })
        sparse[121u] = "last"
        val selected = sparse.copySelecting(fields)
        assertEquals(listOf(ValueItem(2u, "v2"), ValueItem(121u, "last")), selected.list)
        selected.remove(2u)
        assertEquals("v2", sparse[2u])
    }

    private object Sparse : RootDataModel<Sparse>() {
        val early by string(2u)
        val late by string(121u)
        val missing by string(119u)
    }

    @Test
    fun directAndSparseReadsMatchTheStoredItemsAfterMutations() {
        val row = MutableValueItems()
        val keys = listOf(1u, 2u, 3u, 7u, 31u, 256u, Int.MAX_VALUE.toUInt(), UInt.MAX_VALUE)
        val probes = keys.flatMap { listOf(it - 1u, it, it + 1u) }
        fun checkReads() {
            for (key in probes) {
                val expected = row.list.firstOrNull { it.index == key }
                assertSame(expected, row.getValueItem(key))
                assertEquals(expected?.value, row[key])
                assertEquals(expected != null, row.contains(key))
            }
        }
        checkReads()
        for (key in keys.reversed()) {
            row[key] = "v$key"
            checkReads()
        }
        for (key in keys) {
            row.remove(key)
            checkReads()
        }
    }

    @Test
    fun seekIntoSparseRowsPreservesOrderOwnershipAndUnsortedGraphs() {
        val values = MutableValueItems((1..64).map { ValueItem((it * 2).toUInt(), "v$it") }.toMutableList())
        val tail = values.copySelecting(RootPropRefGraph<Sparse>(listOf(Sparse.missing, Sparse.late)))
        assertTrue(tail.list.isEmpty())
        values[121u] = "last"
        val projected = values.copySelecting(RootPropRefGraph<Sparse>(listOf(Sparse.missing, Sparse.late)))
        assertEquals(listOf(ValueItem(121u, "last")), projected.list)
        val unsorted = values.copySelecting(RootPropRefGraph<Sparse>(listOf(Sparse.late, Sparse.early)))
        assertEquals(listOf(ValueItem(2u, "v1"), ValueItem(121u, "last")), unsorted.list)
        val repeated = RootPropRefGraph<Sparse>(List(10) { listOf(Sparse.late, Sparse.missing, Sparse.early) }.flatten())
        assertEquals(unsorted.list, values.copySelecting(repeated).list)
        projected[121u] = "changed"
        assertEquals("last", values[121u])
        assertNull(values[UInt.MAX_VALUE])
        assertNull(values[0u])
    }
    @Test
    fun copyingIntoEmptyItemsKeepsOwnedOrderAndOmitsDeletionMarkers() {
        val source = MutableValueItems(ValueItem(2u, "two"), ValueItem(4u, "four"))
        val target: IsValueItems = MutableValueItems()
        val copied = target.copyAdding(source)
        source[2u] = "changed"
        assertEquals(listOf(ValueItem(2u, "two"), ValueItem(4u, "four")), copied.toList())

        val markers = MutableValueItems(
            ValueItem(2u, Unit),
            ValueItem(3u, TypedValue(SimpleMarykTypeEnum.S3, Unit)),
            ValueItem(4u, "four"),
        )
        assertEquals(listOf(ValueItem(4u, "four")), target.copyAdding(markers).toList())
    }

    @Test
    fun typedDeletionOfAnAbsentFieldDoesNotCreateAValue() {
        val items = MutableValueItems()
        items += ValueItem(2u, TypedValue(SimpleMarykTypeEnum.S3, Unit))
        assertFalse(items.contains(2u))
    }

    @Test
    fun bulkItemsHaveTheSameLookupAndIterationOrderAsIndividualWrites() {
        val items = MutableValueItems(ValueItem(7u, "seven"), ValueItem(1u, "one"), ValueItem(3u, "three"))
        items[2u] = "two"
        assertEquals(listOf(1u, 2u, 3u, 7u), items.map { it.index })
        for (item in items) assertEquals(item, items.getValueItem(item.index))
        assertFailsWith<IllegalArgumentException> { ValueItems(ValueItem(1u, "one"), ValueItem(1u, "ambiguous")) }
    }

    @Test
    fun oversizedIndexDoesNotWrapInSearch() {
        val items = ValueItems(
            ValueItem(1u, "one"),
            ValueItem(2u, "two")
        )

        assertNull(items[UInt.MAX_VALUE])
        assertNull(items.getValueItem(UInt.MAX_VALUE))
        assertFalse(items.contains(UInt.MAX_VALUE))
    }

    @Test
    fun absentChangeToUnitCreatesDeletionMarker() {
        val source = ValueItems(ValueItem(1u, "old"))
        val changes = MutableValueItems()

        changes.copyFromOriginalAndChange(source, 1u) { _, _ -> Unit }

        assertEquals(Unit, changes[1u])
    }

    @Test
    fun existingChangeToUnitRetainsDeletionMarker() {
        val changes = MutableValueItems(ValueItem(1u, "new"))

        changes.copyFromOriginalAndChange(ValueItems(ValueItem(1u, "old")), 1u) { _, _ -> Unit }

        assertEquals(Unit, changes[1u])
    }

    @Test
    fun copiesNestedValuesInsideCollectionsWhenChangingFromOriginal() {
        val embedded = Values(EmbeddedMarykModel, ValueItems(ValueItem(1u, "old")))
        val source = ValueItems(ValueItem(1u, listOf(embedded)))
        val changes = MutableValueItems()
        var copiedList: MutableList<*>? = null

        changes.copyFromOriginalAndChange(source, 1u) { _, newValue ->
            copiedList = newValue as MutableList<*>
            null
        }

        val list = copiedList ?: error("Expected copied list")
        val copiedEmbedded = list.single() as Values<*>
        assertEquals("old", copiedEmbedded.values[1u])
        assertTrue(copiedEmbedded.values !== embedded.values)
        assertEquals(list, changes[1u])
    }

    @Test
    fun copiesTypedValueNestedValueWhenChangingFromOriginal() {
        val embedded = Values(EmbeddedMarykModel, ValueItems(ValueItem(1u, "typed")))
        val typed = TypedValue(SimpleMarykTypeEnum.S3, embedded)
        val source = ValueItems(ValueItem(1u, typed))
        val changes = MutableValueItems()
        var copiedTyped: MutableTypedValue<*, *>? = null

        changes.copyFromOriginalAndChange(source, 1u) { _, newValue ->
            copiedTyped = newValue as MutableTypedValue<*, *>
            null
        }

        val copied = copiedTyped ?: error("Expected copied typed value")
        assertSame(SimpleMarykTypeEnum.S3, copied.type)
        val copiedEmbedded = copied.value as Values<*>
        assertEquals("typed", copiedEmbedded.values[1u])
        assertTrue(copiedEmbedded.values !== embedded.values)
        assertEquals(copied, changes[1u])
    }
}
