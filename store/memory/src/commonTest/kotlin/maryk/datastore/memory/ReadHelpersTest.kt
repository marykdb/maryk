package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.MAX_REQUEST_BATCH_SIZE
import maryk.core.query.requests.MAX_SCAN_LIMIT
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.NonUniqueResultException
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.ScanPageStore
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.getAligned
import maryk.datastore.shared.getByKeys
import maryk.datastore.shared.getOrNull
import maryk.datastore.shared.readAtSnapshot
import maryk.datastore.shared.scanMapNotNull
import maryk.datastore.shared.scanMatching
import maryk.datastore.shared.scanPage
import maryk.datastore.shared.scanPages
import maryk.datastore.shared.scanRows
import maryk.datastore.shared.scanUniqueOrNull
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.SelectionIntegrityLeaf
import maryk.test.models.SelectionIntegrityModel
import maryk.test.models.SimpleMarykModel

class ReadHelpersTest {
    private val model = SimpleMarykModel
    private val request = model.scan(allowTableScan = true, limit = 2u)

    private class Reads(private val store: InMemoryDataStore) : IsDataStore by store, ScanPageStore {
        val scans = mutableListOf<UInt>()
        val batches = mutableListOf<Int>()
        var fail = false
        var repeatFirst = false
        var overReturn = false
        var getResponse: ValuesResponse<*>? = null

        override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
            if (fail) throw RequestException("Read failed")
            when (request) {
                is ScanRequest<*> -> {
                    scans += request.limit
                    if (repeatFirst) {
                        check(scans.size <= 3)
                        @Suppress("UNCHECKED_CAST")
                        return store.execute(request.withPage(cursor = null)) as RP
                    }
                }
                is GetRequest<*> -> {
                    batches += request.keys.size
                    @Suppress("UNCHECKED_CAST")
                    getResponse?.let { return it as RP }
                }
            }
            return store.execute(request)
        }

