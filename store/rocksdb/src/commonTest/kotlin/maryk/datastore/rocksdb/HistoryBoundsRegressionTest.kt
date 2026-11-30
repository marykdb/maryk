package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.HistoryBoundsRegressionCases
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
import kotlin.time.Duration.Companion.minutes
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes

class HistoryBoundsRegressionTest {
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
    fun orderedKeysCanReadCurrentSnapshotOnAHistoryRequest() = runTest(timeout = 3.minutes) {
        cases.orderedKeysCanReadCurrentSnapshotOnAHistoryRequest()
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

    private val cases = HistoryBoundsRegressionCases { name ->
        RocksDBDataStore.open(
            relativePath = createTestDBFolder(name),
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
    fun transactionReceiptArbitratesCompetingAppends() = runTest(timeout = 3.minutes) {
        cases.transactionReceiptArbitratesCompetingAppends()
    }

    @Test
    fun historicalIndexPagesKeepSnapshotThroughLaterWrites() = runTest(timeout = 3.minutes) {
        cases.historicalIndexPagesKeepSnapshotThroughLaterWrites()
    }

    @Test
    fun geoRadiusCandidateCoverage() = runTest(timeout = 3.minutes) {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("geo-radius-cover"), dataModelsById = mapOf(1u to GeoLocation)
        )
        try {
            assertGeoRadiusCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun widePolygonAndMeridianEdgesReachTheSamePrimaryAndIndexRows() = runTest(timeout = 3.minutes) {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("geo-polygon-cover"), dataModelsById = mapOf(1u to GeoLocation)
        )
        try {
            assertGeoPolygonCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun orderedSingletonScanPreservesPhysicalMembershipAndCursor() = runTest(timeout = 3.minutes) {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("ordered-singleton"), dataModelsById = mapOf(1u to OrderedSingletonRecord)
        )
        try {
            assertOrderedSingletonScan(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun nestedNamedSearchPreservesMembershipAcrossPagesAndChanges() = runTest(timeout = 3.minutes) {
        val folder = createTestDBFolder("nested-named-search")
        try {
            val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to NestedSearchDocument))
            try {
                assertNestedNamedSearch(store)
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun reversedNamedSearchMatchesPrimaryValues() = runTest(timeout = 3.minutes) {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("reversed-named-search"), dataModelsById = mapOf(1u to ReversedSearchDocument)
        )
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
    fun boundedScanUpdatesIncludeHardDeletesWithoutOrderedKeys() = runTest(timeout = 3.minutes) {
        cases.boundedScanUpdatesIncludeHardDeletesWithoutOrderedKeys()
    }

    @Test
    fun orderedKeysReconcileHardDeleteAtItsOriginalVersionOnce() = runTest(timeout = 3.minutes) {
        cases.orderedKeysReconcileHardDeleteAtItsOriginalVersionOnce()
    }

    @Test
    fun pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse() = runTest(timeout = 3.minutes) {
        cases.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse()
        HistoryBoundsRegressionCases { name ->
            RocksDBDataStore.open(
                relativePath = createTestDBFolder(name),
                keepAllVersions = false, keepUpdateHistoryIndex = true, dataModelsById = historyBoundsModels,
            )
        }.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse(retainsHistoricalValues = false)
    }

    @Test
    fun pointUpdatesReadRetainedDeletesWithoutAnUpdateHistoryIndex() = runTest(timeout = 3.minutes) {
        HistoryBoundsRegressionCases { name ->
            RocksDBDataStore.open(
                relativePath = createTestDBFolder(name),
                keepAllVersions = true, keepUpdateHistoryIndex = false, dataModelsById = historyBoundsModels,
            )
        }.apply {
            pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse()
            orderedKeysReconcileHardDeleteAtItsOriginalVersionOnce()
        }
    }

    @Test
    fun retainedDeletionsSurviveUpdateHistoryIndexToggle() = runTest(timeout = 3.minutes) {
        val path = createTestDBFolder("history-index-toggle")
        cases.retainedDeletionsSurviveUpdateHistoryIndexToggle { enabled ->
            RocksDBDataStore.open(
                relativePath = path, keepAllVersions = true,
                keepUpdateHistoryIndex = enabled, dataModelsById = historyBoundsModels,
            )
        }
    }

    @Test
    fun hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse() = runTest(timeout = 3.minutes) {
        cases.hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse()
    }

    @Test
    fun contradictoryDeleteMarkerPreservesARecordedChange() = runTest(timeout = 3.minutes) {
        cases.contradictoryDeleteMarkerPreservesARecordedChange { store, key, version ->
            val rocks = store as RocksDBDataStore
            val history = requireNotNull(rocks.getColumnFamilies(1u).updateHistory)
            Transaction(rocks).use { transaction ->
                transaction.put(history, version.toReversedVersionBytes() + key, byteArrayOf(1))
                transaction.commit()
            }
        }
    }

    @Test
    fun sameRevisionReplaysRemovalBeforeAReplacementClaim() = runTest(timeout = 3.minutes) {
        cases.sameRevisionReplaysRemovalBeforeAReplacementClaim()
    }

    @Test
    fun historyBackupIncludesTheHighestSupportedRecordRevision() = runTest(timeout = 3.minutes) {
        cases.historyBackupIncludesTheHighestSupportedRecordRevision()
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
        cases.sameRevisionReplaysValueChangeBeforeAReplacementClaim()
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
    fun transactionHistoryPreservesOrderedDurableRevisions() = runTest(timeout = 3.minutes) {
        cases.transactionHistoryPreservesOrderedDurableRevisions()
    }
}
