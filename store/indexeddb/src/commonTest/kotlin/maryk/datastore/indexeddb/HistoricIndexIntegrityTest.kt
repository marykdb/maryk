package maryk.datastore.indexeddb

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.properties.types.Version
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.Order
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.datastore.indexeddb.processors.createHistoricCleanupRowKey
import maryk.datastore.indexeddb.processors.createHistoricVersionedRowKey
import maryk.datastore.indexeddb.processors.createIndexKeyPrefix
import maryk.datastore.indexeddb.processors.createIndexRowKey
import maryk.datastore.indexeddb.processors.forEachHistoricIndexRow
import maryk.datastore.indexeddb.processors.forEachHistoricIndexRowOfSize
import maryk.datastore.indexeddb.processors.historicCleanupRowsForKey
import maryk.datastore.indexeddb.processors.readTrailingInvertedVersion
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.assertBoundedHistoricIndexPages
import maryk.datastore.test.historicBoundedIndexModels
import maryk.datastore.test.assertSetMemberDeletionInterval
import maryk.datastore.test.assertPaginatedMultiEntryPlanMatchesPrimary
import maryk.datastore.test.assertSecondaryIndexMutationAgreement
import maryk.datastore.test.assertMalformedHistoryMarkersDoNotSettleIndexMembership
import maryk.lib.extensions.compare.matchesRangePart
import maryk.test.models.AnyValueSetIndexModel

