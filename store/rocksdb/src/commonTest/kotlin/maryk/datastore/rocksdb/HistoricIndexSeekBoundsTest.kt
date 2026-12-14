package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.UInt8
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Prefix
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.createTestDBFolder
import maryk.datastore.rocksdb.processors.helpers.createHistoricIndexKey
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.rocksdb.processors.processScan
import maryk.datastore.shared.scanPage
import maryk.datastore.test.assertBoundedHistoricIndexPages
import maryk.datastore.test.historicBoundedIndexModels
import maryk.deleteFolder
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.ReadOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class HistoricIndexSeekRecord(
    keyDefinition: () -> IsIndexable,
    indexes: () -> List<IsIndexable>,
) : RootDataModel<HistoricIndexSeekRecord>(
    name = "HistoricIndexSeekRecord",
    keyDefinition = keyDefinition,
    indexes = indexes,
) {
    val tinyId by number(1u, type = UInt8, final = true)
    val wideId by number(2u, type = UInt64, final = true)
    val first by string(3u)
    val target by string(4u)
    val preceding by string(4999u)
    val second by string(5000u)
    val third by string(5001u)
}

private fun seekRecord(keySize: Int, includeTargetIndex: Boolean = true): HistoricIndexSeekRecord {
    lateinit var model: HistoricIndexSeekRecord
    model = HistoricIndexSeekRecord(
        keyDefinition = {
            when (keySize) {
                1 -> model.tinyId.ref()
                8 -> model.wideId.ref()
                else -> UUIDv4Key
            }
        },
        indexes = {
            buildList {
                add(model.first.ref())
                if (includeTargetIndex) add(model.target.ref())
                add(Multiple(model.target.ref(), model.second.ref(), model.preceding.ref()))
                add(Multiple(model.target.ref(), model.second.ref(), model.third.ref()))
            }
        },
    )
    return model
}

private class HistoricIndexStepCounter(store: RocksDBDataStore, private val index: ColumnFamilyHandle) : DBAccessor(store) {
    var steps = 0
        private set

    override fun getIterator(readOptions: ReadOptions, columnFamilyHandle: ColumnFamilyHandle): DBIterator =
        if (columnFamilyHandle != index) {
            super.getIterator(readOptions, columnFamilyHandle)
        } else object : DBIterator(dataStore.db.newIterator(columnFamilyHandle, readOptions)) {
            override fun next() {
                steps++
                super.next()
            }

            override fun prev() {
                steps++
                super.prev()
            }
        }
}

