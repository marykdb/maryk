package maryk.datastore.rocksdb.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.withTransaction
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.fromReplicationChanges
import maryk.datastore.shared.normalizeReplicationChanges
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.updates.Update

/** Processes a UpdateResponse with Change in a [storeAction] into a [RocksDBDataStore] */
internal suspend fun <DM : IsRootDataModel> RocksDBDataStore.processChangeUpdate(
    storeAction: StoreAction<DM, UpdateResponse<DM>, ProcessResponse<DM>>,
) {
    val dataModel = storeAction.request.dataModel

    val changeRequest = storeAction.request

    val update = storeAction.request.update as ChangeUpdate<DM>
    val changes = normalizeReplicationChanges(update.changes)

    val dbIndex = getDataModelId(changeRequest.dataModel)
    val columnFamilies = getColumnFamilies(dbIndex)

    if (changes.contains(ObjectCreate)) {
        val addedValues = dataModel.fromReplicationChanges(null, changes)

        val status = withTransaction { transaction ->
            var updateToEmit: Update<DM>? = null
            processAdd(
                dataModel = dataModel,
                transaction = transaction,
                columnFamilies = columnFamilies,
                dbIndex = dbIndex,
                key = update.key,
                version = HLC(update.version),
                objectToAdd = addedValues,
                isDeleted = (changes.lastOrNull { it is ObjectSoftDeleteChange } as? ObjectSoftDeleteChange)?.isDeleted ?: false,
                ignoreIfVersionNotNewer = true,
            ) {
                updateToEmit = it
            }.also {
                transaction.commit()

                emitUpdate(updateToEmit)
            }
        }

        storeAction.response.complete(
            ProcessResponse(update.version, AddResponse(dataModel, listOf(status)))
        )
    } else {
        val status = try {
            withTransaction { transaction ->
                var updateToEmit: Update<DM>? = null
                val response = processChange(
                    dataModel,
                    columnFamilies,
                    update.key,
                    null,
                    changes,
                    transaction,
                    dbIndex,
                    HLC(update.version),
                    ignoreIfVersionNotNewer = true,
                ) {
                    updateToEmit = it
                }
                transaction.commit()

                emitUpdate(updateToEmit)

                response
            }
        } catch (e: Throwable) {
            e.rethrowIfFatal()
            ServerFail(e.message ?: e.toString(), e)
        }

        storeAction.response.complete(
            ProcessResponse(update.version, ChangeResponse(dataModel, listOf(status)))
        )
    }
}
