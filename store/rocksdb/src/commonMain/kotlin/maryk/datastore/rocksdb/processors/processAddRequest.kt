package maryk.datastore.rocksdb.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.requests.AddRequest
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.statuses.IsAddResponseStatus
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.MutationClockWatermark
import maryk.datastore.rocksdb.withTransaction
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.updates.Update

internal typealias AddStoreAction<DM> = StoreAction<DM, AddRequest<DM>, AddResponse<DM>>
internal typealias AnyAddStoreAction = AddStoreAction<IsRootDataModel>

/** Processes an AddRequest in a [storeAction] into a [RocksDBDataStore] */
internal suspend fun <DM : IsRootDataModel> RocksDBDataStore.processAddRequest(
    version: HLC,
    storeAction: StoreAction<DM, AddRequest<DM>, AddResponse<DM>>,
    watermark: MutationClockWatermark? = null,
) {
    val addRequest = storeAction.request
    val statuses = ArrayList<IsAddResponseStatus<DM>>(addRequest.objects.size.coerceAtLeast(4))

    if (addRequest.objects.isNotEmpty()) {
        val dbIndex = getDataModelId(addRequest.dataModel)
        val columnFamilies = getColumnFamilies(dbIndex)

        withTransaction { transaction ->
            // The write actor serializes this action. Ordinary batch members commit before the
            // next member starts, so database reads see all record rows relevant to admission.
            val recordAccessor = if (transaction.atomicOwner) transaction else readAccessor
            for ((index, objectToAdd) in addRequest.objects.withIndex()) {
                val key = addRequest.keysForObjects?.getOrNull(index)
                    ?: addRequest.dataModel.key(objectToAdd)

                var updateToEmit: Update<DM>? = null

                statuses += processAdd(
                    addRequest.dataModel,
                    transaction,
                    columnFamilies,
                    dbIndex,
                    key,
                    version,
                    objectToAdd,
                    recordAccessor = recordAccessor,
                ) { update ->
                    updateToEmit = update
                }

                transaction.commit(watermark)
                emitUpdate(updateToEmit)
            }
        }
    }

    watermark?.persistIfNeeded()
    storeAction.response.complete(
        AddResponse(
            storeAction.request.dataModel,
            statuses
        )
    )
}