        override suspend fun <DM : IsRootDataModel> executeScanPage(
            request: ScanRequest<DM>, capture: ScanPageCapture,
        ): ValuesResponse<DM> {
            scans += request.limit
            return store.executeScanPage(if (overReturn) request.withPage(limit = request.limit + 1u) else request, capture)
        }
    }

    private suspend fun withReads(test: suspend (Reads) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            store.execute(model.add(*(1..6).map { n -> model.create { value with "haha-$n" } }.toTypedArray()))
            test(Reads(store))
        } finally {
            store.close()
        }
    }

    @Test
    fun finiteFlowsAreColdAndNeverPrefetch() = runTest {
        withReads { store ->
            val rows = store.scanRows(request)
            assertTrue(store.scans.isEmpty())
            assertEquals(2, rows.take(2).toList().size)
            assertEquals(listOf(2u), store.scans)
            assertEquals(3, rows.take(3).toList().size)
            assertEquals(listOf(2u, 2u, 2u), store.scans)
            store.scans.clear()
            store.repeatFirst = true
            assertFailsWith<RequestException> { store.scanPages(request).toList() }
            assertEquals(2, store.scans.size)
        }
    }

    @Test
    fun matchingBoundsRequestsAndPropagatesCancellation() = runTest {
        withReads { store ->
            assertFailsWith<IllegalArgumentException> { store.scanMatching(request, 0u, 1u) { true } }
            assertFailsWith<IllegalArgumentException> { store.scanMatching(request, 1u, 0u) { true } }
            val partial = store.scanMatching(request, 1u, 3u) { false }
            assertEquals(listOf(2u, 1u), store.scans)
            assertEquals(3u, partial.examinedCount)
            assertTrue(partial.budgetExhausted)
            val exact = store.scanMatching(request.withPage(requireNotNull(partial.nextCursor)), 3u, 3u) { true }
            assertEquals(3, exact.values.size)
            assertEquals(false, exact.budgetExhausted)
            assertEquals(listOf(2u, 1u, 2u, 1u), store.scans)
            assertFailsWith<CancellationException> {
                store.scanMatching(request, 3u, 6u) { throw CancellationException("Stop") }
            }
            assertEquals(5, store.scans.size)
        }
    }

    @Test
    fun largeCandidatePagesGrowOnDemandAndKeepExactContinuations() = runTest {
        withReads { store ->
            store.execute(model.add(*(1..305).map { n -> model.create { value with "haha-extra-$n" } }.toTypedArray()))
            val wide = request.withPage(limit = MAX_SCAN_LIMIT)
            val expected = store.execute(wide).values
            store.scans.clear()
            val first = store.scanMatching(wide, 1u, MAX_SCAN_LIMIT) { true }
            assertEquals(expected.take(1), first.values)
            assertEquals(listOf(100u), store.scans)
            store.scans.clear()
            val rest = wide.withPage(requireNotNull(first.nextCursor))
            val sparse = store.scanMapNotNull(rest, 1u, 305u) { row ->
                row.key.takeIf { it == expected[302].key }
            }
            assertEquals(listOf(100u, 200u, 5u), store.scans)
            assertEquals(302u, sparse.examinedCount)
            assertEquals(listOf(expected[302].key), sparse.values)
            assertEquals(expected.drop(303), store.execute(wide.withPage(requireNotNull(sparse.nextCursor))).values)
        }
    }

    @Test
    fun oversizedBackendPagesFailBeforeTheFirstCallback() = runTest {
        withReads { store ->
            store.overReturn = true
            var calls = 0
            assertFailsWith<RequestException> {
                store.scanMatching(request, 2u, 1u) { calls++; false }
            }
            assertEquals(0, calls)
        }
    }

    @Test
    fun mapOnceAndResumeAfterEveryExaminedRow() = runTest {
        withReads { store ->
            val ordered = store.scanRows(request).toList().map { it.key }
            store.scans.clear()
            val seen = mutableListOf<String>()
            val wide = request.withPage(limit = 5u)
            val first = store.scanMapNotNull(wide, 2u, 6u) { row ->
                seen.add(row.key.toString())
                seen.size.takeIf { it > 1 }
            }
            assertEquals(listOf(2, 3), first.values)
            assertEquals(3u, first.examinedCount)
            assertEquals(listOf(5u), store.scans)
            val second = store.scanMapNotNull(wide.withPage(requireNotNull(first.nextCursor)), 3u, 2u) { row ->
                seen.add(row.key.toString())
                null
            }
            assertTrue(second.values.isEmpty())
            assertTrue(second.budgetExhausted)
            assertEquals(2u, second.examinedCount)
            val last = store.scanMapNotNull(wide.withPage(requireNotNull(second.nextCursor)), 2u, 5u) { row ->
                seen.add(row.key.toString())
                row.key
            }
            assertEquals(ordered.takeLast(1), last.values)
            assertEquals(ordered.map { it.toString() }, seen)
            assertEquals(listOf(5u, 2u, 5u), store.scans)
            assertFailsWith<CancellationException> {
                store.scanMapNotNull(request, 5u, 6u) { throw CancellationException("Stop") }
            }
            assertEquals(4, store.scans.size)
        }
    }

    @Test
    fun uniqueLookupChecksTwoRowsEvenOnAOneRowPage() = runTest {
        withReads { store ->
            val error = assertFailsWith<NonUniqueResultException> {
                store.scanUniqueOrNull(request.withPage(limit = 1u))
            }
            assertEquals(model, error.model)
            assertEquals(listOf(2u), store.scans)
            store.fail = true
            assertEquals("Read failed", assertFailsWith<RequestException> { store.scanUniqueOrNull(request) }.message)
        }
    }

    @Test
    fun keyedReadsDeduplicateAndRestoreRequestOrderAcrossBatches() = runTest {
        withReads { store ->
            val rows = store.execute(request.withPage(limit = 10u)).values
            val keys = rows.map { it.key }.reversed()
            assertTrue(store.getByKeys(model, emptyList()).isEmpty())
            assertFailsWith<IllegalArgumentException> { store.getByKeys(model, keys, batchSize = 0u) }
            assertFailsWith<IllegalArgumentException> { store.getByKeys(model, keys, batchSize = MAX_REQUEST_BATCH_SIZE + 1u) }
            val found = store.getByKeys(model, keys + keys, batchSize = 4u)
            assertEquals(keys, found.keys.toList())
            assertEquals(listOf(4, 2), store.batches)
            store.getResponse = ValuesResponse(model, rows)
            assertEquals(rows.reversed(), store.getByKeys(model, keys).values.toList())
            assertFailsWith<RequestException> { store.getByKeys(model, keys.take(2)) }
            store.getResponse = ValuesResponse(model, listOf(rows.first(), rows.first()))
            assertFailsWith<RequestException> { store.getByKeys(model, keys) }
            store.fail = true
            assertFailsWith<RequestException> { store.getByKeys(model, keys) }
        }
    }

    @Test
    fun descendingPagesVisitEachExactIndexEntryOnce() = runTest {
        val indexed = AnyValueSetIndexModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to indexed), keepAllVersions = true)
        try {
            val tags = listOf("a", "ab", "ab", "abc", "z")
            val rows = tags.map { tag -> indexed.create { name with tag; setValues with setOf(tag) } }
            val version = store.execute(indexed.add(*rows.toTypedArray())).statuses.maxOf {
                assertIs<AddSuccess<AnyValueSetIndexModel>>(it).version
            }
            val order = indexed.ref { setValues.any() }.descending()
            var cursor: ScanCursor? = null
            val names = mutableListOf<String>()
            do {
                val page = store.scanPage(indexed.scan(order = order, toVersion = version, cursor = cursor, limit = 1u))
                assertEquals(page.values.size.toLong(), page.readStats.indexEntriesVisited)
                page.values.forEach { names.add(requireNotNull(it.values { name })) }
                cursor = page.nextCursor
            } while (cursor != null)
            assertEquals(tags.reversed(), names)
        } finally { store.close() }
    }

    @Test
    fun capturedSnapshotExcludesReplayAtItsBoundaryWhileExplicitVersionsIncludeIt() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        try {
            val initial = store.execute(model.add(model.create { value with "haha-before" }))
            val added = assertIs<AddSuccess<SimpleMarykModel>>(initial.statuses.single())
            val captured = store.captureSnapshotVersion()
            val source = object : IsDataStore by store, SnapshotVersionProvider {
                var boundary = captured
                override suspend fun captureSnapshotVersion() = boundary
            }
            val rows = source.readAtSnapshot { scanRows(request) }
            val edit = Change(model.ref { value } with "haha-later")
            val versions = listOf(VersionedChanges(source.boundary, listOf(edit)))
            store.processUpdate(UpdateResponse(model, InitialChangesUpdate(
                source.boundary + 1uL, listOf(DataObjectVersionedChange(added.key, changes = versions)),
            )))
            assertEquals("haha-before", rows.toList().single().values { value })
            val latest = source.readAtSnapshot(source.boundary) { getOrThrow(model, added.key) }
            assertEquals("haha-later", latest.values { value })
            source.boundary = 0uL
            assertFailsWith<RequestException> { source.readAtSnapshot { version } }
        } finally {
            store.close()
        }
    }

    @Test
    fun repeatedPositionsOwnTheirNestedValuesWithoutRepeatingReads() = runTest {
        val recordsModel = SelectionIntegrityModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to recordsModel))
        try {
            val store = Reads(source)
            val leaf = SelectionIntegrityLeaf.create { first with "kept" }
            val record = recordsModel.create { records with mapOf("a" to leaf, "b" to leaf) }
            val added = assertIs<AddSuccess<SelectionIntegrityModel>>(store.execute(recordsModel.add(record)).statuses.single())
            val rows = store.getAligned(recordsModel, List(3) { added.key }, batchSize = 1u).map { requireNotNull(it) }
            assertEquals(listOf(1), store.batches)
            val maps = rows.map { requireNotNull(it.values { records }) }
            assertNotSame(maps[0], maps[1])
            assertNotSame(maps[1], maps[2])
            assertNotSame(maps[0].getValue("a"), maps[1].getValue("a"))
            assertEquals(List(3) { record }, rows.map { it.values })
        } finally {
            source.close()
        }
    }

    @Test
    fun alignedReadsRejectRowsOutsideTheirBatchAndDuplicateReplies() = runTest {
        withReads { store ->
            val response = store.execute(request)
            val (one, two) = response.values
            store.getResponse = response.copy(values = listOf(two), nextCursor = null)
            assertFailsWith<RequestException> {
                store.getAligned(model, listOf(one.key, two.key), batchSize = 1u)
            }
            store.getResponse = response.copy(values = listOf(one, one), nextCursor = null)
            assertFailsWith<RequestException> { store.getAligned(model, listOf(one.key, two.key)) }
            store.getResponse = ValuesResponse(SelectionIntegrityModel, emptyList())
            assertFailsWith<RequestException> { store.getOrNull(model, one.key) }
            assertFailsWith<RequestException> { store.getAligned(model, listOf(one.key)) }
            requireNotNull(response.nextCursor)
            store.getResponse = response.copy(values = listOf(one))
            assertFailsWith<RequestException> { store.getOrNull(model, one.key) }
            assertFailsWith<RequestException> { store.getAligned(model, listOf(one.key)) }
        }
    }

    @Test
    fun batchesReadEachDistinctKeyOnceAndPropagateFailures() = runTest {
        withReads { store ->
            val keys = List(3) { model.key(model.create { value with "haha-missing" }) }
            assertTrue(store.getAligned(model, emptyList()).isEmpty())
            assertFailsWith<IllegalArgumentException> { store.getAligned(model, keys, batchSize = 0u) }
            assertFailsWith<IllegalArgumentException> { store.getAligned(model, keys, batchSize = MAX_REQUEST_BATCH_SIZE + 1u) }
            assertTrue(store.getAligned(model, keys + keys, batchSize = 2u).all { it == null })
            assertEquals(listOf(2, 1), store.batches)
            store.fail = true
            assertFailsWith<RequestException> { store.getOrNull(model, keys.first()) }
            assertFailsWith<RequestException> { store.getAligned(model, keys) }
        }
    }
}
