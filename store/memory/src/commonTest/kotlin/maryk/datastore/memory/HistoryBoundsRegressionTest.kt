package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.query.requests.scanUpdates
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.HistoryBoundsRegressionCases
import maryk.datastore.test.assertHistoryPagingRestartsAfterReplay
import maryk.test.models.Log
import maryk.datastore.test.historyBoundsModels
import maryk.datastore.test.GeoLocation
import maryk.datastore.test.OrderedSingletonRecord
import maryk.datastore.test.ReversedSearchDocument
import maryk.datastore.test.NestedSearchDocument
import maryk.datastore.test.assertGeoPolygonCandidateCoverage
import maryk.datastore.test.assertOrderedSingletonScan
import maryk.datastore.test.assertReversedNamedSearch
import maryk.datastore.test.assertNestedNamedSearch
import maryk.datastore.test.assertGeoRadiusCandidateCoverage
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class HistoryBoundsRegressionTest {
    @Test
    fun historyPagingRestartsAfterReplay() = runTest(timeout = 3.minutes) {
        val store = InMemoryDataStore.open(keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = mapOf(1u to Log))
        try {
            assertHistoryPagingRestartsAfterReplay(store, store)
        } finally {
            store.close()
        }
    }

    @Test
    fun membershipRemovalUsesTheSameCheckpointAsOtherWindowChanges() = runTest(timeout = 3.minutes) {
        cases.membershipRemovalUsesTheSameCheckpointAsOtherWindowChanges()
    }

    @Test
    fun shrinkingFilteredWindowKeepsItsCheckpoint() = runTest(timeout = 3.minutes) {
        cases.shrinkingFilteredWindowKeepsItsCheckpoint()
    }

    @Test
    fun subscribersRecoverAfterDisconnectDuringWriteTraffic() = runTest(timeout = 3.minutes) {
        cases.subscribersRecoverAfterDisconnectDuringWriteTraffic()
    }

    @Test
    fun currentOnlyFilteredCatchUpMatchesPrimaryRows() = runTest(timeout = 3.minutes) {
        HistoryBoundsRegressionCases { _ ->
            InMemoryDataStore.open(
                keepAllVersions = false, keepUpdateHistoryIndex = true, dataModelsById = historyBoundsModels,
            )
        }.filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges(checkHistory = false)
    }

    @Test
    fun competingGuardedWritersPublishOnlyTheWinner() = runTest(timeout = 3.minutes) {
        cases.competingGuardedWritersPublishOnlyTheWinner()
    }

    @Test
    fun filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges() = runTest(timeout = 3.minutes) {
        cases.filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges()
    }

    @Test
    fun repeatedPointKeysKeepLiveInsertionPositions() = runTest(timeout = 3.minutes) {
        cases.repeatedPointKeysKeepLiveInsertionPositions()
    }

    @Test
    fun repeatedBatchKeyProducesCompleteHistory() = runTest(timeout = 3.minutes) {
        cases.repeatedBatchKeyProducesCompleteHistory()
    }

    @Test
    fun currentOnlyPointUpdatesRetainDeletesAcrossCompactionAndReuse() = runTest {
        HistoryBoundsRegressionCases {
            InMemoryDataStore.open(
                keepAllVersions = false, keepUpdateHistoryIndex = true, dataModelsById = historyBoundsModels,
            )
        }.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse(retainsHistoricalValues = false)
    }

    @Test
    fun historicalPointUpdatesRetainDeletesAcrossCompactionAndReuse() = runTest {
        cases.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse()
    }

    @Test
    fun hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse() = runTest {
        cases.hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse()
    }

    @Test
    fun emptyCurrentOnlyScanRejectsAnUnavailableHistoryDepth() = runTest {
        val store = InMemoryDataStore.open(keepAllVersions = false, dataModelsById = historyBoundsModels)
        try {
            assertFailsWith<RequestException> {
                store.execute(HistoryBoundsModel.scanUpdates(maxVersions = 2u, orderedKeys = emptyList()))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun repeatedPointKeysDoNotRepeatRevisions() = runTest(timeout = 3.minutes) {
        cases.repeatedPointKeysDoNotRepeatRevisions()
    }

    @Test
    fun orderedKeysSoftDeleteUsesTransitionVersion() = runTest(timeout = 3.minutes) {
        cases.orderedKeysSoftDeleteUsesTransitionVersion()
    }

    @Test
    fun orderedKeysSoftDeleteOutsideRequestedWindowIsMembershipOnly() = runTest(timeout = 3.minutes) {
        cases.orderedKeysSoftDeleteOutsideRequestedWindowIsMembershipOnly()
    }

    @Test
    fun orderedKeysNewMemberAppearsOnceWithItsLatestValues() = runTest(timeout = 3.minutes) {
        cases.orderedKeysNewMemberAppearsOnceWithItsLatestValues()
    }

    private val cases = HistoryBoundsRegressionCases { _ ->
        InMemoryDataStore.open(
            keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = historyBoundsModels,
        )
    }

    @Test
    fun atomicRevisionKeepsAllSelectedChangesAndFiltersBeforeLimit() = runTest(timeout = 3.minutes) {
        cases.atomicRevisionKeepsAllSelectedChangesAndFiltersBeforeLimit()
    }

    @Test
    fun rollbackAndSavepointsKeepDurableHistoryAndHistoricalReads() = runTest(timeout = 3.minutes) {
        cases.rollbackAndSavepointsKeepDurableHistoryAndHistoricalReads()
    }

    @Test
    fun deletedRecordHistoryPreservesLimitsAndCursorCeiling() = runTest(timeout = 3.minutes) {
        cases.deletedRecordHistoryPreservesLimitsAndCursorCeiling()
    }

    @Test
    fun projectedHistoryKeepsDeletionAndRestorationWithinBounds() = runTest(timeout = 3.minutes) {
        cases.projectedHistoryKeepsDeletionAndRestorationWithinBounds()
    }

    @Test
    fun changesAndUpdatesRespectDeletionAndRestorationWindows() = runTest(timeout = 3.minutes) {
        cases.changesAndUpdatesRespectDeletionAndRestorationWindows()
    }

    @Test
    fun recordCreatedAfterTheCutoffIsNotAHardDelete() = runTest(timeout = 3.minutes) {
        cases.recordCreatedAfterTheCutoffIsNotAHardDelete()
    }

    @Test
    fun sameRevisionReplaysSoftDeleteBeforeAReplacementClaim() = runTest(timeout = 3.minutes) {
        cases.sameRevisionReplaysSoftDeleteBeforeAReplacementClaim()
    }

    @Test
    fun sameRevisionReplaysValueChangeBeforeAReplacementClaim() = runTest(timeout = 3.minutes) {
        cases.sameRevisionReplaysValueChangeBeforeAReplacementClaim(retainsArchivedLifetimes = true)
    }

    @Test
    fun sameRevisionInitialReplayReleasesChainedUniqueClaims() = runTest(timeout = 3.minutes) {
        cases.sameRevisionInitialReplayReleasesChainedUniqueClaims()
    }

    @Test
    fun partialInitialReplayResumesUniqueTransferWithoutRepeatingAppend() = runTest(timeout = 3.minutes) {
        cases.partialInitialReplayResumesUniqueTransferWithoutRepeatingAppend()
    }

    @Test
    fun completeHistoryPreservesCreationValuesThroughReplay() = runTest(timeout = 3.minutes) {
        cases.completeHistoryPreservesCreationValuesThroughReplay()
    }

    @Test
    fun transactionReceiptArbitratesCompetingAppends() = runTest(timeout = 3.minutes) {
        cases.transactionReceiptArbitratesCompetingAppends()
    }

    @Test
    fun historicalIndexPagesKeepSnapshotThroughLaterWrites() = runTest(timeout = 3.minutes) {
        cases.historicalIndexPagesKeepSnapshotThroughLaterWrites()
    }

    @Test
    fun geoRadiusCandidateCoverage() = runTest(timeout = 3.minutes) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to GeoLocation))
        try {
            assertGeoRadiusCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun widePolygonAndMeridianEdgesReachTheSamePrimaryAndIndexRows() = runTest(timeout = 3.minutes) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to GeoLocation))
        try {
            assertGeoPolygonCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun orderedSingletonScanPreservesPhysicalMembershipAndCursor() = runTest(timeout = 3.minutes) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to OrderedSingletonRecord))
        try {
            assertOrderedSingletonScan(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun nestedNamedSearchPreservesMembershipAcrossPagesAndChanges() = runTest(timeout = 3.minutes) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to NestedSearchDocument), keepAllVersions = true)
        try {
            assertNestedNamedSearch(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun reversedNamedSearchMatchesPrimaryValues() = runTest(timeout = 3.minutes) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ReversedSearchDocument), keepAllVersions = true)
        try {
            assertReversedNamedSearch(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun unicodeIndexOrderAgreesWithPrimaryFilters() = runTest(timeout = 3.minutes) {
        cases.unicodeIndexOrderAgreesWithPrimaryFilters()
    }

    @Test
    fun prefixScanKeepsMatchingSuffixesAndResidualPredicates() = runTest(timeout = 3.minutes) {
        cases.prefixScanKeepsMatchingSuffixesAndResidualPredicates()
    }

    @Test
    fun filteredCursorKeepsTiesAfterLaterSoftDeletion() = runTest(timeout = 3.minutes) {
        cases.filteredCursorKeepsTiesAfterLaterSoftDeletion()
    }

    @Test
    fun hardDeleteHistorySurvivesKeyReuseWithinItsWindow() = runTest(timeout = 3.minutes) {
        cases.hardDeleteHistorySurvivesKeyReuseWithinItsWindow()
    }

    @Test
    fun transactionHistoryPreservesOrderedDurableRevisions() = runTest(timeout = 3.minutes) {
        cases.transactionHistoryPreservesOrderedDurableRevisions()
    }
}
