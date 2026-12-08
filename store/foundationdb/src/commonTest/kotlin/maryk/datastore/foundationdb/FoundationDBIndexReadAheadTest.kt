package maryk.datastore.foundationdb

import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Direction
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.foundationdb.processors.helpers.TransactionRunner
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.scanIndex
import maryk.datastore.shared.ScanType
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

private object IndexedReadAheadRecord : RootDataModel<IndexedReadAheadRecord>(
    indexes = { listOf(Multiple(IndexedReadAheadRecord.rank.ref(), IndexedReadAheadRecord.group.ref())) },
) {
    val rank by string(1u)
    val group by string(2u)
}

class FoundationDBIndexReadAheadTest {
    @Test
    fun currentIndexScanReadsCreationMarkersOnlyForMatchingIndexRows() = runBoundedIntegrationTest {
        val model = IndexedReadAheadRecord
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "index-read-ahead", Uuid.random().toString()),
            dataModelsById = mapOf(1u to model),
        )
        try {
            val retained = setOf(0, 17, 35, 63)
            val records = Array(64) { index -> model.create {
                rank with index.toString().padStart(2, '0')
                group with if (index in retained) "match" else "skip"
            } }
            val keys = store.bulkAdd(model.add(*records)).statuses.map { assertIs<AddSuccess<IndexedReadAheadRecord>>(it).key }
            val expected = keys.filterIndexed { index, _ -> index in retained }
            val filter = Equals(model.group.ref() with "match")
            val request = model.scan(where = filter, limit = 16u)
            val directories = store.getTableDirs(model)
            val index = requireNotNull(model.Meta.indexes).single()
            val markerConflicts = byteArrayOf(-1, -1) + "/transaction/read_conflict_range/".encodeToByteArray() +
                directories.keysPrefix
            for (direction in Direction.entries) {
                val creationReads = mutableListOf<Key<IndexedReadAheadRecord>>()
                val runner = object : TransactionRunner {
                    override fun <T> run(block: (Transaction) -> T): T = store.tc.run { transaction ->
                        val result = block(transaction)
                        // Special keys expose the begin (1) and end (0) of each read conflict range.
                        for (conflict in transaction.getRange(Range.startsWith(markerConflicts)).asList().awaitResult()) {
                            if (conflict.value.single() == '1'.code.toByte()) {
                                creationReads += model.key(conflict.key.copyOfRange(markerConflicts.size, conflict.key.size))
                            }
                        }
                        result
                    }
                }
                val found = mutableListOf<Key<IndexedReadAheadRecord>>()
                scanIndex(runner, directories, request, ScanType.IndexScan(index, direction),
                    model.createScanRange(filter, startKey = null), continuation = null) { _, key, _, _ ->
                    found += key
                    true
                }
                assertEquals(if (direction == Direction.ASC) expected else expected.reversed(), found)
                assertEquals(expected.toSet(), creationReads.toSet(), "Creation-marker reads in $direction order")
                assertEquals(expected.size, creationReads.size)
            }
        } finally {
            store.close()
        }
    }
}
