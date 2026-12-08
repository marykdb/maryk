package maryk.datastore.memory.records

import maryk.core.clock.HLC
import maryk.core.properties.types.Key
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoricalVisibilityTest {
    private fun record(keyByte: Int, version: ULong) = DataRecord<SimpleMarykModel>(
        Key(byteArrayOf(keyByte.toByte())), emptyList(), HLC(version), HLC(version),
    )

    private fun DataStore<SimpleMarykModel>.recordsAt(
        version: HLC, start: ByteArray? = null, inclusive: Boolean = true, reverse: Boolean = false,
    ): List<DataRecord<SimpleMarykModel>> {
        val result = mutableListOf<DataRecord<SimpleMarykModel>>()
        forEachHistoricalRecordFrom(version, start, inclusive, reverse, withinRange = { true }) { record, _ ->
            result.add(record)
        }
        return result
    }

    @Test
    fun currentOnlyHistoryExcludesLaterCreationsAndKeepsUnsignedKeyOrder() {
        val store = DataStore<SimpleMarykModel>(true, false)
        val first = record(1, 1uL)
        val later = record(127, 3uL)
        val last = record(255, 2uL)
        store.records.addAll(listOf(first, later, last))

        assertEquals(emptyList(), store.recordsAt(HLC(0uL)))
        assertEquals(listOf(first), store.recordsAt(HLC(1uL)))
        assertEquals(listOf(first, last), store.recordsAt(HLC(2uL)))
        assertEquals(listOf(first, later, last), store.recordsAt(HLC(3uL)))
        assertEquals(listOf(first, later, last), store.records)
    }

    @Test
    fun archivedIncarnationsMergeInKeyOrderOnlyInsideTheirVisibilityWindow() {
        val store = DataStore<SimpleMarykModel>(true, false)
        val oldest = record(127, 1uL)
        val previous = record(127, 3uL)
        val current = record(127, 5uL)
        val first = record(1, 1uL)
        val last = record(255, 1uL)
        store.records.addAll(listOf(first, current))
        listOf(
            DataStore.HardDeletedRecord(oldest, HLC(2uL)),
            DataStore.HardDeletedRecord(last, HLC(6uL)),
            DataStore.HardDeletedRecord(previous, HLC(4uL)),
        ).forEach(store::archive)

        assertEquals(listOf(oldest, previous, current), store.getRecordHistoryByKey(current.key.bytes, null))
        assertEquals(listOf(oldest, previous), store.getRecordHistoryByKey(current.key.bytes, HLC(3uL)))
        assertEquals(listOf(first, oldest, last), store.recordsAt(HLC(1uL)))
        assertEquals(listOf(first, last), store.recordsAt(HLC(2uL)))
        assertEquals(listOf(first, previous, last), store.recordsAt(HLC(3uL)))
        assertEquals(listOf(previous, first), store.recordsAt(
            HLC(3uL), last.key.bytes, inclusive = false, reverse = true,
        ))
        assertEquals(listOf(first, last), store.recordsAt(HLC(4uL)))
        assertEquals(listOf(first, current, last), store.recordsAt(HLC(5uL)))
        assertEquals(listOf(first, current), store.recordsAt(HLC(6uL)))
        assertEquals(listOf(first, current), store.records)
    }
}
