package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.assertMultiRecordPagingAndReplay
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MultiRecordPagingAndReplayTest {
    @Test
    fun newestWindowHandlesTiesAcrossBatchesAndFilters() = runTest {
        installIndexedDbForTests()
        val model = HistoryBoundsModel
        val store = IndexedDbDataStore.open("newest-window-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val versions = mutableMapOf<Int, ULong>()
            fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
            for (group in 0..2) {
                val ids = (1..30).filter { it % 3 == group }
                val batch = ids.map { id ->
                    key(id) to model.create { first with id.toString(); second with if (id % 2 == 0) "even" else "odd" }
                }
                val statuses = store.execute(model.add(*batch.toTypedArray())).statuses
                for ((index, id) in ids.withIndex()) versions[id] = assertIs<AddSuccess<*>>(statuses[index]).version
                assertEquals(1, ids.map(versions::getValue).distinct().size)
            }
            val expected = versions.keys.filter { it % 2 == 0 }.sortedWith(
                compareByDescending<Int> { versions.getValue(it) }.thenByDescending { it }
            )
            for (limit in listOf(1, 3, 7, 15, 20)) {
                val response = store.execute(model.scanUpdates(where = Equals(model.ref { second } with "even"),
                    orderedKeys = emptyList(), limit = limit.toUInt()))
                val rows = processUpdateResponse(response, emptyList())
                assertEquals(expected.take(limit).map(::key), rows.map { it.key })
                assertEquals(expected.take(limit).map(versions::getValue), rows.map { it.lastVersion })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun pagingAndReplayAgreeAcrossRecordLifetimes() = runTest {
        installIndexedDbForTests()
        val id = Random.nextInt()
        assertMultiRecordPagingAndReplay(
            open = { label -> IndexedDbDataStore.open("paging-replay-$id-$label", mapOf(1u to HistoryBoundsModel), keepAllVersions = true, keepUpdateHistoryIndex = true) },
            supportsReopen = true,
        )
    }
}
