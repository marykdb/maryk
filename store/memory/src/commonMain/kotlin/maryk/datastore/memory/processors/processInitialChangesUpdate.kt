package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.responses.AddOrChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.memory.IsStoreFetcher
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.normalizeReplicationChanges
import maryk.datastore.shared.replayInVersionOrder
import maryk.datastore.shared.fromReplicationChanges
import maryk.datastore.shared.updates.FlowUpdateEmitter

/**
 * Processes the initial changes to values into the data store
 */
internal suspend fun <DM : IsRootDataModel> processInitialChangesUpdate(
    storeAction: StoreAction<DM, UpdateResponse<DM>, ProcessResponse<DM>>,
    dataStoreFetcher: IsStoreFetcher<DM>,
    updateSharedFlow: FlowUpdateEmitter
) {
    val dataModel = storeAction.request.dataModel
    val dataStore = dataStoreFetcher.invoke(dataModel)
    val emitReplay = dataStore.onHistoryReplay(updateSharedFlow)

    val update = storeAction.request.update as InitialChangesUpdate<DM>

    val changeStatuses = update.replayInVersionOrder { key, versionedChange ->
        val changes = normalizeReplicationChanges(versionedChange.changes)
        val version = HLC(versionedChange.version)
        val lastAppliedVersion = dataStore.lastAppliedVersion(key.bytes)
        if (lastAppliedVersion != null && version <= lastAppliedVersion) {
            return@replayInVersionOrder if (changes.contains(ObjectCreate)) {
                AddSuccess(key, lastAppliedVersion.timestamp, emptyList())
            } else {
                ChangeSuccess(lastAppliedVersion.timestamp, emptyList())
            }
        }
        if (changes.contains(ObjectCreate)) {
            val addedValues = dataModel.fromReplicationChanges(null, changes)

            processAdd(
                dataStore,
                dataModel = dataModel,
                key = key,
                version = version,
                objectToAdd = addedValues,
                isDeleted = changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted ?: false,
                updateSharedFlow = emitReplay
            )
        } else {
            processChange(
                dataStore,
                dataModel,
                key,
                null,
                changes,
                version,
                emitReplay,
                advanceVersionOnNoOp = true,
            )
        }
    }

    storeAction.response.complete(
        ProcessResponse(
            update.version,
            AddOrChangeResponse(
                dataModel,
                changeStatuses
            )
        )
    )
}
