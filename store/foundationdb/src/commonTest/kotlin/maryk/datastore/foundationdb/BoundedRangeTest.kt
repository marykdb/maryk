package maryk.datastore.foundationdb

import maryk.datastore.foundationdb.processors.helpers.forEachInRangeBatch
import maryk.datastore.test.SelectedCollectionRecord
import maryk.foundationdb.Range
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.uuid.Uuid

class BoundedRangeTest {
    @Test
    fun largeValuesResumeInBothDirectionsBeforeTheRowLimit() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "bounded-range", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SelectedCollectionRecord),
        )
        try {
            val prefix = store.getTableDirs(1u).tablePrefix
            val range = Range.startsWith(prefix)
            val ids = (0 until 20).toList()
            val value = ByteArray(64 * 1024)
            store.runTransaction(1u) { tr ->
                for (id in ids) tr.set(prefix + id.toByte(), value)
                for (reverse in listOf(false, true)) {
                    val seen = mutableListOf<Int>()
                    val pages = mutableListOf<Int>()
                    var remaining = range
                    do {
                        val result = tr.forEachInRangeBatch(remaining, reverse, prepareBatch = { pages += it.size }) {
                            seen += it.key.last().toInt()
                            true
                        }
                        assertFalse(result.stoppedByCallback)
                        if (result.completed) break
                        val last = checkNotNull(result.lastKey)
                        remaining = if (reverse) Range(range.begin, last) else Range(last + 0.toByte(), range.end)
                        check(seen.size <= ids.size)
                    } while (true)
                    assertEquals(listOf(16, 4), pages)
                    assertEquals(if (reverse) ids.reversed() else ids, seen)
                }
                tr.clear(range)
            }
        } finally {
            store.close()
        }
    }
}
