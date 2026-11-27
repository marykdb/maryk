package maryk.datastore.remote

import java.net.ServerSocket
import maryk.core.models.IsRootDataModel
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.test.FloatingFilterPlanRecord
import maryk.datastore.test.assertOrderedFloatingIndexBoundaries
import maryk.datastore.test.HistoryBoundsRegressionCases
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.LaggedSnapshotQuery
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.LaggedSnapshotScenario
import maryk.datastore.test.LiveReferencedRecord
import maryk.datastore.test.assertCurrentInventoryRejectsSameRevisionReplacement
import maryk.datastore.test.assertHistoryBackupVerifiesTheExportedRevisions
import maryk.datastore.test.assertLaggedRefillPosition
import maryk.datastore.test.assertLaggedSnapshotFlow
import maryk.datastore.test.assertLiveReplayWatermark
import maryk.datastore.test.assertOrderedReconnectMatchesPrimary
import maryk.datastore.test.assertPaginatedMultiEntryPlanMatchesPrimary
import maryk.datastore.test.assertSelectionIntegrity
import maryk.datastore.test.assertOrderedReconnectAfterSameRevisionRestore
import maryk.datastore.test.assertGetUpdatesKeepsDistinctPositions
import maryk.datastore.test.assertRepeatedGetOccurrences
import maryk.datastore.test.assertVisibleIndexReadAheadUsesOneRevision
import maryk.datastore.test.assertSetMemberDeletionInterval
import maryk.datastore.test.assertSecondaryIndexMutationAgreement
import maryk.datastore.test.assertSubmittedFilterMembership
import maryk.datastore.test.historyBoundsModels
import maryk.datastore.test.runDataStoreTests
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.CaseInsensitivePerson
import maryk.test.models.SelectionIntegrityModel
import maryk.datastore.test.GeoLocation
import maryk.datastore.test.assertGeoRadiusCandidateCoverage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HistoryBoundsRegressionTest {
    @Test
    fun historyBackupRechecksTheExportedIntermediateRevisions() = runBoundedIntegrationTest {
        for (replace in listOf(false, true)) {
            val store = openRemote(true, mapOf(1u to LaggedSnapshotRecord))
            try {
                assertHistoryBackupVerifiesTheExportedRevisions(store, replace)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun currentInventoryRejectsAReplacementAtTheSameRecordRevisions() = runBoundedIntegrationTest {
        val store = openRemote(false, mapOf(1u to LaggedSnapshotRecord))
        try {
            assertCurrentInventoryRejectsSameRevisionReplacement(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun submittedFiltersRemainStableDuringOpeningAndDelivery() = runBoundedIntegrationTest {
        for (getQuery in listOf(false, true)) {
            val store = openRemote(true, mapOf(1u to LiveReferencedRecord))
            try {
                assertSubmittedFilterMembership(store, getQuery)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun paginatedMultiEntryPlanMatchesPrimary() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to AnyValueSetIndexModel))
        try {
            assertPaginatedMultiEntryPlanMatchesPrimary(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun replayAdvanceWithoutValueChangeUpdatesLiveRecordRevision() = runBoundedIntegrationTest {
        val store = openRemote(false, mapOf(1u to LaggedSnapshotRecord))
        try {
            assertLiveReplayWatermark(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun orderedKeysSoftDeleteUsesTransitionVersion() = runBoundedIntegrationTest {
        cases.orderedKeysSoftDeleteUsesTransitionVersion()
    }

    @Test
    fun namedSearchConjunctionUsesIndependentTokens() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to CaseInsensitivePerson))
        try {
            runDataStoreTests(store, "namedSearchConjunctionUsesIndependentTokens")
            runDataStoreTests(store, "namedSearchUsesAllNestedSplitBoundaries")
        } finally {
            store.close()
        }
    }

    @Test
    fun orderedFloatingIndexBoundaries() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to FloatingFilterPlanRecord))
        try {
            assertOrderedFloatingIndexBoundaries(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun exclusiveDescendingIndexBoundarySurvivesRemoteTransport() = runBoundedIntegrationTest {
        val store = openRemote(true, historyBoundsModels)
        try {
            val model = HistoryBoundsModel
            val rows = listOf("z", "a").map { label ->
                model.create {
                    first with label
                    second with "group"
                }
            }
            val keys = store.execute(model.add(*rows.toTypedArray())).statuses.map {
                assertIs<AddSuccess<HistoryBoundsModel>>(it).key
            }
            val response = store.execute(
                model.scan(order = model.second.ref().descending(), startKey = keys.first(), includeStart = false)
            )
            assertTrue(assertIs<FetchByIndexScan>(response.dataFetchType).startKeyExclusive)
            assertEquals(listOf(keys.last()), response.values.map { it.key })
        } finally {
            store.close()
        }
    }

    @Test
    fun reconnectRefreshesAReplacementRestoredAtTheSameRevision() = runBoundedIntegrationTest {
        val store = openRemote(false, mapOf(1u to LaggedSnapshotRecord))
        try {
            assertOrderedReconnectAfterSameRevisionRestore(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun secondaryIndexMatchesPrimaryThroughVisibilityAndKeyReuse() = runBoundedIntegrationTest {
        for (history in listOf(false, true)) {
            val store = openRemote(history, mapOf(1u to AnyValueSetIndexModel))
            try {
                assertSecondaryIndexMutationAgreement(store)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun historicalScanTracksTheSetMemberDeletionInterval() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to AnyValueSetIndexModel))
        try {
            assertSetMemberDeletionInterval(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun getUpdatesKeepsDistinctPositionsAfterMissingKeyEnters() = runBoundedIntegrationTest {
        for (history in listOf(false, true)) {
            val remote = openRemote(history)
            try {
                assertGetUpdatesKeepsDistinctPositions(remote)
            } finally {
                remote.close()
            }
        }
    }

    @Test
    fun orderedReconnectAppliesEachEventAndMatchesThePrimaryView() = runBoundedIntegrationTest {
        for (history in listOf(false, true)) {
            val remote = openRemote(history)
            try {
                assertOrderedReconnectMatchesPrimary(remote)
            } finally {
                remote.close()
            }
        }
    }

    @Test
    fun retainedOpeningIdentityProtectsTheLiveListenerAfterKeyReuse() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to LaggedSnapshotRecord))
        try {
            for (query in LaggedSnapshotQuery.entries) {
                assertLaggedSnapshotFlow(store, query, LaggedSnapshotScenario.OpenAfterReuse,
                    projected = true, updateOpening = true)
                assertLaggedSnapshotFlow(store, query, LaggedSnapshotScenario.ReplaceWhileVisible, projected = true)
                assertLaggedSnapshotFlow(store, query, LaggedSnapshotScenario.Reincarnate, projected = true)
                assertLaggedSnapshotFlow(store, query, LaggedSnapshotScenario.ReplacementArrivesBeforeDelete, projected = true)
            }
            assertVisibleIndexReadAheadUsesOneRevision(store, projected = true)
            assertVisibleIndexReadAheadUsesOneRevision(store, projected = true, softDelete = true)
            assertLaggedRefillPosition(store, indexed = false, projected = true)
            assertRepeatedGetOccurrences(store, filtered = false, projected = true)
        } finally {
            store.close()
        }
    }

    @Test
    fun membershipRemovalUsesTheSameCheckpointAsOtherWindowChanges() = runBoundedIntegrationTest {
        cases.membershipRemovalUsesTheSameCheckpointAsOtherWindowChanges()
    }

    @Test
    fun shrinkingFilteredWindowKeepsItsCheckpoint() = runBoundedIntegrationTest {
        cases.shrinkingFilteredWindowKeepsItsCheckpoint()
    }

    @Test
    fun hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse() = runBoundedIntegrationTest {
        cases.hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse()
    }

    @Test
    fun sameRevisionUniqueTransferPreservesSurvivingOwnersAfterErasure() = runBoundedIntegrationTest {
        cases.sameRevisionReplaysValueChangeBeforeAReplacementClaim(retainsArchivedLifetimes = true)
    }

    @Test
    fun sameRevisionInitialReplayReleasesChainedUniqueClaims() = runBoundedIntegrationTest {
        cases.sameRevisionInitialReplayReleasesChainedUniqueClaims()
    }

    @Test
    fun partialInitialReplayResumesUniqueTransferWithoutRepeatingAppend() = runBoundedIntegrationTest {
        cases.partialInitialReplayResumesUniqueTransferWithoutRepeatingAppend()
    }

    private val cases = HistoryBoundsRegressionCases { openRemote(true) }

    @Test
    fun pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse() = runBoundedIntegrationTest {
        cases.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse()
    }

    @Test
    fun projectedCollectionsReplayUsesStoredQualifierIdentity() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to SelectionIntegrityModel))
        try {
            assertSelectionIntegrity(store)
        } finally {
            store.close()
        }
    }

    private suspend fun openRemote(
        history: Boolean,
        models: Map<UInt, IsRootDataModel> = historyBoundsModels + (2u to LaggedSnapshotRecord),
    ): IsDataStore {
        val store = InMemoryDataStore.open(
            keepAllVersions = history, keepUpdateHistoryIndex = history,
            dataModelsById = models,
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(store).start("127.0.0.1", port, wait = false)
        val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
        return object : IsDataStore by remote, TransactionalDataStore by remote, AtomicDataStore by remote,
            StateBackupDataStore by remote, ReplicationTombstoneCompactor by store {
            override suspend fun close() {
                try { remote.close() } finally {
                    server.stop(500, 500)
                    store.close()
                }
            }
        }
    }

    @Test
    fun subscribersRecoverAfterDisconnectDuringWriteTraffic() = runBoundedIntegrationTest {
        cases.subscribersRecoverAfterDisconnectDuringWriteTraffic()
    }

    @Test
    fun competingGuardedWritersPublishOnlyTheWinner() = runBoundedIntegrationTest {
        cases.competingGuardedWritersPublishOnlyTheWinner()
    }

    @Test
    fun repeatedBatchKeyProducesCompleteHistory() = runBoundedIntegrationTest {
        cases.repeatedBatchKeyProducesCompleteHistory()
    }

    @Test
    fun repeatedPointKeysKeepLiveInsertionPositions() = runBoundedIntegrationTest {
        cases.repeatedPointKeysKeepLiveInsertionPositions()
    }

    @Test
    fun filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges() = runBoundedIntegrationTest {
        cases.filteredCatchUpMatchesPrimaryRowsThroughMembershipChanges()
    }

    @Test
    fun atomicRevisionKeepsAllSelectedChangesAndFiltersBeforeLimit() = runBoundedIntegrationTest {
        cases.atomicRevisionKeepsAllSelectedChangesAndFiltersBeforeLimit()
    }

    @Test
    fun rollbackAndSavepointsKeepDurableHistoryAndHistoricalReads() = runBoundedIntegrationTest {
        cases.rollbackAndSavepointsKeepDurableHistoryAndHistoricalReads()
    }

    @Test
    fun deletedRecordHistoryPreservesLimitsAndCursorCeiling() = runBoundedIntegrationTest {
        cases.deletedRecordHistoryPreservesLimitsAndCursorCeiling()
    }

    @Test
    fun projectedHistoryKeepsDeletionAndRestorationWithinBounds() = runBoundedIntegrationTest {
        cases.projectedHistoryKeepsDeletionAndRestorationWithinBounds()
    }

    @Test
    fun changesAndUpdatesRespectDeletionAndRestorationWindows() = runBoundedIntegrationTest {
        cases.changesAndUpdatesRespectDeletionAndRestorationWindows()
    }

    @Test
    fun transactionReceiptArbitratesCompetingAppends() = runBoundedIntegrationTest {
        cases.transactionReceiptArbitratesCompetingAppends()
    }

    @Test
    fun historicalIndexPagesKeepSnapshotThroughLaterWrites() = runBoundedIntegrationTest {
        cases.historicalIndexPagesKeepSnapshotThroughLaterWrites()
    }

    @Test
    fun geoRadiusCandidateCoverage() = runBoundedIntegrationTest {
        val store = openRemote(true, mapOf(1u to GeoLocation))
        try {
            assertGeoRadiusCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun unicodeIndexOrderAgreesWithPrimaryFilters() = runBoundedIntegrationTest {
        cases.unicodeIndexOrderAgreesWithPrimaryFilters()
    }

    @Test
    fun prefixScanKeepsMatchingSuffixesAndResidualPredicates() = runBoundedIntegrationTest {
        cases.prefixScanKeepsMatchingSuffixesAndResidualPredicates()
    }

    @Test
    fun filteredCursorKeepsTiesAfterLaterSoftDeletion() = runBoundedIntegrationTest {
        cases.filteredCursorKeepsTiesAfterLaterSoftDeletion()
    }

    @Test
    fun hardDeleteHistorySurvivesKeyReuseWithinItsWindow() = runBoundedIntegrationTest {
        cases.hardDeleteHistorySurvivesKeyReuseWithinItsWindow()
    }

    @Test
    fun transactionHistoryPreservesOrderedDurableRevisions() = runBoundedIntegrationTest {
        cases.transactionHistoryPreservesOrderedDurableRevisions()
    }
}
