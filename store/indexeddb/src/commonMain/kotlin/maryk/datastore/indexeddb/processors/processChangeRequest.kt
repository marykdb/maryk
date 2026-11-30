package maryk.datastore.indexeddb.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexDelete
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsChangeResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.Values
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbRecordMeta
import maryk.datastore.indexeddb.IndexedDbTransactionMode
import maryk.datastore.indexeddb.IndexedDbWriteOperation
import maryk.datastore.indexeddb.createTableRowKey
import maryk.datastore.indexeddb.decodeStorageRowsToValues
import maryk.datastore.indexeddb.decodeRecordMeta
import maryk.datastore.indexeddb.encodeChangeJournalPayload
import maryk.datastore.indexeddb.encodeStorageValue
import maryk.datastore.indexeddb.tableQualifierFromRowKey
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.diffIndexValues
import maryk.datastore.shared.captureNestedKeyParts
import maryk.datastore.shared.indexesToReconcile
import maryk.datastore.shared.updates.Update
import kotlin.uuid.Uuid

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.processChangeRequest(
    version: HLC,
    storeAction: ChangeStoreAction<DM>,
    ignoreIfVersionNotNewer: Boolean = false,
) {
    val request = storeAction.request
    val modelId = getDataModelId(request.dataModel)
    val keyStoreName = "k:$modelId"
    val tableStoreName = "t:$modelId"
    val indexStoreName = "i:$modelId"
    val uniqueStoreName = "u:$modelId"
    val changeStoreName = "c:$modelId"
    val updateHistoryStoreName = "uh:$modelId"
    val historicTableStoreName = "ht:$modelId"
    val historicIndexStoreName = "hi:$modelId"
    val historicUniqueStoreName = "hu:$modelId"
    val historicIndexCleanupStoreName = "hik:$modelId"
    val historicUniqueCleanupStoreName = "huk:$modelId"
    val statuses = ArrayList<IsChangeResponseStatus<DM>>(request.objects.size.coerceAtLeast(4))
    val writeStoreNames = modelWriteStoreNames(
        keyStoreName = keyStoreName,
        tableStoreName = tableStoreName,
        indexStoreName = indexStoreName,
        uniqueStoreName = uniqueStoreName,
        changeStoreName = changeStoreName,
        updateHistoryStoreName = updateHistoryStoreName,
        historicTableStoreName = historicTableStoreName,
        historicIndexStoreName = historicIndexStoreName,
        historicUniqueStoreName = historicUniqueStoreName,
        historicIndexCleanupStoreName = historicIndexCleanupStoreName,
        historicUniqueCleanupStoreName = historicUniqueCleanupStoreName,
    )

    for (objectChange in request.objects) {
        try {
            byteStore.transaction(writeStoreNames, IndexedDbTransactionMode.READWRITE) { byteStore ->
                val keyBytes = objectChange.key.bytes
                val tombstoneVersion = if (ignoreIfVersionNotNewer) {
                    byteStore.get("hd:$modelId", keyBytes)?.readTombstoneVersion()
                } else null
                val currentSnapshot = byteStore.get(keyStoreName, keyBytes)
                val currentMeta = currentSnapshot?.let(::decodeRecordMeta)
                checkRecordDirectory(keyBytes, currentMeta != null, { hasPrimaryRecordRows(byteStore, modelId, keyBytes) }) {
                    statuses += ServerFail(it)
                    return@transaction
                }
                if (currentMeta == null) {
                    statuses += when {
                        tombstoneVersion != null && version.timestamp <= tombstoneVersion -> ChangeSuccess(tombstoneVersion, emptyList())
                        else -> DoesNotExist(objectChange.key)
                    }
                    return@transaction
                }

                if (ignoreIfVersionNotNewer && version.timestamp <= currentMeta.lastVersion) {
                    statuses += ChangeSuccess(currentMeta.lastVersion, emptyList())
                    return@transaction
                }

                val expectedVersion = objectChange.lastVersion
                if (expectedVersion != null && currentMeta.lastVersion != expectedVersion) {
                    statuses += ValidationFail(
                        listOf(
                            InvalidValueException(
                                null,
                                "Version of object was different than given: $expectedVersion < ${currentMeta.lastVersion}"
                            )
                        )
                    )
                    return@transaction
                }

                // Older soft-delete snapshots may omit payload rows when history is disabled.
                val encodedCurrentRows = currentSnapshot.takeIf { it.size > 17 && !currentMeta.isDeleted }
                    ?.let { decodeCurrentSnapshot(it).second }
                val currentValues = encodedCurrentRows?.let { rows ->
                    decodeStorageRowsToValues(request.dataModel, rows.map { (qualifier, value) ->
                        qualifier to sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, value)
                    }, null)
                } ?: readCurrentValuesDecrypted(byteStore, request.dataModel, tableStoreName, keyBytes, null)
                    ?: run {
                        statuses += DoesNotExist(objectChange.key)
                        return@transaction
                    }

                val persistedMaxima = mutableMapOf<Bytes, Comparable<Any>>()
                for (change in objectChange.changes.filterIsInstance<IncMapChange>()) {
                    for (valueChange in change.valueChanges) {
                        readIncrementingMapMaximum(byteStore, modelId, keyBytes, valueChange.reference)?.let {
                            persistedMaxima[Bytes(valueChange.reference.toStorageByteArray())] = it
                        }
                    }
                }
                val materializedChanges = materializeChanges(objectChange.changes, currentValues, persistedMaxima, ignoreIfVersionNotNewer)
                val checkExceptions = evaluateChecks(materializedChanges.appliedChanges, currentValues, ignoreIfVersionNotNewer)
                if (checkExceptions.isNotEmpty()) {
                    statuses += ValidationFail(checkExceptions)
                    return@transaction
                }

                val changedValues = applyMaterializedChanges(currentValues, materializedChanges.appliedChanges, ignoreIfVersionNotNewer)
                val validateNestedKey = request.dataModel.Meta.keyDefinition.captureNestedKeyParts { currentValues }
                validateNestedKey?.invoke(changedValues)?.let { throw it }
                val softDeleteChange = objectChange.changes
                    .filterIsInstance<ObjectSoftDeleteChange>()
                    .lastOrNull()
                val targetIsDeleted = softDeleteChange?.isDeleted ?: currentMeta.isDeleted
                if (!targetIsDeleted) {
                    changedValues.validate()
                }
                val watermarkWrites = prepareIncrementingMapWatermarks(byteStore, modelId, keyBytes,
                    materializedChanges.incrementingMapMaxima, version.timestamp.takeIf { keepAllVersions }, originalMaxima = collectIncrementingMapMaxima(currentValues))

                if (!watermarkWrites.advanced && targetIsDeleted == currentMeta.isDeleted && haveSameStorageValues(changedValues, currentValues)) {
                    if (ignoreIfVersionNotNewer) {
                        val operations = mutableListOf<IndexedDbWriteOperation>()
                        val currentRows = encodedCurrentRows ?: scanTableRows(tableStoreName, keyBytes).map { (rowKey, rowValue) ->
                            tableQualifierFromRowKey(rowKey, keyBytes) to rowValue
                        }
                        val meta = IndexedDbRecordMeta(currentMeta.firstVersion, version.timestamp, targetIsDeleted)
                        operations.put(
                            keyStoreName,
                            keyBytes,
                            encodeCurrentSnapshot(meta, currentRows),
                        )
                        val changePayload = if (keepAllVersions) {
                            operations.addHistoricSnapshot(historicTableStoreName, keyBytes, version.timestamp, meta, currentRows)
                            operations.addChangeLog(request.dataModel, modelId, sensitiveFields, changeStoreName,
                                keyBytes, version.timestamp, emptyList(), retainWatermark = true)
                        } else null
                        if (keepUpdateHistoryIndex && changePayload != null) {
                            operations.put(updateHistoryStoreName, createUpdateHistoryRowKey(version.timestamp, keyBytes), changePayload)
                            if (ignoreIfVersionNotNewer) operations.put("meta", updateHistoryReplayRevisionKey(modelId), Uuid.random().toByteArray())
                        }
                        val update = Update.Change(request.dataModel, objectChange.key, version.timestamp, emptyList())
                        val journalPayload = encodeChangeJournalPayload(
                            request.dataModel,
                            modelId,
                            sensitiveFields,
                            keyBytes,
                            version.timestamp,
                            changePayload = changePayload,
                            changes = update.changes,
                        )
                        commitIndexedDbUpdate(operations, update, journalPayload)
                    }
                    statuses += ChangeSuccess(
                        version = if (ignoreIfVersionNotNewer) version.timestamp else currentMeta.lastVersion,
                        changes = materializedChanges.generatedChanges.ifEmpty { null }
                    )
                    return@transaction
                }

                val indexes = request.dataModel.Meta.indexes.orEmpty().indexesToReconcile(
                    objectChange.changes,
                    objectChange.changes.filterIsInstance<Change>().flatMap { change -> change.referenceValuePairs.map { it.reference } },
                    currentMeta.isDeleted || targetIsDeleted,
                )
                // Each affected index is encoded once per state. Unrelated root
                // scalar changes leave its current and historical entries intact.
                val indexValues = indexes.map { index ->
                    val oldValues = if (currentMeta.isDeleted) emptyList()
                        else index.toStorageByteArraysForIndex(currentValues, keyBytes)
                    val newValues = if (targetIsDeleted) emptyList()
                        else index.toStorageByteArraysForIndex(changedValues, keyBytes)
                    Triple(index, oldValues, newValues)
                }
                val oldIndexRows = indexValues.flatMap { (index, values, _) ->
                    values.map { createIndexRowKey(index.referenceStorageByteArray.bytes, it) }
                }
                val newIndexRows = indexValues.flatMap { (index, _, values) ->
                    values.map { createIndexRowKey(index.referenceStorageByteArray.bytes, it) }
                }
                val storagePlan = createStoragePlan(request.dataModel, modelId, keyBytes, changedValues, sensitiveFields,
                    precomputedIndexRows = newIndexRows)
                if (!targetIsDeleted) {
                    validateUniqueRows(request.dataModel, keyBytes, uniqueStoreName, storagePlan.uniqueRows)
                }

                val oldTableRows = encodedCurrentRows?.map { (qualifier, value) -> createTableRowKey(keyBytes, qualifier) to value }
                    ?: scanTableRows(tableStoreName, keyBytes)
                val oldUniqueRows = collectCurrentUniqueRows(
                    request.dataModel,
                    modelId,
                    tableStoreName,
                    uniqueStoreName,
                    keyBytes,
                    byteStore,
                    oldTableRows,
                )
                val indexChanges = buildList {
                    indexValues.forEach { (index, oldValues, newValues) ->
                        (val removed, val added) = diffIndexValues(oldValues, newValues)
                        if (removed.size == 1 && added.size == 1) {
                            add(IndexUpdate(index.referenceStorageByteArray, Bytes(added.first()), Bytes(removed.first())))
                        } else {
                            removed.forEach { oldValue ->
                                add(IndexDelete(index.referenceStorageByteArray, Bytes(oldValue)))
                            }
                            added.forEach { newValue ->
                                add(IndexUpdate(index.referenceStorageByteArray, Bytes(newValue), null))
                            }
                        }
                    }
                }
                val operations = watermarkWrites.operations.toMutableList()
                val activeIndexRows = if (targetIsDeleted) emptyList() else storagePlan.indexRows
                (val removedIndexRows = removed, val addedIndexRows = added) = diffIndexValues(if (currentMeta.isDeleted) emptyList() else oldIndexRows, activeIndexRows)
                removedIndexRows.forEach { operations.delete(indexStoreName, it) }
                addedIndexRows.forEach { operations.put(indexStoreName, it, keyBytes) }

                val activeUniqueRows = if (targetIsDeleted) emptyList() else storagePlan.uniqueRows
                val newUniqueKeys = activeUniqueRows.map { Bytes(it.uniqueKey) }.toSet()
                val oldOwnedUniqueKeys = oldUniqueRows.flatMap { it.existingKeys }.map(::Bytes).toSet()
                for (row in oldUniqueRows) {
                    for (candidateKey in row.existingKeys) {
                        if (Bytes(candidateKey) !in newUniqueKeys) operations.delete(uniqueStoreName, candidateKey)
                    }
                }
                activeUniqueRows.filter { Bytes(it.uniqueKey) !in oldOwnedUniqueKeys }
                    .forEach { operations.put(uniqueStoreName, it.uniqueKey, keyBytes) }

                val oldTableValues = oldTableRows.associate { (key, value) -> Bytes(key) to value }
                val newTableValues = storagePlan.tableRows.associate { (key, value) -> Bytes(key) to value }
                oldTableRows.filter { (key, _) -> Bytes(key) !in newTableValues }
                    .forEach { (key, _) -> operations.delete(tableStoreName, key) }
                storagePlan.tableRows.filter { (key, value) -> oldTableValues[Bytes(key)]?.contentEquals(value) != true }
                    .forEach { (key, value) -> operations.put(tableStoreName, key, value) }
                operations.put(
                    keyStoreName,
                    keyBytes,
                    encodeCurrentSnapshot(
                        IndexedDbRecordMeta(currentMeta.firstVersion, version.timestamp, targetIsDeleted),
                        storagePlan.tableRows.map { (rowKey, rowValue) -> tableQualifierFromRowKey(rowKey, keyBytes) to rowValue },
                    )
                )
                if (keepAllVersions) {
                    operations.addHistoricSnapshot(
                        historicTableStoreName,
                        keyBytes,
                        version.timestamp,
                        IndexedDbRecordMeta(currentMeta.firstVersion, version.timestamp, targetIsDeleted),
                        storagePlan.tableRows.map { (rowKey, rowValue) -> tableQualifierFromRowKey(rowKey, keyBytes) to rowValue },
                    )
                    operations.addHistoricIndexRows(historicIndexStoreName, historicIndexCleanupStoreName, keyBytes, oldIndexRows, version.timestamp, active = false)
                    operations.addHistoricIndexRows(historicIndexStoreName, historicIndexCleanupStoreName, keyBytes, storagePlan.indexRows, version.timestamp, active = true)
                    operations.addHistoricUniqueRows(historicUniqueStoreName, historicUniqueCleanupStoreName, oldUniqueRows, version.timestamp, active = false)
                    operations.addHistoricUniqueRows(historicUniqueStoreName, historicUniqueCleanupStoreName, activeUniqueRows, version.timestamp, active = true)
                }
                val appliedChanges = materializedChanges.appliedChanges.filterNot { it is Check }
                // A normal batch can change the same record more than once at its request revision.
                // The stored revision includes every change, while each journal row is delivered separately.
                val previousChanges = if (currentMeta.lastVersion == version.timestamp) {
                    byteStore.get(changeStoreName, createChangeLogRowKey(keyBytes, version.timestamp))?.let { stored ->
                        val plain = sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, keyBytes, version.timestamp, stored)
                        decodeStoredVersionedChange(request.dataModel, plain, keyBytes, version.timestamp).changes.single().changes
                    }.orEmpty()
                } else emptyList()
                val changePayload = operations.addChangeLog(
                    dataModel = request.dataModel,
                    modelId = modelId,
                    sensitiveFields = sensitiveFields,
                    changeStoreName = changeStoreName,
                    keyBytes = keyBytes,
                    version = version.timestamp,
                    changes = previousChanges + appliedChanges,
                )
                if (keepUpdateHistoryIndex && changePayload != null) {
                    operations.put(updateHistoryStoreName, createUpdateHistoryRowKey(version.timestamp, keyBytes), changePayload)
                    if (ignoreIfVersionNotNewer) operations.put("meta", updateHistoryReplayRevisionKey(modelId), Uuid.random().toByteArray())
                }

                val update = Update.Change(
                    request.dataModel,
                    objectChange.key,
                    version.timestamp,
                    appliedChanges + indexChanges.takeUnless { it.isEmpty() }?.let { listOf(IndexChange(it)) }.orEmpty(),
                )
                val journalPayload = encodeChangeJournalPayload(
                    request.dataModel,
                    modelId,
                    sensitiveFields,
                    keyBytes,
                    version.timestamp,
                    changePayload = if (previousChanges.isEmpty()) changePayload else encodeChangeLogPayload(
                        request.dataModel, modelId, sensitiveFields, keyBytes, version.timestamp, appliedChanges,
                    ),
                    update.changes,
                )
                commitIndexedDbUpdate(operations, update, journalPayload)
                statuses += ChangeSuccess(
                    version = version.timestamp,
                    changes = materializedChanges.generatedChanges.ifEmpty { null }
                )
            }
        } catch (e: ValidationUmbrellaException) {
            statuses += ValidationFail(e)
        } catch (e: ValidationException) {
            statuses += ValidationFail(listOf(e))
        } catch (e: UniqueException) {
            statuses += ValidationFail(listOf(createAlreadyExistsException(request.dataModel, e)))
        } catch (e: RequestException) {
            statuses += ServerFail(e.message ?: "Could not apply change request", e)
        } catch (e: IllegalStateException) {
            statuses += ServerFail(e.message ?: "Could not apply change request", e)
        }
    }

    storeAction.response.complete(
        ChangeResponse(
            dataModel = request.dataModel,
            statuses = statuses
        )
    )
}

/** Compare ordinary encoded cells before encryption, retaining raw floating-point identities. */
private fun <DM : IsRootDataModel> haveSameStorageValues(left: Values<DM>, right: Values<DM>): Boolean {
    fun rows(values: Values<DM>) = buildMap {
        values.writeToStorage { type, qualifier, definition, value ->
            if (type != ObjectDelete) {
                put(Bytes(qualifier), Bytes(encodeStorageValue(type, definition, value)))
            }
        }
    }
    return rows(left) == rows(right)
}
