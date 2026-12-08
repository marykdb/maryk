package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.UpdateHistoryCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.ChangeUpdate
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private object BatchHistoryRecord : RootDataModel<BatchHistoryRecord>() {
    val cohort by string(1u)
    val payload by string(2u)
    val audit by string(3u)
}

class RetainedBatchObservationTest {
    @Test
    fun projectedPagesAgreeWithAcknowledgedWritesAcrossEveryBatchBoundary() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = BatchHistoryRecord
        val store = IndexedDbDataStore.open(
            "maryk-retained-log-observation-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val fixtures = List(3) { index ->
                Key<BatchHistoryRecord>(ByteArray(16).also { it[it.lastIndex] = (index + 1).toByte() })
            }
            val created = store.execute(model.add(*fixtures.mapIndexed { index, key ->
                key to model.create {
                    cohort with if (index == 1) "excluded" else "included"
                    payload with "initial"
                    audit with "initial"
                }
            }.toTypedArray())).statuses.map { assertIs<AddSuccess<BatchHistoryRecord>>(it) }
            val fromVersion = created.maxOf { it.version } + 1uL
            val expected = mutableListOf<Triple<Key<BatchHistoryRecord>, ULong, Change>>()
            repeat(75) { index ->
                val key = fixtures[index % fixtures.size]
                val selected = index % 5 != 0
                val delta = if (selected) Change(model.payload.ref() with "revision-$index")
                    else Change(model.audit.ref() with "audit-$index")
                val status = assertIs<ChangeSuccess<BatchHistoryRecord>>(
                    store.execute(model.change(key.change(delta))).statuses.single(),
                )
                if (index % fixtures.size != 1 && selected) expected += Triple(key, status.version, delta)
            }
            for (limit in listOf(1u, 7u, 16u, 25u, 45u)) {
                var cursor: UpdateHistoryCursor? = null
                val actual = mutableListOf<Triple<Key<BatchHistoryRecord>, ULong, Change>>()
                do {
                    val page = store.execute(model.scanUpdateHistory(
                        where = Equals(model.cohort.ref() with "included"),
                        select = model.graph { listOf(payload) },
                        limit = limit, fromVersion = fromVersion, cursor = cursor,
                    ))
                    assertTrue(page.updates.size <= limit.toInt())
                    assertTrue(actual.size + page.updates.size <= expected.size)
                    for (event in page.updates) {
                        val change = assertIs<ChangeUpdate<BatchHistoryRecord>>(event)
                        actual += Triple(change.key, change.version, assertIs<Change>(change.changes.single()))
                    }
                    cursor = page.nextCursor
                } while (cursor != null)
                assertEquals(expected.asReversed(), actual, "page limit $limit")
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun wideSnapshotKeepsItsSingleEventSemanticsBetweenSmallEvents() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = BatchHistoryRecord
        val store = IndexedDbDataStore.open(
            "maryk-retained-log-wide-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val small = assertIs<AddSuccess<BatchHistoryRecord>>(store.execute(model.add(
                model.create { cohort with "included"; payload with "small"; audit with "small" },
            )).statuses.single()).key
            val wide = assertIs<AddSuccess<BatchHistoryRecord>>(store.execute(model.add(
                model.create { cohort with "included"; payload with "small output"; audit with "x".repeat(300_000) },
            )).statuses.single()).key
            val keys = listOf(small, wide, small, wide, small)
            val versions = keys.mapIndexed { index, key ->
                assertIs<ChangeSuccess<BatchHistoryRecord>>(store.execute(model.change(
                    key.change(Change(model.payload.ref() with "revision-$index")),
                )).statuses.single()).version
            }
            val actual = store.execute(model.scanUpdateHistory(
                where = Equals(model.cohort.ref() with "included"), select = model.graph { listOf(payload) },
                fromVersion = versions.first(), limit = 10u,
            )).updates
            assertEquals(versions.asReversed(), actual.map { it.version })
            assertEquals(keys.asReversed(), actual.map { assertIs<ChangeUpdate<BatchHistoryRecord>>(it).key })
        } finally {
            store.close()
        }
    }
}
