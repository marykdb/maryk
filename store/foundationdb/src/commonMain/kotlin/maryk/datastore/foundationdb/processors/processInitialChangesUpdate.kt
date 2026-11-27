package maryk.datastore.foundationdb.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.responses.AddOrChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.fromReplicationChanges
import maryk.datastore.shared.normalizeReplicationChanges
import maryk.datastore.shared.replayInVersionOrder

/** Processes an InitialChanges UpdateResponse into FoundationDB */
internal suspend fun <DM : IsRootDataModel> FoundationDBDataStore.processInitialChangesUpdate(
    storeAction: StoreAction<DM, UpdateResponse<DM>, ProcessResponse<DM>>,
) {
    val dataModel = storeAction.request.dataModel
    val update = storeAction.request.update as InitialChangesUpdate<DM>

    val tableDirs = getTableDirs(getDataModelId(dataModel))

    val changeStatuses = update.replayInVersionOrder { key, versionedChange ->
        val changes = normalizeReplicationChanges(versionedChange.changes)
        if (changes.contains(ObjectCreate)) {
            val addedValues = dataModel.fromReplicationChanges(null, changes)

            processAdd(
                tableDirs = tableDirs,
                dataModel = dataModel,
                key = key,
                version = HLC(versionedChange.version),
                objectToAdd = addedValues,
                isDeleted = changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted ?: false,
                ignoreIfVersionNotNewer = true,
            )
        } else {
            processChange(
                dataModel = dataModel,
                key = key,
                lastVersion = null,
                changes = changes,
                version = HLC(versionedChange.version),
                tableDirs = tableDirs,
                ignoreIfVersionNotNewer = true,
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