class HistoricIndexIntegrityTest {
    @Test
    fun boundedHistoryWindowsHandlePrefixesTombstonesAndEarlyStop() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "historic-windows-${Random.nextInt()}", historicBoundedIndexModels, keepAllVersions = true,
        )
        try {
            // A short base sorts before its children, but its inverted timestamp sorts after them.
            val bases = buildList {
                for (group in 1..4) {
                    val parent = byteArrayOf(32, group.toByte())
                    add(parent)
                    for (n in 0 until 320) add(parent + byteArrayOf((n / 256).toByte(), n.toByte()))
                }
            }
            val markers = buildList {
                bases.forEachIndexed { index, base ->
                    fun marker(version: ULong, state: Int) = add(IndexedDbWriteOperation.Put(
                        "hi:1", createHistoricVersionedRowKey(base, version), byteArrayOf(state.toByte()),
                    ))
                    marker(1uL, 1)
                    if (index % 7 == 1) marker(2uL, 0)
                    if (index % 11 == 0) marker(3uL, 0)
                }
            }
            store.byteStore.writeBatch(markers)
            val delegate = store.byteStore
            var fetched = 0
            val counted = object : IndexedDbByteStore by delegate {
                override suspend fun scan(
                    storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
                    includeEnd: Boolean, reverse: Boolean, limit: UInt,
                ): List<Pair<ByteArray, ByteArray>> {
                    assertTrue(limit in 1u..256u)
                    return delegate.scan(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit)
                        .also { fetched += it.size }
                }
            }
            for (reverse in listOf(false, true)) for (fixed in listOf(null, 4)) {
                val visible = bases.filterIndexed { index, key ->
                    index % 7 != 1 && (fixed == null || key.size == fixed)
                }.map(::Bytes)
                val expected = if (reverse) visible.asReversed() else visible
                for (limit in listOf(1, expected.size)) {
                    fetched = 0
                    val seen = mutableListOf<Bytes>()
                    counted.forEachHistoricIndexRow(
                        "hi:1", byteArrayOf(32), byteArrayOf(33), false, 2uL, reverse, 2, fixed, limit.toUInt(),
                    ) {
                        seen += Bytes(it)
                        seen.size < limit
                    }
                    assertEquals(expected.take(limit), seen)
                    if (limit == 1) assertTrue(fetched < markers.size / 2, "Read $fetched of ${markers.size}")
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun boundedAscendingPagesMatchTheRetainedPrimaryView() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "historic-bounded-window-${Random.nextInt()}", historicBoundedIndexModels, keepAllVersions = true,
        )
        try {
            assertBoundedHistoricIndexPages(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun fixedWidthMarkerGroupsSurviveNativePageSplitsAndMalformedNeighbors() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "historic-marker-groups-${Random.nextInt()}", historicBoundedIndexModels, keepAllVersions = true,
        )
        try {
            val removed = byteArrayOf(0x20, 0x10)
            val visible = byteArrayOf(0x20, 0x20)
            val later = byteArrayOf(0x20, 0x30)
            val markers = buildList {
                for (revision in 1uL..340uL) {
                    val marker = if (revision == 70uL) 0 else 1
                    add(IndexedDbWriteOperation.Put(
                        "hi:1", createHistoricVersionedRowKey(removed, revision), byteArrayOf(marker.toByte()),
                    ))
                }
                add(IndexedDbWriteOperation.Put(
                    "hi:1", createHistoricVersionedRowKey(removed, 69uL) + byteArrayOf(1), byteArrayOf(1),
                ))
                add(IndexedDbWriteOperation.Put("hi:1", createHistoricVersionedRowKey(visible, 80uL), byteArrayOf(1)))
                add(IndexedDbWriteOperation.Put("hi:1", createHistoricVersionedRowKey(visible, 70uL), byteArrayOf(2)))
                add(IndexedDbWriteOperation.Put("hi:1", createHistoricVersionedRowKey(visible, 69uL), byteArrayOf(1)))
                for (revision in 1uL..400uL) {
                    add(IndexedDbWriteOperation.Put("hi:1", createHistoricVersionedRowKey(later, revision), byteArrayOf(1)))
                }
            }
            store.byteStore.writeBatch(markers)
            val delegate = store.byteStore
            var rowsRead = 0
            val counted = object : IndexedDbByteStore by delegate {
                override suspend fun scan(
                    storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
                    includeEnd: Boolean, reverse: Boolean, limit: UInt,
                ): List<Pair<ByteArray, ByteArray>> =
                    delegate.scan(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit)
                        .also { rowsRead += it.size }
            }
            val seen = mutableListOf<Bytes>()
            counted.forEachHistoricIndexRowOfSize(
                "hi:1", byteArrayOf(0x20), byteArrayOf(0x21), baseKeySize = visible.size,
                toVersion = 70uL, firstBatchSize = 1u,
            ) {
                seen += Bytes(it)
                false
            }
            assertEquals(listOf(Bytes(visible)), seen)
            assertTrue(rowsRead < markers.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun paginatedMultiEntryPlanMatchesPrimary() = runTest {
        installIndexedDbForTests()
        for (history in listOf(false, true)) {
            val store = IndexedDbDataStore.open(
                "multi-entry-plan-${Random.nextInt()}", mapOf(1u to AnyValueSetIndexModel),
                keepAllVersions = history,
            )
            try {
                assertPaginatedMultiEntryPlanMatchesPrimary(store)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun secondaryIndexMatchesPrimaryThroughVisibilityAndKeyReuse() = runTest {
        installIndexedDbForTests()
        for (history in listOf(false, true)) {
            val store = IndexedDbDataStore.open(
                "index-mutation-agreement-${Random.nextInt()}", mapOf(1u to AnyValueSetIndexModel),
                keepAllVersions = history,
            )
            try {
                assertSecondaryIndexMutationAgreement(store)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun repairRestoresTheSetMemberDeletionInterval() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "set-deletion-repair-${Random.nextInt()}", mapOf(1u to AnyValueSetIndexModel), keepAllVersions = true,
        )
        try {
            assertSetMemberDeletionInterval(store) { reference, valueAndKey, revision ->
                val base = createIndexRowKey(reference, valueAndKey)
                store.byteStore.delete("hi:1", createHistoricVersionedRowKey(base, revision))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun maintenanceRepairsMissingCleanupBeforeHardDelete() = runTest {
        installIndexedDbForTests()
        val model = StaleOrderingRecord
        val store = IndexedDbDataStore.open("missing-cleanup-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<StaleOrderingRecord>>(store.execute(model.add(
                model.create { rank with "retained" },
            )).statuses.single())
            val (cleanup, historical) = store.byteStore.historicCleanupRowsForKey("hik:1", added.key.bytes).single()
            store.byteStore.delete("hik:1", cleanup)
            val report = store.verifySecondaryIndexes(1u)
            assertEquals(1L, report.missingHistoricalEntries)
            assertEquals(report, store.repairSecondaryIndexes(1u))
            assertEquals(true, store.verifySecondaryIndexes(1u).isComplete)
            assertIs<DeleteSuccess<StaleOrderingRecord>>(store.execute(model.delete(added.key, hardDelete = true)).statuses.single())
            assertNull(store.byteStore.get("hi:1", historical))
        } finally {
            store.close()
        }
    }

    @Test
    fun malformedHistoricIndexMarkerCannotHideAVisibleRecord() = runTest {
        installIndexedDbForTests()
        assertMalformedHistoryMarkersDoNotSettleIndexMembership(
            open = { model ->
                IndexedDbDataStore.open("malformed-index-marker-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
            },
            injectMarkers = { store, sources, versions ->
                val qualifiers = store.byteStore.scan("hi:1").mapNotNull { (key, _) ->
                    key.copyOf(key.size - ULong.SIZE_BYTES).takeIf { key.readTrailingInvertedVersion() in sources }
                }
                assertEquals(2, qualifiers.size)
                val invalidMarker = byteArrayOf(0, 1)
                val writes = qualifiers.flatMap { key ->
                    versions.map { version ->
                        IndexedDbWriteOperation.Put("hi:1", createHistoricVersionedRowKey(key, version), invalidMarker)
                    }
                }
                store.byteStore.writeBatch(writes)
                assertContentEquals(invalidMarker, store.byteStore.get("hi:1", writes.last().key))
            },
        )
    }

    @Test
    fun retiringAnIndexPreservesCleanupForTheRemainingIndex() = runTest {
        installIndexedDbForTests()
        val name = "retire-index-cleanup-${Random.nextInt()}"
        val source = IndexedDbDataStore.open(name, mapOf(1u to BeforeRetirement), keepAllVersions = true)
        val addition = try {
            val added = assertIs<AddSuccess<BeforeRetirement>>(source.execute(BeforeRetirement.add(
                BeforeRetirement.create { retired with "old"; retained with "keep" },
            )).statuses.single())
            val indexes = BeforeRetirement.Meta.indexes!!
            val retiredPrefix = createIndexKeyPrefix(indexes.first().referenceStorageByteArray.bytes)
            val (retired, retained) = source.byteStore.historicCleanupRowsForKey("hik:1", added.key.bytes)
                .partition { it.second.matchesRangePart(0, retiredPrefix) }
            val (retainedCleanup, retainedRow) = retained.single()
            source.byteStore.put("hik:1", retainedCleanup, retired.single().second)
            val (retiredCleanup, _) = retired.single()
            source.byteStore.put("hik:1", retiredCleanup, retainedRow)
            added
        } finally {
            source.close()
        }
        val model = AfterRetirement
        val reopened = IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true)
        try {
            val key = model.key(addition.key.bytes)
            val scan = reopened.execute(model.scan(order = model.ref { retained }.ascending(), toVersion = addition.version))
            assertEquals(listOf(key), scan.values.map { it.key })
            assertEquals(1, reopened.byteStore.historicCleanupRowsForKey("hik:1", key.bytes).size)
            assertIs<DeleteSuccess<AfterRetirement>>(reopened.execute(model.delete(key, hardDelete = true)).statuses.single())
            assertEquals(emptyList(), reopened.byteStore.scan("hi:1"))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun staleIndexRowsCannotTakeTheFirstScanSlot() = checkFirstIndexSlot { store, order, version ->
        store.execute(StaleOrderingRecord.scan(order = order, limit = 1u, toVersion = version)).values.map { it.key }
    }

    @Test
    fun staleIndexRowsCannotTakeTheFirstUpdateSlot() = checkFirstIndexSlot { store, order, version ->
        store.execute(StaleOrderingRecord.scanUpdates(order = order, limit = 1u, toVersion = version)).updates
            .filterIsInstance<OrderedKeysUpdate<StaleOrderingRecord>>().single().keys
    }

    @Test
    fun staleIndexRowsCannotTakeTheFirstChangeSlot() = checkFirstIndexSlot { store, order, version ->
        store.execute(StaleOrderingRecord.scanChanges(order = order, limit = 1u, toVersion = version)).changes.map { it.key }
    }

    private fun checkFirstIndexSlot(readKeys: suspend (IndexedDbDataStore, Order, ULong?) -> List<Key<StaleOrderingRecord>>) = runTest {
        installIndexedDbForTests()
        val model = StaleOrderingRecord
        val store = IndexedDbDataStore.open("stale-first-entry-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            fun values(value: String) = model.create {
                rank with value
            }
            val (first, second) = store.execute(model.add(values("b"), values("z"))).statuses
                .map { assertIs<AddSuccess<StaleOrderingRecord>>(it) }
            val index = model.Meta.indexes!!.single()
            val stale = createIndexRowKey(index.referenceStorageByteArray.bytes,
                index.toStorageByteArraysForIndex(values("a"), second.key.bytes).single())
            store.byteStore.put("i:1", stale, second.key.bytes)
            store.byteStore.put("hi:1", createHistoricVersionedRowKey(stale, second.version), byteArrayOf(1))
            val order = model.ref { rank }.ascending()
            for (version in listOf(null, second.version)) {
                assertEquals(listOf(first.key), readKeys(store, order, version))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun cleanupCannotEraseAnotherOwnersUniqueRelease() = runTest {
        installIndexedDbForTests()
        val model = UniqueModel
        val store = IndexedDbDataStore.open("cleanup-unique-owner-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val (deleted, retained) = store.execute(model.add(model.create { email with "first" }, model.create { email with "second" }))
                .statuses.map { assertIs<AddSuccess<UniqueModel>>(it) }
            assertIs<ChangeSuccess<UniqueModel>>(store.execute(model.change(retained.key.change(
                Change(model.ref { email } with "new")
            ))).statuses.single())
            val release = store.byteStore.scan("hu:1").single { it.second.isEmpty() }.first
            store.byteStore.put("huk:1", createHistoricCleanupRowKey(deleted.key.bytes, release), release)
            assertIs<DeleteSuccess<UniqueModel>>(store.execute(model.delete(deleted.key, hardDelete = true)).statuses.single())
            assertContentEquals(byteArrayOf(), store.byteStore.get("hu:1", release))
        } finally {
            store.close()
        }
    }

    @Test
    fun staleIndexCandidateCannotHideTheCanonicalCursorEntry() = runTest {
        installIndexedDbForTests()
        val model = LaggedSnapshotRecord
        val store = IndexedDbDataStore.open("cursor-stale-entry-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            fun values(rank: String) = model.create {
                enabled with "yes"
                items with listOf(rank)
                this.rank with rank
            }
            val (first, second) = store.execute(model.add(values("a"), values("z"))).statuses
                .map { assertIs<AddSuccess<LaggedSnapshotRecord>>(it) }
            val index = model.Meta.indexes!!.single()
            val stale = createIndexRowKey(index.referenceStorageByteArray.bytes,
                index.toStorageByteArraysForIndex(values("m"), second.key.bytes).single())
            store.byteStore.put("i:1", stale, second.key.bytes)
            store.byteStore.put("hi:1", createHistoricVersionedRowKey(stale, second.version), byteArrayOf(1))
            for (version in listOf(null, second.version)) {
                val request = model.scan(order = model.ref { rank }.ascending(), limit = 1u, toVersion = version)
                val start = store.execute(request)
                assertEquals(listOf(first.key), start.values.map { it.key })
                val next = store.execute(model.scan(order = model.ref { rank }.ascending(), limit = 1u, toVersion = version,
                    cursor = assertNotNull(start.nextCursor)))
                assertEquals(listOf(second.key), next.values.map { it.key })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun deletingOneRecordPreservesOtherRecordsHistoricIndexEntries() = runTest {
        installIndexedDbForTests()
        val model = LaggedSnapshotRecord
        val store = IndexedDbDataStore.open("cleanup-index-owner-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val adds = store.execute(model.add(*listOf("a", "b").map { value ->
                model.create {
                    rank with value
                    enabled with "yes"
                    items with listOf(value)
                }
            }.toTypedArray())).statuses.map { assertIs<AddSuccess<LaggedSnapshotRecord>>(it) }
            val (deleted, retained) = adds
            val (ownerRow, owned) = store.byteStore.historicCleanupRowsForKey("hik:1", deleted.key.bytes).single()
            val foreign = store.byteStore.historicCleanupRowsForKey("hik:1", retained.key.bytes).single().second
            store.byteStore.put("hik:1", ownerRow, foreign)
            store.byteStore.put("hik:1", createHistoricCleanupRowKey(deleted.key.bytes, foreign), foreign)
            assertIs<DeleteSuccess<LaggedSnapshotRecord>>(store.execute(model.delete(deleted.key, hardDelete = true)).statuses.single())
            assertNull(store.byteStore.get("hi:1", owned))
            val page = store.execute(model.scan(order = model.ref { rank }.ascending(), toVersion = retained.version))
            assertEquals(listOf(retained.key), page.values.map { it.key })
        } finally {
            store.close()
        }
    }
}

private object BeforeRetirement : RootDataModel<BeforeRetirement>(
    name = "IndexCleanupDuringRetirement",
    indexes = { listOf(BeforeRetirement.retired.ref(), BeforeRetirement.retained.ref()) },
) {
    val retired by string(1u)
    val retained by string(2u)
}

private object AfterRetirement : RootDataModel<AfterRetirement>(
    name = "IndexCleanupDuringRetirement",
    version = Version(1, 1),
    indexes = { listOf(AfterRetirement.retained.ref()) },
) {
    val retired by string(1u)
    val retained by string(2u)
}

private object StaleOrderingRecord : RootDataModel<StaleOrderingRecord>(
    indexes = { listOf(StaleOrderingRecord.rank.ref()) },
) {
    val rank by string(1u, final = true)
}
