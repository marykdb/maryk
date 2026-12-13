package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.metric.ValueCount
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.GetUpdateHistoryRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.requireAllSuccessful
import maryk.core.query.responses.requireSingleSuccess
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.exists
import maryk.datastore.shared.getMetadata
import maryk.datastore.shared.getMetadataByKeys
import maryk.datastore.shared.getOrThrow
import maryk.datastore.shared.hasAny
import maryk.datastore.shared.historyEntries
import maryk.datastore.shared.historyPages
import maryk.datastore.shared.historyStates
import maryk.datastore.shared.observeOne
import maryk.datastore.shared.observeRows
import maryk.datastore.shared.readAtSnapshot
import maryk.datastore.shared.scanFirstOrNull
import maryk.datastore.shared.scanKeys
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.SimpleMarykModel

class ReadViewsTest {
    private val model = SimpleMarykModel

    private class Reads(private val store: InMemoryDataStore) : IsDataStore by store, SnapshotVersionProvider {
        var captures = 0
        var opened = 0
        var closed = 0
        var historyReads = 0
        var repeatPage = false
        var fail = false
        var forcedGet: ValuesResponse<*>? = null
        val batches = mutableListOf<Int>()
        val projections = mutableListOf<Int?>()
        val limits = mutableListOf<UInt>()
        val aggregated = mutableListOf<Boolean>()

        override suspend fun captureSnapshotVersion(): ULong {
            captures++
            return store.captureSnapshotVersion()
        }

        override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
            if (fail) throw RequestException("Read failed")
            when (request) {
                is GetRequest<*> -> {
                    projections += request.select?.properties?.size
                    batches.add(request.keys.size)
                    @Suppress("UNCHECKED_CAST")
                    forcedGet?.let { return it as RP }
                }
                is ScanRequest<*> -> {
                    projections += request.select?.properties?.size
                    limits += request.limit
                    aggregated += request.aggregations != null
                }
                is GetUpdateHistoryRequest<*> -> {
                    historyReads++
                    if (repeatPage) {
                        check(historyReads <= 3)
                        @Suppress("UNCHECKED_CAST")
                        return store.execute(request.copy(cursor = null)) as RP
                    }
                }
            }
            return store.execute(request)
        }

