package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertGeneratedSetHistoryMatchesPrimary
import maryk.core.clock.HLC
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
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
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

class MultiEntryIndexFlowTest {
    @Test
    fun referencedRefreshRetainsOpeningIndexBoundary() = runTest(timeout = 3.minutes) {
        for (retained in listOf(true, false)) for (descending in listOf(false, true))
            for (anchorChange in ReferencedIndexAnchorChange.entries) for (updates in listOf(false, true)) {
                val store = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster",
                    directoryPath = listOf("maryk", "referenced-frozen-index-window-${Random.nextInt()}"),
                    dataModelsById = referencedIndexFlowBoundaryModels, keepAllVersions = retained,
                )
                try {
                    assertReferencedIndexFlowBoundary(store, descending, anchorChange, updates)
                } finally {
                    store.close()
                }
            }
    }

    @Test
    fun generatedSetHistoryMatchesPrimary() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "set-index-history-${Random.nextInt()}"),
            dataModelsById = mapOf(1u to AnyValueSetIndexModel), keepAllVersions = true,
        )
        try {
            assertGeneratedSetHistoryMatchesPrimary(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun repairRestoresTheSetMemberDeletionInterval() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "set-deletion-repair-${Random.nextInt()}"),
            dataModelsById = mapOf(1u to AnyValueSetIndexModel), keepAllVersions = true,
        )
        try {
            val dirs = store.getTableDirs(AnyValueSetIndexModel) as HistoricTableDirectories
            assertSetMemberDeletionInterval(store) { reference, valueAndKey, revision ->
                store.runTransaction { tr ->
                    val qualifier = encodeZeroFreeUsing01(reference, valueAndKey)
                    tr.clear(packVersionedKey(dirs.historicIndexPrefix, qualifier, version = HLC.toStorageBytes(HLC(revision))))
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun incrementalChangesRetainCursorMembership() = runTest(timeout = 3.minutes) {
        for (descending in listOf(false, true)) for (scenario in IndexCursorFlowChange.entries) {
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "cursor-membership-$descending-$scenario-${Random.nextInt()}"),
                dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertIndexCursorFlowMembership(store, descending, scenario)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun refillPreservesDistinctRowsAndTheirOrder() = runTest(timeout = 3.minutes) {
        for (descending in listOf(false, true)) {
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "multi-entry-flow-$descending-${Random.nextInt()}"),
                dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertMultiEntryIndexFlowRefill(store, descending)
            } finally {
                store.close()
            }
        }
    }
    @Test
    fun refillRetainsFrozenStartAndCursorBoundaries() = runTest(timeout = 3.minutes) {
        for (descending in listOf(false, true)) for (origin in IndexFlowBoundaryOrigin.entries) for (limit in listOf(1u, 2u)) {
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "frozen-index-flow-$descending-$origin-$limit-${Random.nextInt()}"),
                dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertFrozenIndexFlowBoundary(store, descending, origin, limit)
            } finally {
                store.close()
            }
        }
    }
    @Test
    fun scanUpdatesRefillsWithRowsOlderThanFromVersion() = runTest(timeout = 3.minutes) {
        for (descending in listOf(false, true)) {
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "old-row-refill-$descending-${Random.nextInt()}"),
                dataModelsById = mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertScanUpdatesOldRecordRefill(store, descending)
            } finally {
                store.close()
            }
        }
    }
}
