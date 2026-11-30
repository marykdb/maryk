package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.test.assertAnchoredIndexPagination
import maryk.deleteFolder
import maryk.test.models.AnyValueSetIndexModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class HistoricIndexStartKeyTest {
    @Test
    fun anchoredMultiEntryPagesMatchOneShotScan() = runTest {
        for (historical in listOf(false, true)) {
            val folder = createTestDBFolder("anchored-index-pagination")
            try {
                RocksDBDataStore.open(
                    relativePath = folder,
                    keepAllVersions = historical,
                    dataModelsById = mapOf(1u to AnyValueSetIndexModel),
                ).use {
                    assertAnchoredIndexPagination(this, historical)
                }
            } finally {
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun ascendingDirectExclusiveStartKeepsLaterOccurrence() = runTest {
        assertDirectExclusiveStartKeepsLaterOccurrence(ASC, listOf("b", "c", "a", "d"))
    }

    @Test
    fun descendingDirectExclusiveStartKeepsLaterOccurrence() = runTest {
        assertDirectExclusiveStartKeepsLaterOccurrence(DESC, listOf("a", "c", "b", "d"))
    }

    private suspend fun assertDirectExclusiveStartKeepsLaterOccurrence(direction: Direction, expected: List<String>) {
        val model = AnyValueSetIndexModel
        val folder = createTestDBFolder("historic-index-start-key")
        try {
            RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model)).use {
                val added = execute(model.add(
                    model.create {
                        name with "a"
                        setValues with setOf("s3")
                    },
                    model.create {
                        name with "b"
                        setValues with setOf("s1")
                    },
                    model.create {
                        name with "c"
                        setValues with setOf("s2")
                    },
                    model.create {
                        name with "d"
                        setValues with setOf("s0", "s4")
                    },
                )).statuses.map { assertIs<AddSuccess<AnyValueSetIndexModel>>(it) }
                val version = added.maxOf { it.version }
                val startKey = added.last().key
                val index = model.ref { setValues.any() }
                val order = if (direction == ASC) index.ascending() else index.descending()
                val current = execute(model.scan(order = order, startKey = startKey, includeStart = false))
                val historic = execute(
                    model.scan(order = order, startKey = startKey, includeStart = false, toVersion = version)
                )
                assertIs<FetchByIndexScan>(current.dataFetchType)
                assertIs<FetchByIndexScan>(historic.dataFetchType)
                assertEquals(expected, current.values.map { it.values { name } }, "current scan")
                assertEquals(expected, historic.values.map { it.values { name } }, "historic scan")
            }
        } finally {
            deleteFolder(folder)
        }
    }
}
