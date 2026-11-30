package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertGeneratedSetHistoryMatchesPrimary
import maryk.datastore.rocksdb.processors.helpers.createHistoricIndexKey
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.test.assertSetMemberDeletionInterval
import maryk.test.models.AnyValueSetIndexModel
import maryk.datastore.test.assertMultiEntryIndexFlowRefill
import maryk.datastore.test.assertScanUpdatesOldRecordRefill
import maryk.datastore.test.assertFrozenIndexFlowBoundary
import maryk.datastore.test.ReferencedIndexAnchorChange
import maryk.datastore.test.assertReferencedIndexFlowBoundary
import maryk.datastore.test.referencedIndexFlowBoundaryModels
import maryk.datastore.test.assertIndexCursorFlowMembership
import maryk.datastore.test.IndexCursorFlowChange
import maryk.datastore.test.IndexFlowBoundaryOrigin
import maryk.test.models.AnyValueMapIndexModel
import kotlin.test.Test
import maryk.createTestDBFolder
import maryk.deleteFolder

class MultiEntryIndexFlowTest {
    @Test
    fun referencedRefreshRetainsOpeningIndexBoundary() = runTest() {
        for (retained in listOf(true, false)) for (descending in listOf(false, true))
            for (anchorChange in ReferencedIndexAnchorChange.entries) for (updates in listOf(false, true)) {
                val folder = createTestDBFolder("referenced-frozen-index-window")
                val store = RocksDBDataStore.open(
                    relativePath = folder, dataModelsById = referencedIndexFlowBoundaryModels, keepAllVersions = retained,
                )
                try {
                    assertReferencedIndexFlowBoundary(store, descending, anchorChange, updates)
                } finally {
                    store.close()
                    deleteFolder(folder)
                }
            }
    }

    @Test
    fun generatedSetHistoryMatchesPrimary() = runTest {
        val folder = createTestDBFolder("set-index-history")
        val store = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = mapOf(1u to AnyValueSetIndexModel), keepAllVersions = true,
        )
        try {
            assertGeneratedSetHistoryMatchesPrimary(store)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun repairRestoresTheSetMemberDeletionInterval() = runTest {
        val folder = createTestDBFolder("set-deletion-repair")
        val store = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = mapOf(1u to AnyValueSetIndexModel), keepAllVersions = true,
        )
        try {
            val families = store.getColumnFamilies(AnyValueSetIndexModel) as HistoricTableColumnFamilies
            assertSetMemberDeletionInterval(store) { reference, valueAndKey, revision ->
                Transaction(store).use { transaction ->
                    transaction.delete(families.historic.index, createHistoricIndexKey(reference, valueAndKey, revision.toReversedVersionBytes()))
                    transaction.commit()
                }
            }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun incrementalChangesRetainCursorMembership() = runTest {
        for (descending in listOf(false, true)) for (scenario in IndexCursorFlowChange.entries) {
            val folder = createTestDBFolder("cursor-membership-$descending-$scenario")
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true)
            try {
                assertIndexCursorFlowMembership(store, descending, scenario)
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun refillPreservesDistinctRowsAndTheirOrder() = runTest() {
        for (descending in listOf(false, true)) {
            val folder = createTestDBFolder("multi-entry-flow-$descending")
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true)
            try {
                assertMultiEntryIndexFlowRefill(store, descending)
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }
    @Test
    fun refillRetainsFrozenStartAndCursorBoundaries() = runTest() {
        for (descending in listOf(false, true)) for (origin in IndexFlowBoundaryOrigin.entries) for (limit in listOf(1u, 2u)) {
            val folder = createTestDBFolder("frozen-index-flow-$descending-$origin-$limit")
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true)
            try {
                assertFrozenIndexFlowBoundary(store, descending, origin, limit)
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }
    @Test
    fun scanUpdatesRefillsWithRowsOlderThanFromVersion() = runTest() {
        for (descending in listOf(false, true)) {
            val folder = createTestDBFolder("scan-updates-old-refill-$descending")
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true)
            try {
                assertScanUpdatesOldRecordRefill(store, descending)
            } finally {
                store.close()
                deleteFolder(folder)
            }
        }
    }
}
