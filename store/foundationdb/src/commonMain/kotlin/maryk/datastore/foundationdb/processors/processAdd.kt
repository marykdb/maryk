package maryk.datastore.foundationdb.processors

import maryk.datastore.foundationdb.transactionReceiptFloorKey

import kotlinx.coroutines.currentCoroutineContext
import maryk.datastore.shared.RestoreCreationContext
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.KeyValue
import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.validateRecordIdentity
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.TypeValue
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.types.Key
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.IsAddResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.values.Values
import maryk.datastore.foundationdb.FoundationDBBulkMutationContext
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.requireStoredLatestVersion
import maryk.datastore.foundationdb.processors.helpers.setCreatedVersion
import maryk.datastore.foundationdb.processors.helpers.setIndexValue
import maryk.datastore.foundationdb.processors.helpers.setTypedValue
import maryk.datastore.foundationdb.processors.helpers.setUniqueIndexValue
import maryk.datastore.foundationdb.processors.helpers.setValue
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.foundationdb.processors.helpers.unwrapFdb
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import maryk.datastore.foundationdb.clusterlog.ClusterLogAddition
import maryk.core.properties.types.Bytes
import kotlin.uuid.Uuid
import maryk.datastore.foundationdb.model.modelUpdateHistoryLifetimePrefix

private const val ADD_UNIQUE_READ_WINDOW_SIZE = 16

private class AddUniqueCheck(val reference: ByteArray, val qualifier: ByteArray)

