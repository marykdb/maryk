package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.LiveReferencedRecord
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
import kotlin.random.Random
import kotlin.test.Test

class LiveFilterMembershipTest {
    @Test
    fun referencedOwnerBatchDeletionsKeepTheirReasonsAndRevisions() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "referenced-owner-delete-${Random.nextInt()}", liveReferenceModels, keepAllVersions = false,
        )
        try {
            assertReferencedOwnerBatchDeletions(store, hardDelete = true)
            assertReferencedOwnerBatchDeletions(store, hardDelete = false)
        } finally {
            store.close()
        }
    }

    @Test
    fun peerChangesToAReferencedModelReachTheOwnerView() = runTest {
        installIndexedDbForTests()
        val database = "live-referenced-membership-${Random.nextInt()}"
        val models = liveReferenceModels
        val writer = IndexedDbDataStore.open(database, models, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val reader = IndexedDbDataStore.open(database, models, keepAllVersions = true, keepUpdateHistoryIndex = true)
            try {
                assertReferencedTargetChangesLiveView(reader, writer, updatesRequest = true)
                assertReferencedTargetRefillsLiveWindow(reader, newestFirst = true, writer = writer)
                assertIncludedSoftDeletionIsMembershipOnly(reader)
            } finally {
                reader.close()
            }
        } finally {
            writer.close()
        }
    }

    @Test
    fun submittedFiltersRemainStableDuringOpeningAndDelivery() = runTest {
        for (getQuery in listOf(false, true)) withStore { assertSubmittedFilterMembership(it, getQuery) }
    }

    private suspend fun withStore(block: suspend (IsDataStore) -> Unit) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "live-filter-membership-${Random.nextInt()}", mapOf(1u to LiveReferencedRecord),
        )
        try {
            block(store)
        } finally {
            store.close()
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
