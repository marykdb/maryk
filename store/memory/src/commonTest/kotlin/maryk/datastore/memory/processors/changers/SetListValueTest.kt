package maryk.datastore.memory.processors.changers

import maryk.core.clock.HLC
import maryk.datastore.memory.records.DataRecordHistoricValues
import maryk.datastore.memory.records.DataRecordNode
import maryk.datastore.memory.records.DataRecordValue
import maryk.datastore.memory.records.DeletedValue
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SetListValueTest {
    @Test
    fun replacingAlignedListKeepsNeighborsAndOnlyVersionsChangedItems() {
        val reference = TestMarykModel.ref { list }
        val before = DataRecordValue(byteArrayOf(0), "before", HLC(1uL))
        val after = DataRecordValue(byteArrayOf(-1), "after", HLC(1uL))
        val values = mutableListOf<DataRecordNode>(before, after)
        assertTrue(setListValue(values, reference, listOf(10, 20), 0, HLC(2uL), true))
        val first = values[2]
        assertFalse(setListValue(values, reference, listOf(10, 20), 2, HLC(3uL), true))
        assertTrue(setListValue(values, reference, listOf(10, 30), 2, HLC(4uL), true))
        values.forEach { it.commit() }
        assertSame(before, values.first())
        assertSame(after, values.last())
        assertSame(first, values[2])
        val history = assertIs<DataRecordHistoricValues<*>>(values[3]).history
        assertEquals(listOf(20, 30), history.map { assertIs<DataRecordValue<*>>(it).value })
    }

    @Test
    fun shrinkingListDeletesOnlyRemovedTailItems() {
        val version = HLC(1uL)
        val nextVersion = HLC(2uL)
        val listRef = TestMarykModel.ref { list }
        val values = mutableListOf<DataRecordNode>(
            DataRecordValue(listRef.toStorageByteArray(), 3, version),
            DataRecordValue(TestMarykModel.ref { list at 0u }.toStorageByteArray(), 10, version),
            DataRecordValue(TestMarykModel.ref { list at 1u }.toStorageByteArray(), 20, version),
            DataRecordValue(TestMarykModel.ref { list at 2u }.toStorageByteArray(), 30, version),
        )

        setListValue(values, listRef, listOf(10, 20), 3, nextVersion, keepAllVersions = false)

        assertEquals(4, values.size)
        assertEquals(2, assertIs<DataRecordValue<Int>>(values[0]).value)
        assertEquals(10, assertIs<DataRecordValue<Int>>(values[1]).value)
        assertEquals(20, assertIs<DataRecordValue<Int>>(values[2]).value)
        assertContentEquals(
            TestMarykModel.ref { list at 2u }.toStorageByteArray(),
            assertIs<DeletedValue<Int>>(values[3]).reference
        )
    }
}
