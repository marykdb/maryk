package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.getUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.HistoryBoundsRegressionCases
import maryk.datastore.test.historyBoundsModels
import maryk.datastore.indexeddb.processors.createHardDeleteHistoryRowKey
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import maryk.datastore.test.assertTransactionReceiptArbitratesCompetingAppends
import maryk.datastore.test.GeoLocation
import maryk.datastore.test.OrderedSingletonRecord
import maryk.datastore.test.ReversedSearchDocument
import maryk.datastore.test.NestedSearchDocument
import maryk.datastore.test.assertGeoPolygonCandidateCoverage
import maryk.datastore.test.assertOrderedSingletonScan
import maryk.datastore.test.assertReversedNamedSearch
import maryk.datastore.test.assertNestedNamedSearch
import maryk.datastore.test.assertGeoRadiusCandidateCoverage
import maryk.datastore.test.RollbackUniqueRecord
import maryk.datastore.test.assertLateUniqueConflictRollsBack
import maryk.datastore.test.assertExhaustedRevisionStillReplaysReceipts
import maryk.test.models.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlin.random.Random

class HistoryBoundsRegressionTest {
    @Test
    fun lateNestedUniqueConflictRollsBackEarlierClaimsAndHistory() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "late-unique-rollback-${Random.nextInt()}", mapOf(1u to RollbackUniqueRecord),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try { assertLateUniqueConflictRollsBack(store) } finally { store.close() }
    }

    @Test
    fun exhaustedRevisionStillReplaysReceipts() = runTest {
        installIndexedDbForTests()
        val database = "receipt-exhaustion-${Random.nextInt()}"
        assertExhaustedRevisionStillReplaysReceipts { IndexedDbDataStore.open(database, mapOf(1u to Log)) }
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
    fun closingWriterDoesNotPublishStagedChanges() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val database = "staged-writer-close-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(
            database, historyBoundsModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        HistoryBoundsRegressionCases { open() }.closingWriterDoesNotPublishStagedChanges(::open)
    }

    @Test
    fun subscribersRecoverAfterDisconnectDuringWriteTraffic() = runTest(timeout = 3.minutes) {
        cases.subscribersRecoverAfterDisconnectDuringWriteTraffic()
    }

    @Test
    fun currentOnlyFilteredCatchUpMatchesPrimaryRows() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        HistoryBoundsRegressionCases { name ->
            IndexedDbDataStore.open(
                "$name-${Random.nextInt()}", historyBoundsModels, keepAllVersions = false, keepUpdateHistoryIndex = true,
            )
        }.filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges(checkHistory = false)
    }

    @Test
    fun competingGuardedWritersPublishOnlyTheWinner() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val database = "guarded-writers-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(
            database, historyBoundsModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        HistoryBoundsRegressionCases { open() }.competingGuardedWritersPublishOnlyTheWinner(::open)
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
        installIndexedDbForTests()
        IndexedDbDataStore.open(
            databaseName = "$name-${Random.nextInt()}",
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
    fun transactionReceiptArbitratesAcrossConnections() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val database = "receipt-race-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(
            databaseName = database,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = historyBoundsModels,
        )
        val first = open()
        try {
            val second = open()
            try {
                assertTransactionReceiptArbitratesCompetingAppends(first, second)
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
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
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "geo-radius-cover-${Random.nextInt()}", dataModelsById = mapOf(1u to GeoLocation)
        )
        try {
            assertGeoRadiusCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun widePolygonAndMeridianEdgesReachTheSamePrimaryAndIndexRows() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "geo-polygon-cover-${Random.nextInt()}", dataModelsById = mapOf(1u to GeoLocation)
        )
        try {
            assertGeoPolygonCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun orderedSingletonScanPreservesPhysicalMembershipAndCursor() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "ordered-singleton-${Random.nextInt()}", dataModelsById = mapOf(1u to OrderedSingletonRecord)
        )
        try {
            assertOrderedSingletonScan(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun nestedNamedSearchPreservesMembershipAcrossPagesAndChanges() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "nested-named-search-${Random.nextInt()}",
            dataModelsById = mapOf(1u to NestedSearchDocument),
            keepAllVersions = true,
        )
        try {
            assertNestedNamedSearch(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun reversedNamedSearchMatchesPrimaryValues() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            databaseName = "reversed-named-search-${Random.nextInt()}", dataModelsById = mapOf(1u to ReversedSearchDocument), keepAllVersions = true,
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
            installIndexedDbForTests()
            IndexedDbDataStore.open(
                "$name-${Random.nextInt()}", historyBoundsModels, keepAllVersions = false, keepUpdateHistoryIndex = true,
            )
        }.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse(retainsHistoricalValues = false)
    }

    @Test
    fun rejectedUpdateHistoryIndexTogglePreservesCompactedDeletion() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val database = "history-index-toggle-${Random.nextInt()}"
        val model = HistoryBoundsModel
        suspend fun open(enabled: Boolean) = IndexedDbDataStore.open(
            database, historyBoundsModels, keepAllVersions = true, keepUpdateHistoryIndex = enabled,
        )
        val indexed = open(true)
        val (key, revision) = try {
            val added = assertIs<AddSuccess<HistoryBoundsModel>>(indexed.execute(model.add(model.create {
                first with "before deletion"
                second with "value"
            })).statuses.single())
            val deleted = assertIs<DeleteSuccess<HistoryBoundsModel>>(
                indexed.execute(model.delete(added.key, hardDelete = true)).statuses.single(),
            ).version
            indexed.compactReplicationTombstones(deleted)
            added.key to deleted
        } finally {
            indexed.close()
        }
        assertFailsWith<RequestException> { open(false).close() }
        val reopened = open(true)
        try {
            val response = reopened.execute(model.getUpdates(key, fromVersion = revision, toVersion = revision))
            assertEquals(listOf(RemovalUpdate(key, revision, HardDelete)), response.updates.drop(1))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse() = runTest(timeout = 3.minutes) {
        cases.hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse()
    }

    @Test
    fun contradictoryDeleteMarkerPreservesARecordedChange() = runTest(timeout = 3.minutes) {
        cases.contradictoryDeleteMarkerPreservesARecordedChange { store, key, version ->
            val indexed = store as IndexedDbDataStore
            indexed.byteStore.put("uh:1", createUpdateHistoryRowKey(version, key), byteArrayOf(1))
            indexed.byteStore.put("hdk:1", createHardDeleteHistoryRowKey(key, version), byteArrayOf(1))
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
