package maryk.datastore.indexeddb

import kotlin.test.Test

class IndexedDbCrossContextTest {
    @Test
    fun versionsAreGlobal() = twoInstancesAllocateStrictlyIncreasingVersions()

    @Test
    fun flowsObserveOtherContexts() = flowObservesDurableCrossContextAddChangeDeleteOnce()

    @Test
    fun orderedFlowsObserveIndexChanges() = orderedFlowReplaysCrossContextIndexChange()

    @Test
    fun failedBroadcastHintsPreserveCommitAndDelivery() = failedBroadcastHintsPreserveCommitAndPeerDelivery()

    @Test
    fun pollingWorksWithoutBroadcastChannel() = pollingDeliversWithoutBroadcastChannel()

    @Test
    fun unknownModelJournalEntryDoesNotStopPolling() = unknownModelJournalEntriesDoNotStopPolling()

    @Test
    fun localCommitDrainsPendingExternalCommit() = localCommitCannotSkipPendingExternalCommit()

    @Test
    fun checkOnlyChangeSucceeds() = checkOnlyChangeRemainsSuccessful()

    @Test
    fun reopenUsesJournalFloor() = reopenStartsAtPersistedJournalFloor()

    @Test
    fun retentionGapRequiresFreshSnapshot() = retentionGapFailsListenerExplicitly()

    @Test
    fun interruptedLocalJournalPublicationRequiresFreshSnapshot() =
        interruptedJournalPublicationRequiresFreshSnapshot(local = true)

    @Test
    fun interruptedPeerJournalPublicationRequiresFreshSnapshot() =
        interruptedJournalPublicationRequiresFreshSnapshot(local = false)

    @Test
    fun lockModesCoordinate() = webLockAndFallbackLeaseShareOneFence()
}
