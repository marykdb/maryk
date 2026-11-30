package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.query.responses.UpdateResponse
import maryk.datastore.memory.records.DataStore
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.updates.FlowUpdateEmitter

internal typealias ProcessUpdateResponseStoreAction<DM> = StoreAction<DM, UpdateResponse<DM>, ProcessResponse<DM>>
internal typealias AnyProcessUpdateResponseStoreAction = ProcessUpdateResponseStoreAction<IsRootDataModel>

/**
 * Processes addition update within a store action.
 * The addition is stored in the data store if it does not exist yet.
 */
internal suspend fun <DM : IsRootDataModel> processAdditionUpdate(
    storeAction: StoreAction<DM, UpdateResponse<DM>, ProcessResponse<DM>>,
    dataStoreFetcher: (DM) -> DataStore<DM>,
    updateSharedFlow: FlowUpdateEmitter
) {
    val dataModel = storeAction.request.dataModel
    val dataStore = dataStoreFetcher(dataModel)
    val emitReplay = dataStore.onHistoryReplay(updateSharedFlow)

    val update = storeAction.request.update as AdditionUpdate<DM>

    if (update.firstVersion != update.version) {
        throw RequestException("Cannot process an AdditionUpdate with a version different than the first version. Use a query for changes to properly process changes into a data store")
    }

    val version = HLC(update.version)
    val result = if (dataStore.lastAppliedVersion(update.key.bytes)?.let { version <= it } == true) {
        AddSuccess(update.key, update.version, emptyList())
    } else {
        processAdd(
            dataStore = dataStore,
            dataModel = dataModel,
            key = update.key,
            version = version,
            objectToAdd = update.values,
            isDeleted = update.isDeleted,
            updateSharedFlow = emitReplay
        )
    }

    storeAction.response.complete(
        ProcessResponse(
            update.version,
            AddResponse(dataModel, listOf(result))
        )
    )
}