class HistoricIndexSeekBoundsTest {
    @Test
    fun historicScalarPagesSeekPastEachCursorWithoutRevisitingThePrefix() = runTest {
        val folder = createTestDBFolder("historic-index-page-work")
        val model = seekRecord(keySize = 8)
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
            store.use {
                val added = (1..24).map { id -> addRecord(store, model, id.toUByte(), "matching") }
                val cutoff = added.last().version
                val _ = execute(model.delete(added[9].key))
                for (direction in Direction.entries) {
                    val columns = listOf(model.target.ref(), model.second.ref(), model.third.ref())
                    val order = Orders(columns.map { if (direction == Direction.ASC) it.ascending() else it.descending() })
                    val sorted = if (direction == Direction.ASC) added else added.reversed()
                    for (skip in listOf(0, 3)) {
                        val visited = mutableListOf<Key<HistoricIndexSeekRecord>>()
                        var entries = 0L
                        var cursor: ScanCursor? = null
                        do {
                            val page = scanPage(model.scan(
                                where = Equals(model.target.ref() with "matching"),
                                order = order,
                                startKey = sorted.getOrNull(skip - 1)?.key?.takeIf { cursor == null },
                                includeStart = false,
                                toVersion = cutoff,
                                limit = 3u,
                                cursor = cursor,
                            ))
                            entries += assertNotNull(page.readStats.indexEntriesVisited)
                            visited.addAll(page.values.map { it.key })
                            assertTrue(visited.size <= added.size, "Cursor did not make progress")
                            cursor = page.nextCursor
                        } while (cursor != null)
                        assertEquals(sorted.drop(skip).map { it.key }, visited)
                        assertTrue(entries <= added.size, "Visited $entries index entries for ${visited.size} rows in $direction")
                    }
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun sparseIndexPagesKeepCursorOrderAndFillPastResidualRejections() = runTest {
        val folder = createTestDBFolder("sparse-index-pages")
        val model = seekRecord(keySize = 8)
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
            store.use {
                val added = (1..30).map { id ->
                    addRecord(store, model, id.toUByte(), "matching", first = if (id % 4 == 0) "include" else "reject")
                }
                val cutoff = added.last().version
                val key = added[11].key
                val _ = execute(model.delete(key))
                val matching = added.filterIndexed { index, _ -> (index + 1) % 4 == 0 }
                for (revision in listOf(null, cutoff)) {
                    for (direction in Direction.entries) {
                        val columns = listOf(model.target.ref(), model.second.ref(), model.third.ref())
                        val order = Orders(columns.map { if (direction == Direction.ASC) it.ascending() else it.descending() })
                        fun request(cursor: ScanCursor? = null) = model.scan(
                            where = And(Equals(model.target.ref() with "matching"), Prefix(model.first.ref() with "incl")),
                            order = order,
                            limit = 3u,
                            toVersion = revision,
                            cursor = cursor,
                        )
                        val visible = matching.filter { revision != null || it.key != key }
                        val expected = if (direction == Direction.ASC) visible else visible.reversed()
                        val firstPage = execute(request())
                        val fetch = assertIs<FetchByIndexScan>(firstPage.dataFetchType)
                        assertEquals(direction, fetch.direction)
                        val secondPage = execute(request(assertNotNull(firstPage.nextCursor)))
                        assertEquals(3, firstPage.values.size)
                        assertEquals(3, secondPage.values.size)
                        assertEquals(expected.take(6).map { it.key }, (firstPage.values + secondPage.values).map { it.key })
                        assertEquals(expected.take(6).map { it.version }, (firstPage.values + secondPage.values).map { it.firstVersion })
                    }
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun compoundPagesMatchPrimaryReadsAcrossHistoricalChanges() = runTest {
        val folder = createTestDBFolder("historic-compound-pages")
        try {
            RocksDBDataStore.open(relativePath = folder, dataModelsById = historicBoundedIndexModels).use {
                assertBoundedHistoricIndexPages(this)
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun historicCompoundScanStopsAfterThePageIsFilled() = runTest {
        val folder = createTestDBFolder("historic-compound-page-limit")
        val model = seekRecord(keySize = 8)
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
            store.use {
                val added = (1..32).map { id ->
                    val value = when (id) {
                        in 1..8 -> "before"
                        in 9..24 -> "matching"
                        else -> "outside"
                    }
                    addRecord(store, model, id.toUByte(), value)
                }
                val families = assertIs<HistoricTableColumnFamilies>(store.getColumnFamilies(model))
                for (direction in Direction.entries) {
                    val accessor = HistoricIndexStepCounter(store, families.historic.index)
                    val references = listOf(model.target.ref(), model.second.ref(), model.third.ref())
                    val order = Orders(references.map { if (direction == Direction.ASC) it.ascending() else it.descending() })
                    val request = model.scan(
                        where = Equals(model.target.ref() with "matching"),
                        order = order,
                        toVersion = added.last().version,
                        limit = 1u,
                    )
                    val visited = mutableListOf<Key<HistoricIndexSeekRecord>>()
                    assertIs<FetchByIndexScan>(store.processScan(request, accessor, families, store.sequentialReadOptions) { key, _, _ ->
                        visited += key
                        visited.size == 2
                    })
                    val expected = if (direction == Direction.ASC) listOf(added[8].key, added[9].key)
                        else listOf(added[23].key, added[22].key)
                    assertEquals(expected, visited)
                    assertTrue(accessor.steps <= 3, "Visited ${accessor.steps} historical index rows for a one-row page in $direction")
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun longRevisionChainsSeekToTheSnapshotAndContinueInIndexOrder() = runTest {
        val folder = createTestDBFolder("historic-compound-revision-chain")
        val model = seekRecord(keySize = 8)
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
            store.use {
                val changed = addRecord(store, model, 1u, "matching")
                val neighbor = addRecord(store, model, 2u, "matching")
                val versions = List(24) { step ->
                    val status = store.execute(model.change(changed.key.change(ObjectSoftDeleteChange(step % 2 == 0))))
                        .statuses.single()
                    assertIs<ChangeSuccess<HistoricIndexSeekRecord>>(status).version
                }
                val families = assertIs<HistoricTableColumnFamilies>(store.getColumnFamilies(model))
                val index = model.Meta.indexes.orEmpty().last()
                val qualifier = assertNotNull(index.toStorageByteArrayForIndex(model.create {
                    target with "matching"
                    second with "a"
                    third with "b"
                }, changed.key.bytes))
                val malformedVersions = listOf(changed.version + 1uL, ULong.MAX_VALUE)
                for (version in malformedVersions) {
                    val key = createHistoricIndexKey(index.referenceStorageByteArray.bytes, qualifier, version.toReversedVersionBytes())
                    store.db.put(families.historic.index, key, byteArrayOf(2))
                }
                val checkpoints = listOf(changed.version - 1uL, neighbor.version, versions[0], versions[1], versions[12], versions[13]) +
                    malformedVersions
                for (version in checkpoints) {
                    val primary = store.execute(model.get(changed.key, neighbor.key, toVersion = version)).values
                    for (direction in Direction.entries) {
                        val references = listOf(model.target.ref(), model.second.ref(), model.third.ref())
                        val order = Orders(references.map { if (direction == Direction.ASC) it.ascending() else it.descending() })
                        val request = model.scan(where = Equals(model.target.ref() with "matching"), order = order, toVersion = version)
                        val expected = if (direction == Direction.ASC) primary else primary.asReversed()
                        assertEquals(expected, store.execute(request).values)

                        val accessor = HistoricIndexStepCounter(store, families.historic.index)
                        val visited = mutableListOf<Key<HistoricIndexSeekRecord>>()
                        assertIs<FetchByIndexScan>(store.processScan(request, accessor, families, store.sequentialReadOptions) { key, _, _ ->
                            visited.add(key)
                        })
                        assertEquals(expected.map { it.key }, visited)
                        assertTrue(accessor.steps <= 12, "Walked ${accessor.steps} index rows at version $version in $direction")
                    }
                }
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun historicIndexQueriesMatchPrimaryReadsAcrossNamespaceWidths() = runTest {
        for (keySize in listOf(1, 8, 16)) {
            val folder = createTestDBFolder("historic-index-seek-$keySize")
            val model = seekRecord(keySize)
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model), keepAllVersions = true)
            try {
                val matchingPrefix = "wanted\uFFFF"
                val samples = listOf("wanted\uFFFE", matchingPrefix, "$matchingPrefix\u0000", "wantex")
                val added = samples.mapIndexed { index, value -> addRecord(store, model, (index + 1).toUByte(), value) }
                assertEquals(keySize, added.first().key.size)
                val indexes = model.Meta.indexes.orEmpty()
                assertTrue(createIndexKeyPrefix(indexes[1].referenceStorageByteArray.bytes).size in 2..7)
                assertTrue(createIndexKeyPrefix(indexes[3].referenceStorageByteArray.bytes).size > 8)
                val filter = Prefix(model.target.ref() with matchingPrefix)
                val version = added.last().version
                val primary = store.execute(model.get(*added.map { it.key }.toTypedArray(), where = filter, toVersion = version))
                    .values.sortedBy { it.values { target } }
                assertEquals(listOf(added[1].key, added[2].key), primary.map { it.key })
                for (direction in Direction.entries) {
                    val references = listOf(model.target.ref(), model.second.ref(), model.third.ref())
                    val orders = references.map { if (direction == Direction.ASC) it.ascending() else it.descending() }
                    val expected = if (direction == Direction.ASC) primary else primary.asReversed()
                    for ((index, order) in listOf(indexes[1] to orders.first(), indexes[3] to Orders(orders))) {
                        val current = store.execute(model.scan(where = filter, order = order))
                        val historic = store.execute(model.scan(where = filter, order = order, toVersion = version))
                        assertContentEquals(index.referenceStorageByteArray.bytes, assertIs<FetchByIndexScan>(current.dataFetchType).index)
                        assertContentEquals(index.referenceStorageByteArray.bytes, assertIs<FetchByIndexScan>(historic.dataFetchType).index)
                        assertEquals(expected, historic.values, "keySize=$keySize, order=$order")
                    }
                }
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun retiringAnIndexPreservesAdjacentHistoricalNamespaces() = runTest {
        for (keepAllVersions in listOf(true, false)) {
            val folder = createTestDBFolder("retire-historic-index-seek-$keepAllVersions")
            val source = seekRecord(keySize = 1)
            val target = seekRecord(keySize = 1, includeTargetIndex = false)
            try {
                val original = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to source), keepAllVersions = true)
                original.use {
                    addRecord(original, source)
                    assertEquals(listOf(0, 1, 2, 3), indexNamespaces(original, source))
                }
                val migrated = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to target), keepAllVersions = keepAllVersions)
                migrated.use {
                    assertEquals(listOf(0, 2, 3), indexNamespaces(migrated, source), "keepAllVersions=$keepAllVersions")
                }
            } finally {
                deleteFolder(folder)
            }
        }
    }

    private suspend fun addRecord(
        store: RocksDBDataStore,
        model: HistoricIndexSeekRecord,
        id: UByte = 1u,
        value: String = "wanted suffix",
        first: String = "",
    ) =
        assertIs<AddSuccess<HistoricIndexSeekRecord>>(store.execute(model.add(model.create {
            tinyId with id
            wideId with id.toULong()
            model.first with first
            target with value
            preceding with "a"
            second with "a"
            third with "b"
        })).statuses.single())

    private fun indexNamespaces(store: RocksDBDataStore, model: HistoricIndexSeekRecord): List<Int> {
        val families = assertIs<HistoricTableColumnFamilies>(store.historyForHardDelete(store.getColumnFamilies(1u)))
        val prefixes = model.Meta.indexes.orEmpty().map { createIndexKeyPrefix(it.referenceStorageByteArray.bytes) }
        return store.db.newIterator(families.historic.index).use { iterator ->
            iterator.seekToFirst()
            buildList {
                while (iterator.isValid()) {
                    val key = iterator.key()
                    add(prefixes.indexOfFirst { key.matchesRangePart(0, it, length = it.size) })
                    iterator.next()
                }
            }
        }
    }
}
