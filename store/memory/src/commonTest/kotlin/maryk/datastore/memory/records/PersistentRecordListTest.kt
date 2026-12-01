package maryk.datastore.memory.records

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class PersistentRecordListTest {
    @Test
    fun keepsOrderedRangesAndRanksAcrossSharedInsertsAndDeletes() {
        val expected = mutableListOf<Int>()
        val records = PersistentRecordList<Int>()
        val random = Random(13482)
        for (key in (1..2000).shuffled(random)) {
            val position = expected.binarySearch(key)
            assertEquals(position, records.binarySearch { it.compareTo(key) })
            expected.add(-position - 1, key)
            records.add(-position - 1, key)
        }
        val snapshot = records.fork()
        repeat(1500) {
            val index = random.nextInt(expected.size)
            assertEquals(expected.removeAt(index), records.removeAt(index))
        }
        val start = 107
        assertEquals(expected.drop(start), records.iterateFrom(start).asSequence().toList())
        assertEquals(expected.take(start + 1).asReversed(), records.iterateFrom(start, reverse = true).asSequence().toList())
        assertEquals((1..2000).toList(), snapshot.iterateFrom(0).asSequence().toList())
    }
}
