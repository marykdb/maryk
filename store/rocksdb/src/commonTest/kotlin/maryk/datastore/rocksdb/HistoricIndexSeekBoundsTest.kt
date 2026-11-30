package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt8
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.filters.Prefix
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.deleteFolder
import maryk.lib.extensions.compare.matchesRangePart
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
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

class HistoricIndexSeekBoundsTest {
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

    private suspend fun addRecord(store: RocksDBDataStore, model: HistoricIndexSeekRecord, id: UByte = 1u, value: String = "wanted suffix") =
        assertIs<AddSuccess<HistoricIndexSeekRecord>>(store.execute(model.add(model.create {
            tinyId with id
            wideId with id.toULong()
            first with ""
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
