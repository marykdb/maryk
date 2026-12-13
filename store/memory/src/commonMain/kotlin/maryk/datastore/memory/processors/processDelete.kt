package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsDeleteResponseStatus
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.datastore.memory.processors.changers.setValueAtIndex
import maryk.datastore.memory.records.DataStore
import maryk.datastore.shared.updates.FlowUpdateEmitter
import maryk.datastore.shared.updates.Update.Deletion
import maryk.lib.extensions.compare.compareTo

/**
 * Processed the deletion of the value at [key]/[version] from the in memory data store
 */
internal suspend fun <DM : IsRootDataModel> processDelete(
    dataStore: DataStore<DM>,
    dataModel: DM,
    key: Key<DM>,
    version: HLC,
    hardDelete: Boolean,
    updateSharedFlow: FlowUpdateEmitter,
    lastVersion: ULong? = null,
) : IsDeleteResponseStatus<DM> {
    val index = dataStore.records.binarySearch { it.key compareTo key }

    return when {
        index > -1 -> {
            val objectToDelete = dataStore.records[index]
            if (lastVersion != null && objectToDelete.lastVersion.timestamp != lastVersion) {
                return ValidationFail<DM>(
                    VersionMismatch(lastVersion, objectToDelete.lastVersion.timestamp),
                    "Expected version $lastVersion, found ${objectToDelete.lastVersion.timestamp}",
                )
            }
            // Resolve model-defined indexes before releasing any ownership.
            val indexEntries = dataModel.Meta.indexes?.map { indexable ->
                indexable.referenceStorageByteArray.bytes to indexable.toStorageByteArraysForIndex(objectToDelete, key.bytes)
            }
            dataStore.removeFromUniqueIndices(
                objectToDelete,
                version,
                hardDelete = hardDelete && !dataStore.keepAllVersions
            )

            // Delete indexed values
            indexEntries?.forEach { (indexRef, oldValues) ->
                oldValues.forEach { oldValue ->
                    if (hardDelete && !dataStore.keepAllVersions) {
                        dataStore.deleteHardFromIndex(indexRef, oldValue, objectToDelete)
                    } else {
                        dataStore.removeFromIndex(
                            objectToDelete,
                            indexRef,
                            version,
                            oldValue
                        )
                    }
                } // ignore if no values existed
            }

            if (hardDelete) {
                dataStore.recordHardDelete(key.bytes, version)
                if (dataStore.keepAllVersions) {
                    dataStore.archive(
                        DataStore.HardDeletedRecord(
                            record = objectToDelete,
                            deletedAtVersion = version
                        )
                    )
                }
                dataStore.records.removeAt(index)
            } else {
                val oldRecord = dataStore.records[index]
                val newValues = oldRecord.values.toMutableList()

                val valueIndex = oldRecord.values.binarySearch {
                    it.reference compareTo objectSoftDeleteQualifier
                }
                setValueAtIndex(
                    newValues,
                    valueIndex,
                    objectSoftDeleteQualifier,
                    true,
                    version,
                    dataStore.keepAllVersions,
                    // Every successful delete acknowledges its own revision, even if already hidden.
                    recordSameValue = dataStore.keepAllVersions,
                )
                newValues.forEach { it.commit() }

                val newRecord = oldRecord.copy(
                    values = newValues,
                    lastVersion = if (version > oldRecord.lastVersion) version else oldRecord.lastVersion
                )
                dataStore.records[index] = newRecord
            }

            dataStore.addToUpdateHistory(version, key.bytes, hardDelete)

            updateSharedFlow(
                Deletion(dataModel, key, version.timestamp, hardDelete)
            )
            DeleteSuccess(version.timestamp)
        }
        else -> DoesNotExist(key)
    }
}
