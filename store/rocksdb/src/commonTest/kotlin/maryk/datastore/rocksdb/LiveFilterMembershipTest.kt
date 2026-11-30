package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.liveReferenceModels
import maryk.datastore.test.LiveGeoFilter
import maryk.datastore.test.assertGeoParentFilterChanges
import maryk.datastore.test.LiveSearchFilter
import maryk.datastore.test.assertNamedFilterChanges
import maryk.datastore.test.assertReferencedFilterAddition
import maryk.datastore.test.assertReferencedTargetRefillsLiveWindow
import maryk.datastore.test.assertIncludedSoftDeletionIsMembershipOnly
import maryk.datastore.test.assertReferencedOwnerBatchDeletions
import maryk.datastore.test.assertReferencedTargetChangesLiveView
import maryk.datastore.test.assertSubmittedFilterMembership
import kotlin.test.Test

class LiveFilterMembershipTest {
    @Test
    fun referencedOwnerBatchDeletionsKeepTheirReasonsAndRevisions() = runTest {
        withStore {
            assertReferencedOwnerBatchDeletions(it, hardDelete = true)
            assertReferencedOwnerBatchDeletions(it, hardDelete = false)
        }
    }

    @Test
    fun changingAReferencedRecordChangesTheLiveView() = runTest {
        withStore(history = true) {
            assertReferencedTargetChangesLiveView(it, updatesRequest = true)
            assertReferencedTargetRefillsLiveWindow(it, newestFirst = true)
            assertIncludedSoftDeletionIsMembershipOnly(it)
        }
    }

    @Test
    fun submittedFiltersRemainStableDuringOpeningAndDelivery() = runTest {
        for (getQuery in listOf(false, true)) withStore { assertSubmittedFilterMembership(it, getQuery) }
    }

    private suspend fun withStore(history: Boolean = false, block: suspend (IsDataStore) -> Unit) {
        val folder = createTestDBFolder("live-filter-membership")
        val store = RocksDBDataStore.open(
            relativePath = folder, dataModelsById = liveReferenceModels, keepAllVersions = history, keepUpdateHistoryIndex = history,
        )
        try {
            block(store)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun changesRespectGeoParentMembership() = runTest {
        for (kind in LiveGeoFilter.entries) for (getQuery in listOf(false, true)) {
            withStore { assertGeoParentFilterChanges(it, kind, getQuery) }
        }
    }

    @Test
    fun additionsRespectReferencedFilters() = runTest {
        for (getQuery in listOf(false, true)) withStore { assertReferencedFilterAddition(it, getQuery) }
    }

    @Test
    fun changesRespectNamedFilters() = runTest {
        for (filter in LiveSearchFilter.entries) for (negated in listOf(false, true)) for (getQuery in listOf(false, true)) {
            withStore { assertNamedFilterChanges(it, filter, negated, getQuery) }
        }
    }
}
