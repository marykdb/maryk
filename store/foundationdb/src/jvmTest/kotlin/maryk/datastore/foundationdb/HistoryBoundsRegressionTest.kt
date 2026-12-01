package maryk.datastore.foundationdb

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import maryk.datastore.remote.RemoteDataStore
import maryk.datastore.remote.RemoteStoreConfig
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.remote.awaitBoundPort
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.test.HistoryBoundsRegressionCases
import maryk.datastore.test.historyBoundsModels
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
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
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.random.Random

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
        val directory = listOf("maryk", "test", "guarded-writers", Random.nextInt().toString())
        suspend fun open() = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
            keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = historyBoundsModels,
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
        FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", name, Random.nextInt().toString()),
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
        val directory = listOf("maryk", "test", "receipt-race", Random.nextInt().toString())
        suspend fun open() = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = directory,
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
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "geo-radius-cover", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to GeoLocation),
        )
        try {
            assertGeoRadiusCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun widePolygonAndMeridianEdgesReachTheSamePrimaryAndIndexRows() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "geo-polygon-cover", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to GeoLocation),
        )
        try {
            assertGeoPolygonCandidateCoverage(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun orderedSingletonScanPreservesPhysicalMembershipAndCursor() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "ordered-singleton", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to OrderedSingletonRecord),
        )
        try {
            assertOrderedSingletonScan(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun nestedNamedSearchPreservesMembershipAcrossPagesAndChanges() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "nested-named-search", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to NestedSearchDocument),
        )
        try {
            assertNestedNamedSearch(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun reversedNamedSearchMatchesPrimaryValues() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "reversed-named-search", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to ReversedSearchDocument),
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
            FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "test", name, Random.nextInt().toString()),
                keepAllVersions = false, keepUpdateHistoryIndex = true, dataModelsById = historyBoundsModels,
            )
        }.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse(retainsHistoricalValues = false)
    }

    @Test
    fun pointUpdatesReadRetainedDeletesWithoutAnUpdateHistoryIndex() = runTest(timeout = 3.minutes) {
        HistoryBoundsRegressionCases(::openWithoutUpdateHistoryIndex).apply {
            pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse()
            orderedKeysReconcileHardDeleteAtItsOriginalVersionOnce()
        }
    }

    @Test
    fun retainedDeletionsSurviveUpdateHistoryIndexToggle() = runTest(timeout = 3.minutes) {
        assertUpdateHistoryIndexToggle(overHttp = false)
    }

    @Test
    fun remoteRetainedDeletionsSurviveUpdateHistoryIndexToggle() = runBlocking {
        withTimeout(3.minutes) { assertUpdateHistoryIndexToggle(overHttp = true) }
    }

    private suspend fun assertUpdateHistoryIndexToggle(overHttp: Boolean) {
        val path = listOf("maryk", "test", "history-index-toggle", Random.nextInt().toString())
        cases.retainedDeletionsSurviveUpdateHistoryIndexToggle { enabled ->
            val store = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster", directoryPath = path,
                keepAllVersions = true, keepUpdateHistoryIndex = enabled, dataModelsById = historyBoundsModels,
            )
            if (overHttp) openThroughRemote(store) else store
        }
    }

    @Test
    fun remotePointUpdatesReadRetainedDeletesWithoutAnUpdateHistoryIndex() = runBlocking {
        withTimeout(3.minutes) { assertRemotePointUpdatesReadRetainedDeletesWithoutAnUpdateHistoryIndex() }
    }

    private suspend fun assertRemotePointUpdatesReadRetainedDeletesWithoutAnUpdateHistoryIndex() {
        HistoryBoundsRegressionCases { name ->
            openThroughRemote(openWithoutUpdateHistoryIndex(name))
        }.pointUpdatesKeepHardDeleteAfterCompactionAndKeyReuse()
    }

    private suspend fun openThroughRemote(store: FoundationDBDataStore): IsDataStore {
        try {
            val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
            try {
                val port = server.awaitBoundPort()
                val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
                return object : IsDataStore by remote, ReplicationTombstoneCompactor by store {
                    override suspend fun close() {
                        try {
                            remote.close()
                        } finally {
                            try {
                                server.stop(500, 500)
                            } finally {
                                store.close()
                            }
                        }
                    }
                }
            } catch (failure: Throwable) {
                server.stop(500, 500)
                throw failure
            }
        } catch (failure: Throwable) {
            store.close()
            throw failure
        }
    }

    private suspend fun openWithoutUpdateHistoryIndex(name: String) = FoundationDBDataStore.open(
        fdbClusterFilePath = "./fdb.cluster",
        directoryPath = listOf("maryk", "test", name, Random.nextInt().toString()),
        keepAllVersions = true, keepUpdateHistoryIndex = false, dataModelsById = historyBoundsModels,
    )

    @Test
    fun hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse() = runTest(timeout = 3.minutes) {
        cases.hardDeleteScanWindowRespectsKeyDirectionLimitAndReuse()
    }

    @Test
    fun contradictoryDeleteMarkerPreservesARecordedChange() = runTest(timeout = 3.minutes) {
        cases.contradictoryDeleteMarkerPreservesARecordedChange { store, key, version ->
            val foundation = store as FoundationDBDataStore
            val history = requireNotNull(foundation.getTableDirs(1u).updateHistoryPrefix)
            foundation.runTransaction { it.set(packKey(history, version.toReversedVersionBytes(), key), byteArrayOf(1)) }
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