        override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
            request: RQ,
        ): Flow<IsUpdateResponse<DM>> {
            opened++
            return flow {
                try {
                    emitAll(store.executeFlow(request))
                } finally {
                    closed++
                }
            }
        }
    }

    private suspend fun withStore(index: Boolean = true, test: suspend (Reads) -> Unit) {
        val store = InMemoryDataStore.open(
            dataModelsById = mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = index,
        )
        try {
            test(Reads(store))
        } finally {
            store.close()
        }
    }

    @Test
    fun capturedOnceEvenWhenFlowCollectedAfterAnotherWrite() = runTest {
        withStore { store ->
            val added = store.execute(model.add(model.create { value with "haha-one" })).requireSingleSuccess()
            val key = added.key
            val query = model.scan(allowTableScan = true)
            val (cutoff, rows) = store.readAtSnapshot {
                assertTrue(version >= added.version)
                store.execute(model.change(key.change(Change(model.ref { value } with "haha-two")))).requireSingleSuccess()
                assertEquals(added.version, getOrNull(model, key)?.lastVersion)
                assertEquals(added.version, execute(query).values.single().lastVersion)
                version to scanRows(query)
            }
            assertEquals("haha-two", store.getOrThrow(model, key).values { value })
            assertEquals(added.version, rows.toList().single().lastVersion)
            assertEquals(1, store.captures)
            val noWatermark = object : IsDataStore by store {}
            assertFailsWith<RequestException> { noWatermark.readAtSnapshot { version } }
            assertEquals(added.version, noWatermark.readAtSnapshot(cutoff) { getOrThrow(model, key).lastVersion })
            val noHistory = object : IsDataStore by store { override val keepAllVersions = false }
            assertFailsWith<RequestException> { noHistory.readAtSnapshot(cutoff) { version } }
            assertEquals(1, store.captures)
        }
    }

    @Test
    fun probesProjectNoPropertiesAndKeepFailuresDistinctFromAbsence() = runTest {
        withStore { store ->
            val key = store.execute(model.add(model.create { value with "haha-one" })).requireSingleSuccess().key
            val query = model.scan(allowTableScan = true, select = model.graph { listOf(value) }, limit = 7u)
            assertTrue(store.exists(model, key))
            assertEquals(key, store.getMetadata(model, key)?.key)
            assertTrue(store.hasAny(query))
            assertEquals(listOf(key), store.scanKeys(query).toList())
            assertEquals(key, store.scanFirstOrNull(query)?.key)
            assertEquals(listOf<Int?>(0, 0, 0, 0, 1), store.projections)
            assertEquals(listOf(1u, 7u, 1u), store.limits)
            store.fail = true
            assertEquals("Read failed", assertFailsWith<RequestException> { store.getOrThrow(model, key) }.message)
            assertFailsWith<RequestException> { store.exists(model, key) }
            assertFailsWith<RequestException> { store.hasAny(query) }
        }
    }

    @Test
    fun metadataUsesOneEmptyProjectionPerDistinctBatch() = runTest {
        withStore { store ->
            val added = store.execute(model.add(*(1..5).map { n ->
                model.create { value with "haha-$n" }
            }.toTypedArray())).requireAllSuccessful()
            val keys = added.map { it.key }
            assertTrue(store.getMetadataByKeys(model, emptyList()).isEmpty())
            assertFailsWith<IllegalArgumentException> { store.getMetadataByKeys(model, keys, batchSize = 0u) }
            val rows = store.getMetadataByKeys(model, keys + keys.reversed(), batchSize = 2u)
            assertEquals(keys, rows.keys.toList())
            assertEquals(added.map { it.version }, rows.values.map { it.lastVersion })
            assertEquals(listOf(2, 2, 1), store.batches)
            assertEquals(listOf<Int?>(0, 0, 0), store.projections)
        }
    }

    @Test
    fun keyProbesSkipUnusedAggregationsUnlessBoundByACursor() = runTest {
        withStore { store ->
            store.execute(model.add(model.create { value with "haha-one" }, model.create { value with "haha-two" }))
            val query = model.scan(allowTableScan = true, limit = 1u, select = model.graph { listOf(value) },
                aggregations = Aggregations("count" to ValueCount(model.ref { value })))
            val next = query.withPage(requireNotNull(store.execute(query).nextCursor))
            assertTrue(store.hasAny(query))
            assertEquals(2, store.scanKeys(query).toList().size)
            assertTrue(store.aggregated.drop(1).all { !it })
            assertTrue(store.projections.drop(1).all { it == 0 })
            store.aggregated.clear()
            store.projections.clear()
            assertTrue(store.hasAny(next))
            assertEquals(1, store.scanKeys(next).toList().size)
            assertTrue(store.aggregated.all { it })
            assertTrue(store.projections.all { it == 1 })
        }
    }

    @Test
    fun historyStopsAtDemandAndRejectsRepeatingCursors() = runTest {
        withStore { store ->
            val key = store.execute(model.add(model.create { value with "haha-one" })).requireSingleSuccess().key
            store.execute(model.change(key.change(Change(model.ref { value } with "haha-two")))).requireSingleSuccess()
            val request = model.getUpdateHistory(key, limit = 1u)
            val entries = store.historyEntries(request)
            assertEquals(0, store.historyReads)
            assertEquals(1, entries.take(1).toList().size)
            assertEquals(1, store.historyReads)
            store.repeatPage = true
            assertFailsWith<RequestException> { entries.toList() }
            assertEquals(3, store.historyReads)
            assertFailsWith<RequestException> { store.historyPages(request, verified = true).toList() }
        }
        withStore(index = false) { store ->
            val key = store.execute(model.add(model.create { value with "haha-one" })).requireSingleSuccess().key
            assertFailsWith<RequestException> { store.historyPages(model.getUpdateHistory(key)).toList() }
        }
    }

    @Test
    fun historyStatesReuseCreationRowsAndBatchOnlyAdjacentChangesAtTheSameVersion() = runTest {
        withStore { store ->
            val added = store.execute(model.add(*(1..3).map { n ->
                model.create { value with "haha-$n" }
            }.toTypedArray())).requireAllSuccessful()
            val request = model.scanUpdateHistory(limit = 10u, filterSoftDeleted = false)
            val states = store.historyStates(request, batchSize = 2u)
            assertEquals(3, states.toList().size)
            assertTrue(store.batches.isEmpty())
            val changed = store.execute(model.change(*added.map { row ->
                row.key.change(Change(model.ref { value } with "haha-changed"))
            }.toTypedArray())).requireAllSuccessful()
            val first = added.first().key
            store.execute(model.change(first.change(Change(model.ref { value } with "haha-again")))).requireSingleSuccess()
            assertEquals("haha-again", states.take(1).toList().single().state?.values?.invoke { value })
            assertEquals(listOf(1), store.batches)
            store.batches.clear()
            val all = states.toList()
            assertEquals(listOf(1, 2, 1), store.batches)
            assertEquals(7, all.size)
            assertEquals(changed.map { it.version }, all.drop(1).take(3).map { it.version })
            assertTrue(all.drop(1).take(3).all { it.state?.values?.invoke { value } == "haha-changed" })
            assertEquals(store.historyEntries(request).toList(), all.map { it.event })
            assertFailsWith<IllegalArgumentException> { store.historyStates(request, batchSize = 0u).toList() }
            store.forcedGet = ValuesResponse(model, emptyList())
            assertFailsWith<RequestException> { states.take(1).toList() }
            store.batches.clear()
            val removed = store.execute(model.delete(first, hardDelete = true)).requireSingleSuccess()
            val deletion = states.take(1).toList().single()
            assertEquals(removed.version, deletion.version)
            assertEquals(first, deletion.key)
            assertNull(deletion.state)
            assertTrue(store.batches.isEmpty())
        }
    }

    @Test
    fun historyRejectsARealRowFromTheWrongRevision() = runTest {
        withStore { store ->
            val key = store.execute(model.add(model.create { value with "haha-one" })).requireSingleSuccess().key
            store.forcedGet = store.execute(model.get(key))
            store.execute(model.change(key.change(Change(model.ref { value } with "haha-two")))).requireSingleSuccess()
            val history = model.getUpdateHistory(key)
            assertFailsWith<RequestException> { store.historyStates(history).take(1).toList() }
        }
    }

    @Test
    fun observerCannotMutateTheBaselineOfTheNextDelta() = runTest {
        val indexed = AnyValueSetIndexModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to indexed))
        try {
            val row = indexed.create { name with "before"; setValues with setOf("kept") }
            val key = store.execute(indexed.add(row)).requireSingleSuccess().key
            withContext(Dispatchers.Default) {
                withTimeout(15_000) {
                    var received = 0
                    store.observeOne(indexed, key).take(2).collect { result ->
                        val values = requireNotNull(result).values
                        assertEquals(setOf("kept"), values { setValues })
                        if (received++ == 0) {
                            (values { setValues } as MutableSet<String>).clear()
                            store.execute(indexed.change(key.change(Change(indexed.ref { name } with "after"))))
                                .requireSingleSuccess()
                        } else {
                            assertEquals("after", values { name })
                        }
                    }
                    assertEquals(2, received)
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun observersOpenOnCollectionAndCloseOnEarlyExit() = runTest {
        withStore { store ->
            val added = store.execute(model.add(model.create { value with "haha-one" })).requireSingleSuccess()
            val point = store.observeOne(model, added.key)
            assertEquals(0, store.opened)
            repeat(2) {
                assertEquals(added.version, point.take(1).toList().single()?.lastVersion)
                assertEquals(it + 1, store.opened)
                assertEquals(store.opened, store.closed)
            }
            assertFailsWith<RequestException> {
                store.observeRows(model.get(added.key, toVersion = added.version)).take(1).toList()
            }
            assertEquals(store.opened, store.closed)
        }
    }
}
