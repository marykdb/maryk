package maryk.datastore.memory.records

import maryk.core.clock.HLC
import maryk.datastore.memory.records.DataStore.UpdateHistoryRecord
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateHistoryIterationTest {
    @Test
    fun lazyHistoryMatchesStableVersionAndUnsignedKeySortingWithCursorBounds() {
        val store = DataStore<SimpleMarykModel>(true, true)
        val random = Random(1234)
        val expectedUpdates = mutableMapOf<Pair<ULong, Int>, Boolean>()
        fun addHit(version: ULong, key: Int, isHardDelete: Boolean) {
            expectedUpdates[version to key] = isHardDelete
            store.addToUpdateHistory(HLC(version), byteArrayOf(key.toByte()), isHardDelete)
        }
        addHit(2uL, 15, false)
        addHit(5uL, 127, false)
        addHit(9uL, 127, false)
        addHit(5uL, 255, false)
        repeat(500) { index ->
            addHit(random.nextInt(1, 10).toULong(), random.nextInt(256), isHardDelete = index % 2 == 0)
        }
        // Replace indexed entries in both the append vector and the backdated tree.
        addHit(5uL, 127, true)
        addHit(5uL, 255, true)
        addHit(ULong.MAX_VALUE, 0, false)
        addHit(ULong.MAX_VALUE, 255, true)
        fun UpdateHistoryRecord.asExpectedEntry() = (version to keyBytes.single().toUByte().toInt()) to isHardDelete
        val byVersion = compareByDescending<Pair<Pair<ULong, Int>, Boolean>> { it.first.first }
        val descending = expectedUpdates.toList().sortedWith(byVersion.thenByDescending { it.first.second })
        val sorted = expectedUpdates.toList().sortedWith(byVersion.thenBy { it.first.second })
        for (from in listOf(0uL, 4uL, 11uL)) {
            for (to in listOf(0uL, 5uL, ULong.MAX_VALUE)) {
                assertEquals(descending.filter { it.first.first <= to },
                    store.updateHistoryAtOrBefore(to).map { it.asExpectedEntry() }.toList())
                for (after in listOf(null, 0, 127, 255)) {
                    val expected = sorted.filter { (position) ->
                        val (version, key) = position
                        version in from..to && (version != to || after == null || key > after)
                    }
                    val actual = store.scanUpdateHistory(from, to, after?.let { byteArrayOf(it.toByte()) })
                    assertEquals(expected, actual.map { it.asExpectedEntry() }.toList())
                }
            }
        }
    }

    @Test
    fun backdatedUpdatesAreIsolatedWhenStagingAnAtomicChange() {
        val store = DataStore<SimpleMarykModel>(true, true)
        val key = byteArrayOf(127)
        store.addToUpdateHistory(HLC(8uL), key)
        store.addToUpdateHistory(HLC(5uL), key)
        val copy = store.copyForAtomic(emptySet()) {}
        val snapshot = copy.scanUpdateHistory(0uL, ULong.MAX_VALUE, null)
        copy.addToUpdateHistory(HLC(5uL), key, true)
        copy.addToUpdateHistory(HLC(4uL), key)
        store.addToUpdateHistory(HLC(9uL), key)

        fun Sequence<UpdateHistoryRecord>.versions() = map { it.version to it.isHardDelete }.toList()
        assertEquals(listOf(9uL to false, 8uL to false, 5uL to false), store.updateHistoryAtOrBefore(9uL).versions())
        assertEquals(listOf(8uL to false, 5uL to true, 4uL to false), copy.updateHistoryAtOrBefore(9uL).versions())
        assertEquals(listOf(8uL to false, 5uL to false), snapshot.versions())
    }

    @Test
    fun firstPageSeeksDirectlyWithoutMaterializingTheFullIndex() {
        var probes = 0
        val history = object : AbstractList<UpdateHistoryRecord>() {
            override val size = 1_000_000
            override fun get(index: Int): UpdateHistoryRecord {
                probes++
                return UpdateHistoryRecord((size - index).toULong(), byteArrayOf(1))
            }
        }
        val page = history.scanUpdateHistory(0uL, 500_000uL).take(2).toList()
        assertEquals(listOf(500_000uL, 499_999uL), page.map { it.version })
        assertTrue(probes < 50, "History page inspected $probes entries")
    }
}
