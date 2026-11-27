package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.models.validateRecordIdentity
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.types.Key
import maryk.core.query.changes.IsChange
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.IsAddResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.Values
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataRecordNode
import maryk.datastore.memory.records.DataRecordValue
import maryk.datastore.memory.records.DataStore
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.updates.FlowUpdateEmitter
import maryk.datastore.shared.updates.Update.Addition
import maryk.lib.extensions.compare.compareTo

internal suspend fun <DM : IsRootDataModel> processAdd(
    dataStore: DataStore<DM>,
    dataModel: DM,
    key: Key<DM>,
    version: HLC,
    objectToAdd: Values<DM>,
    updateSharedFlow: FlowUpdateEmitter,
    isDeleted: Boolean = false,
): IsAddResponseStatus<DM> = try {
    objectToAdd.validate()
    dataModel.validateRecordIdentity(key, objectToAdd)

    val index = dataStore.records.binarySearch { it.key compareTo key }

    if (index < 0) {
        val recordValues = ArrayList<DataRecordNode>()
        var uniquesToIndex: MutableList<DataRecordValue<Comparable<Any>>>? = null
        var toIndex: MutableList<Pair<ByteArray, ByteArray>>? = null
        val dataRecord = DataRecord(
            key = key,
            values = recordValues,
            dataModel = dataModel,
            firstVersion = version,
            lastVersion = version
        )

        // Find new index values to write
        if (!isDeleted) {
            dataModel.Meta.indexes?.forEach { indexDefinition ->
                val valueBytesList = indexDefinition.toStorageByteArraysForIndex(objectToAdd, key.bytes)
                if (valueBytesList.isEmpty()) return@forEach

                val indexEntries = toIndex ?: mutableListOf<Pair<ByteArray, ByteArray>>().also { toIndex = it }
                valueBytesList.forEach { valueBytes ->
                    indexEntries.add(indexDefinition.referenceStorageByteArray.bytes to valueBytes)
                }
            }
        }

        objectToAdd.writeToStorage { _, reference, definition, value ->
            val dataRecordValue = DataRecordValue(reference, canonicalStoredValue(definition, value), version)
            if (!isDeleted && (definition is IsComparableDefinition<*, *>) && definition.unique) {
                @Suppress("UNCHECKED_CAST")
                val comparableValue = dataRecordValue as DataRecordValue<Comparable<Any>>
                dataStore.validateUniqueNotExists(comparableValue, dataRecord, definition)
                when (uniquesToIndex) {
                    null -> uniquesToIndex = mutableListOf(comparableValue)
                    else -> uniquesToIndex.add(comparableValue)
                }
            }
            recordValues += dataRecordValue
        }

        if (isDeleted) {
            recordValues += DataRecordValue(objectSoftDeleteQualifier, true, version)
        }

        // Sort all nodes since some operations like map key values can be unsorted
        recordValues.sortWith { a: DataRecordNode, b: DataRecordNode ->
            a.reference compareTo b.reference
        }

        uniquesToIndex?.forEach { value ->
            dataStore.addToUniqueIndex(dataRecord, value.reference, value.value, version)
        }

        toIndex?.forEach { (indexName, value) ->
            dataStore.addToIndex(dataRecord, indexName, value, version)
        }

        dataStore.records.add((index * -1) - 1, dataRecord)
        dataStore.clearHardDeleteTombstone(key.bytes)
        dataStore.addToUpdateHistory(version, key.bytes)

        val changes = listOf<IsChange>()

        updateSharedFlow(
            Addition(dataModel, key, version.timestamp, objectToAdd.change(changes), isDeleted)
        )

        AddSuccess(key, version.timestamp, changes)
    } else {
        AlreadyExists(key)
    }
} catch (ve: ValidationUmbrellaException) {
    ValidationFail(ve)
} catch (ve: ValidationException) {
    ValidationFail(listOf(ve))
} catch (ue: UniqueException) {
    var index = 0
    val ref = dataModel.getPropertyReferenceByStorageBytes(
        ue.reference.size,
        { ue.reference[index++] }
    )

    ValidationFail(
        listOf(
            AlreadyExistsException(ref, ue.key)
        )
    )
} catch (e: Throwable) {
    e.rethrowIfFatal()
    ServerFail(e.toString(), e)
}
