package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertGeneratedSetHistoryMatchesPrimary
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
import maryk.test.models.AnyValueSetIndexModel
import kotlin.test.Test
import kotlin.random.Random

class MultiEntryIndexFlowTest {
    @Test
    fun referencedRefreshRetainsOpeningIndexBoundary() = runTest() {
        installIndexedDbForTests()
        for (retained in listOf(true, false)) for (descending in listOf(false, true))
            for (anchorChange in ReferencedIndexAnchorChange.entries) for (updates in listOf(false, true)) {
                val store = IndexedDbDataStore.open(
                    "referenced-frozen-index-window-${Random.nextInt()}",
                    referencedIndexFlowBoundaryModels, keepAllVersions = retained,
                )
                try {
                    assertReferencedIndexFlowBoundary(store, descending, anchorChange, updates)
                } finally {
                    store.close()
                }
            }
    }

    @Test
    fun generatedSetHistoryMatchesPrimary() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "set-index-history-${Random.nextInt()}",
            mapOf(1u to AnyValueSetIndexModel), keepAllVersions = true,
        )
        try {
            assertGeneratedSetHistoryMatchesPrimary(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun incrementalChangesRetainCursorMembership() = runTest {
        installIndexedDbForTests()
        for (descending in listOf(false, true)) for (scenario in IndexCursorFlowChange.entries) {
            val store = IndexedDbDataStore.open(
                "cursor-membership-$descending-$scenario-${Random.nextInt()}",
                mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertIndexCursorFlowMembership(store, descending, scenario)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun refillPreservesDistinctRowsAndTheirOrder() = runTest() {
        installIndexedDbForTests()
        for (descending in listOf(false, true)) {
            val store = IndexedDbDataStore.open(
                "multi-entry-flow-$descending-${Random.nextInt()}",
                mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertMultiEntryIndexFlowRefill(store, descending)
            } finally {
                store.close()
            }
        }
    }
    @Test
    fun refillRetainsFrozenStartAndCursorBoundaries() = runTest() {
        installIndexedDbForTests()
        for (descending in listOf(false, true)) for (origin in IndexFlowBoundaryOrigin.entries) for (limit in listOf(1u, 2u)) {
            val store = IndexedDbDataStore.open(
                "frozen-index-flow-$descending-$origin-$limit-${Random.nextInt()}",
                mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertFrozenIndexFlowBoundary(store, descending, origin, limit)
            } finally {
                store.close()
            }
        }
    }
    @Test
    fun scanUpdatesRefillsWithRowsOlderThanFromVersion() = runTest() {
        installIndexedDbForTests()
        for (descending in listOf(false, true)) {
            val store = IndexedDbDataStore.open(
                "old-row-refill-$descending-${Random.nextInt()}",
                mapOf(1u to AnyValueMapIndexModel), keepAllVersions = true,
            )
            try {
                assertScanUpdatesOldRecordRefill(store, descending)
            } finally {
                store.close()
            }
        }
    }
}
