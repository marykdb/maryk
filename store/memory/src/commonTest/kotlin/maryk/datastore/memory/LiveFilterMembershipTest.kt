package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.LiveReferencedRecord
import maryk.datastore.test.liveReferenceModels
import maryk.datastore.test.LiveGeoFilter
import maryk.datastore.test.assertGeoParentFilterChanges
import maryk.datastore.test.LiveSearchFilter
import maryk.datastore.test.assertNamedFilterChanges
import maryk.datastore.test.assertReferenceReadsUseRegisteredSchema
import maryk.datastore.test.assertReferencedFilterAddition
import maryk.datastore.test.assertIncludedSoftDeletionIsMembershipOnly
import maryk.datastore.test.assertReferencedOwnerBatchDeletions
import maryk.datastore.test.assertReferencedTargetChangesLiveView
import maryk.datastore.test.assertReferencedTargetRefillsLiveWindow
import maryk.datastore.test.assertSubmittedFilterMembership
import kotlin.test.Test

class LiveFilterMembershipTest {
    @Test
    fun referencedOwnerBatchDeletionsKeepTheirReasonsAndRevisions() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = liveReferenceModels, keepAllVersions = false)
        try {
            assertReferencedOwnerBatchDeletions(store, hardDelete = true)
            assertReferencedOwnerBatchDeletions(store, hardDelete = false)
        } finally {
            store.close()
        }
    }

    @Test
    fun includedSoftDeletionOnlyRemovesQueryMembership() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = liveReferenceModels)
        try {
            assertIncludedSoftDeletionIsMembershipOnly(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun referencedReadsUseTheRegisteredSchema() = runTest {
        assertReferenceReadsUseRegisteredSchema { InMemoryDataStore.open(dataModelsById = it) }
    }

    @Test
    fun changingAReferencedRecordRefillsTheProjectedWindow() = runTest {
        for (newestFirst in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = liveReferenceModels, keepAllVersions = newestFirst, keepUpdateHistoryIndex = newestFirst)
            try {
                assertReferencedTargetRefillsLiveWindow(store, newestFirst)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun changingAReferencedRecordChangesTheLiveView() = runTest {
        for (updatesRequest in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = liveReferenceModels)
            try {
                assertReferencedTargetChangesLiveView(store, updatesRequest = updatesRequest)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun submittedFiltersRemainStableDuringOpeningAndDelivery() = runTest {
        for (getQuery in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to LiveReferencedRecord))
            try {
                assertSubmittedFilterMembership(store, getQuery)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun changesRespectGeoParentMembership() = runTest {
        for (kind in LiveGeoFilter.entries) for (getQuery in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to LiveReferencedRecord))
            try {
                assertGeoParentFilterChanges(store, kind, getQuery)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun changesRespectNamedFilters() = runTest {
        for (filter in LiveSearchFilter.entries) for (negated in listOf(false, true)) for (getQuery in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to LiveReferencedRecord))
            try {
                assertNamedFilterChanges(store, filter, negated, getQuery)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun additionsRespectReferencedFilters() = runTest {
        for (getQuery in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to LiveReferencedRecord))
            try {
                assertReferencedFilterAddition(store, getQuery)
            } finally {
                store.close()
            }
        }
    }
}