internal suspend fun <DM : IsRootDataModel> FoundationDBDataStore.processAdd(
    tableDirs: IsTableDirectories,
    dataModel: DM,
    key: Key<DM>,
    version: HLC,
    objectToAdd: Values<DM>,
    isDeleted: Boolean = false,
    ignoreIfVersionNotNewer: Boolean = false,
): IsAddResponseStatus<DM> = try {
    val keyBytes = key.bytes
    val dataModelId = getDataModelId(dataModel)
    objectToAdd.validate()
    dataModel.validateRecordIdentity(key, objectToAdd)

    var updateToEmit: Update<DM>? = null
    val initialState = currentCoroutineContext()[FoundationDBBulkMutationContext]
        ?.takeIf { it.owner === this }
        ?.initialAdds?.remove(dataModelId to Bytes(keyBytes))

    runRequestTransaction(dataModelId) { tr ->
        updateToEmit = null
        val packedKey = packKey(tableDirs.keysPrefix, keyBytes)
        val tombstoneKey = packKey(tableDirs.replicationTombstonePrefix, keyBytes)

        val existingRead = if (initialState == null) tr.get(packedKey) else null
        val receiptFloor = if (initialState == null && !ignoreIfVersionNotNewer) {
            tr.get(transactionReceiptFloorKey(tableDirs.modelPrefix, keyBytes))
        } else null
        var tombstoneRead: FdbFuture<ByteArray?>? = null
        var primaryReads = emptyList<FdbFuture<List<KeyValue>>>()
        val existing: ByteArray?
        val tombstoneVersion: ULong?
        val acknowledged: ULong
        try {
            tombstoneRead = if (initialState == null) tr.get(tombstoneKey) else null
            existing = if (initialState != null) initialState.existing else requireNotNull(existingRead).await()
            if (initialState == null && existing == null) {
                primaryReads = readPrimaryRecordRows(tr, tableDirs, keyBytes)
            }
            tombstoneVersion = if (initialState != null) initialState.tombstoneVersion
                else requireNotNull(tombstoneRead).await()?.readReplicationTombstoneVersion()
            acknowledged = receiptFloor?.await()?.readReplicationTombstoneVersion() ?: 0uL
            checkRecordDirectory(keyBytes, existing != null, {
                initialState?.hasPrimaryRows ?: primaryReads.any { it.await().isNotEmpty() }
            }) {
                return@runRequestTransaction ServerFail(it)
            }
        } finally {
            existingRead?.cancel()
            tombstoneRead?.cancel()
            receiptFloor?.cancel()
            primaryReads.forEach { it.cancel() }
        }
        if (ignoreIfVersionNotNewer) {
            val currentVersion = if (existing != null) {
                val creationVersion = existing.readHLCTimestampIfExact()
                    ?: throw StorageException("Invalid stored creation version for $key")
                tr.get(packKey(tableDirs.tablePrefix, keyBytes)).await().requireStoredLatestVersion(key, creationVersion)
            } else null
            val lastAppliedVersion = currentVersion ?: tombstoneVersion
            if (lastAppliedVersion != null && version.timestamp <= lastAppliedVersion) {
                return@runRequestTransaction AddSuccess(key, version.timestamp, emptyList())
            }
        }
        if (existing != null) {
            AlreadyExists(key)
        } else {
            val writeFloor = maxOf(tombstoneVersion ?: 0uL, acknowledged)
            val writeVersion = if (!ignoreIfVersionNotNewer && version.timestamp <= writeFloor) {
                HLC(writeFloor).increment()
            } else version
            requireSafeUpdateVersion(writeVersion.timestamp)
            val versionBytes = HLC.toStorageBytes(writeVersion)
            if (tombstoneVersion != null) {
                tr.recordHardDelete(tableDirs, tombstoneVersion, keyBytes, repair = true)
                tr.clear(tombstoneKey)
            }

            // Store first and last version markers
            setCreatedVersion(tr, tableDirs, keyBytes, versionBytes)
            if (keepAllVersions) {
                tr.set(packKey(tableDirs.modelPrefix, modelUpdateHistoryLifetimePrefix, keyBytes), Uuid.random().toByteArray())
            }
            tableDirs.updateHistoryPrefix?.let { prefix ->
                tr.set(packKey(prefix, writeVersion.timestamp.toReversedVersionBytes(), keyBytes), EMPTY_BYTEARRAY)
                if (ignoreIfVersionNotNewer) tr.set(packKey(tableDirs.modelPrefix, UpdateHistoryReplayRevisionKey.bytes), Uuid.random().toByteArray())
            }

            var uniqueChecks: MutableList<AddUniqueCheck>? = null
            var uniqueWrites: MutableList<ByteArray>? = null

            // Indexes
            if (!isDeleted) {
                dataModel.Meta.indexes?.forEach { indexDef ->
                    val indexRef = indexDef.referenceStorageByteArray.bytes
                    indexDef.toStorageByteArraysForIndex(objectToAdd, keyBytes.copyOf()).forEach { valueAndKeyBytes ->
                        setIndexValue(tr, tableDirs, indexRef, valueAndKeyBytes, versionBytes)
                    }
                }
            }

            // Values
            objectToAdd.writeToStorage { type, reference, definition, value ->
                when (type) {
                    ObjectDelete -> Unit
                    Value -> {
                        val storableDef = Value.castDefinition(definition)
                        val valueBytes =
                            storableDef.toStorageBytes(value, TypeIndicator.NoTypeIndicator.byte)

                        // Unique handling
                        if (!isDeleted && (definition is IsComparableDefinition<*, *>) && definition.unique) {
                            val candidates = mapUniqueValueByteCandidates(dataModelId, reference, valueBytes)
                            val uniqueRef = reference + candidates.first()
                            createUniqueIndexIfNotExists(dataModelId, tableDirs.uniquePrefix, reference, tr)
                            val pendingChecks = uniqueChecks ?: ArrayList<AddUniqueCheck>().also { uniqueChecks = it }
                            pendingChecks += AddUniqueCheck(reference, uniqueRef)
                            for (index in 1 until candidates.size) {
                                pendingChecks += AddUniqueCheck(reference, reference + candidates[index])
                            }
                            // Defer writing unique index until after checks to avoid read-your-writes conflicts
                            val pendingWrites = uniqueWrites ?: ArrayList<ByteArray>().also { uniqueWrites = it }
                            pendingWrites += uniqueRef
                        }

                        val encryptedValue = encryptValueIfSensitive(dataModelId, keyBytes, reference, valueBytes)
                        setValue(tr, tableDirs, keyBytes, reference, versionBytes, encryptedValue, initial = true)
                    }

                    ListSize,
                    SetSize,
                    MapSize -> {
                        val intSize = (value as Int).toVarBytes()
                        setValue(tr, tableDirs, keyBytes, reference, versionBytes, intSize, initial = true)
                    }

                    TypeValue -> {
                        setTypedValue(
                            value,
                            definition,
                            tr,
                            tableDirs,
                            key,
                            reference,
                            versionBytes,
                            initial = true,
                        )
                    }

                    Embed -> {
                        // Root marker for embedded value objects
                        val valueBytes = byteArrayOf(TypeIndicator.EmbedIndicator.byte, TRUE)
                        setValue(tr, tableDirs, keyBytes, reference, versionBytes, valueBytes, initial = true)
                    }
                }
            }

            if (isDeleted) {
                setValue(
                    tr,
                    tableDirs,
                    keyBytes,
                    byteArrayOf(SOFT_DELETE_INDICATOR),
                    versionBytes,
                    byteArrayOf(TRUE)
                )
            }

            // Read claims concurrently, but resolve conflicts in the same order as the properties.
            uniqueChecks?.let { checks ->
                for (offset in checks.indices step ADD_UNIQUE_READ_WINDOW_SIZE) {
                    val batch = checks.subList(offset, minOf(checks.size, offset + ADD_UNIQUE_READ_WINDOW_SIZE))
                    val reads = batch.map { tr.get(packKey(tableDirs.uniquePrefix, it.qualifier)) }
                    try {
                        for (index in reads.indices) {
                            val owner = reads[index].await()
                            if (owner?.size == VERSION_BYTE_SIZE + keyBytes.size) {
                                val existingKey = Key<DM>(owner.copyOfRange(VERSION_BYTE_SIZE, owner.size))
                                throw UniqueException(batch[index].reference, existingKey)
                            }
                        }
                    } finally {
                        reads.forEach { if (!it.isDone) it.cancel() }
                    }
                }
            }

            // After all checks pass, write unique index values
            uniqueWrites?.let { pendingWrites ->
                for (uniqueRef in pendingWrites) {
                    setUniqueIndexValue(tr, tableDirs, uniqueRef, versionBytes, keyBytes)
                }
            }

            persistDurableClockWatermark(tr, dataModelId, tableDirs, keyBytes, versionBytes)

            val finalValues = objectToAdd.change(emptyList())
            val firstVersion = currentCoroutineContext()[RestoreCreationContext]
                ?.firstVersion(dataModel, key, writeVersion.timestamp) ?: writeVersion.timestamp
            updateToEmit = Update.Addition(
                dataModel,
                key,
                writeVersion.timestamp,
                finalValues,
                isDeleted,
                firstVersion,
            )

            clusterUpdateLog?.append(
                tr = tr,
                modelId = dataModelId,
                update = ClusterLogAddition(Bytes(keyBytes), writeVersion.timestamp, finalValues, isDeleted, firstVersion),
                replayed = ignoreIfVersionNotNewer,
            )

            AddSuccess(key, writeVersion.timestamp, emptyList())
        }
    }.also {
        if (it is AddSuccess<DM>) {
            emitUpdate(updateToEmit)
        }
    }
} catch (e: ValidationUmbrellaException) {
    ValidationFail(e)
} catch (e: ValidationException) {
    ValidationFail(listOf(e))
} catch (ue: UniqueException) {
    var indexCounter = 0
    val ref = dataModel.getPropertyReferenceByStorageBytes(
        ue.reference.size,
        { ue.reference[indexCounter++] })

    ValidationFail(
        listOf(AlreadyExistsException(ref, ue.key))
    )
} catch (t: Throwable) {
    t.rethrowIfFatal()
    val cause = t.unwrapFdb()
    ServerFail(cause.toString(), cause)
}
