package maryk.datastore.rocksdb.processors

import maryk.datastore.rocksdb.writeRecordHistory

import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.core.properties.definitions.validateValueWithRef
import maryk.core.properties.definitions.validateValueType
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.exceptions.TypeException
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.emptyValues
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.TypeValue
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.ValueWriter
import maryk.core.processors.datastore.writeIncMapAdditionsToStorage
import maryk.core.processors.datastore.writeListToStorage
import maryk.core.processors.datastore.writeMapToStorage
import maryk.core.processors.datastore.writeSetToStorage
import maryk.core.processors.datastore.writeToStorage
import maryk.core.processors.datastore.writeTypedValueToStorage
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsChangeableValueDefinition
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.canonicalStoredMember
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.exceptions.AlreadySetException
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.properties.exceptions.createValidationUmbrellaException
import maryk.core.properties.references.TypedPropertyReference
import maryk.core.properties.references.CanContainListItemReference
import maryk.core.properties.references.CanContainSetItemReference
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.ListAnyItemReference
import maryk.core.properties.references.ListItemReference
import maryk.core.properties.references.ListReference
import maryk.core.properties.references.MapAnyValueReference
import maryk.core.properties.references.MapKeyReference
import maryk.core.properties.references.MapReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.SetReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.properties.references.TypedValueReference
import maryk.core.properties.references.toListIndex
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexDelete
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.IsIndexUpdate
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.SetChange
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.IsChangeResponseStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.core.values.Values
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.Transaction
import maryk.datastore.rocksdb.processors.helpers.createCountUpdater
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.datastore.rocksdb.processors.helpers.deleteByReference
import maryk.datastore.rocksdb.processors.helpers.deleteCurrentUniqueIndexEntryForKeyByScan
import maryk.datastore.rocksdb.processors.helpers.deleteIndexValue
import maryk.datastore.rocksdb.processors.helpers.deleteUniqueIndexValue
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.getCurrentIncMapKey
import maryk.datastore.rocksdb.processors.helpers.getCurrentValues
import maryk.datastore.rocksdb.processors.helpers.getLastVersion
import maryk.datastore.rocksdb.processors.helpers.getList
import maryk.datastore.rocksdb.processors.helpers.getValue
import maryk.datastore.rocksdb.processors.helpers.hasActiveStoredType
import maryk.datastore.rocksdb.processors.helpers.setIndexValue
import maryk.datastore.rocksdb.processors.helpers.setLatestVersion
import maryk.datastore.rocksdb.processors.helpers.setTypedValue
import maryk.datastore.rocksdb.processors.helpers.setUniqueIndexValue
import maryk.datastore.rocksdb.processors.helpers.setValue
import maryk.datastore.rocksdb.processors.helpers.unsetNonChangedValues
import maryk.datastore.rocksdb.processors.helpers.readReplicationTombstoneVersion
import maryk.datastore.rocksdb.processors.helpers.readCreationVersion
import maryk.datastore.shared.checkRecordDirectory
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.areSameStoredScalarValues
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.readStoredCount
import maryk.datastore.shared.findStoredFinalParent
import maryk.datastore.shared.requireWritableValueReference
import maryk.datastore.shared.requireStoredReferenceParents
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.normalizeReplicationChanges
import maryk.datastore.shared.diffIndexValues
import maryk.datastore.shared.captureNestedKeyParts
import maryk.datastore.shared.indexesToReconcile
import maryk.datastore.shared.CurrentUniqueClaim
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.helpers.convertToValue
import maryk.datastore.shared.readValue
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.UpdateHistoryReplayRevisionKey
import maryk.lib.bytes.combineToByteArray
import maryk.core.extensions.bytes.invert
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions
import kotlin.uuid.Uuid

internal fun <DM : IsRootDataModel> RocksDBDataStore.processChange(
    dataModel: DM,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    lastVersion: ULong?,
    changes: List<IsChange>,
    transaction: Transaction,
    dbIndex: UInt,
    version: HLC,
    ignoreIfVersionNotNewer: Boolean = false,
    updateHandler: ((Update<DM>) -> Unit)? = null,
): IsChangeResponseStatus<DM> {
    val keyBytes = key.bytes
    val normalizedChanges = if (ignoreIfVersionNotNewer) normalizeReplicationChanges(changes) else changes
    val tombstoneVersion = if (ignoreIfVersionNotNewer) {
        transaction.getForUpdate(
            defaultReadOptions,
            columnFamilies.replicationTombstones,
            keyBytes,
        )?.readReplicationTombstoneVersion()
    } else null
    val creationVersion = readCreationVersion(transaction, columnFamilies, defaultReadOptions, keyBytes)
    checkRecordDirectory(keyBytes, creationVersion != null, { hasPrimaryRecordRows(transaction, columnFamilies, keyBytes) }) {
        return ServerFail(it)
    }
    if (creationVersion == null) {
        return when {
            tombstoneVersion != null && version.timestamp <= tombstoneVersion -> ChangeSuccess(tombstoneVersion, emptyList())
            else -> DoesNotExist(key)
        }
    }

    val latestVersionFromStore = try {
        getLastVersion(transaction, columnFamilies, defaultReadOptions, key, creationVersion)
    } catch (failure: StorageException) {
        return ServerFail(failure.message ?: "Could not read latest version for $key", failure)
    }
    if (ignoreIfVersionNotNewer && version.timestamp <= latestVersionFromStore) {
        return ChangeSuccess(latestVersionFromStore, emptyList())
    }
    if (lastVersion != null && latestVersionFromStore != lastVersion) {
        return ValidationFail(
            VersionMismatch(lastVersion, latestVersionFromStore),
            "Expected version $lastVersion, found $latestVersionFromStore",
        )
    }
    return applyChanges(
        dataModel,
        dbIndex,
        transaction,
        columnFamilies,
        key,
        normalizedChanges,
        version,
        latestVersionFromStore,
        ignoreIfVersionNotNewer,
        updateHandler,
    )
}


/**
 * Apply [changes] to a specific [transaction] and record them as [version]
 */
private fun <DM : IsRootDataModel> RocksDBDataStore.applyChanges(
    dataModel: DM,
    dbIndex: UInt,
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    changes: List<IsChange>,
    version: HLC,
    persistedVersion: ULong,
    advanceVersionOnNoop: Boolean,
    updateHandler: ((Update<DM>) -> Unit)? = null,
): IsChangeResponseStatus<DM> {
    val keyBytes = key.bytes
    var savePointSet = false
    fun rollbackToChangeSavePoint() {
        if (savePointSet) {
            transaction.rollbackToSavePoint()
            savePointSet = false
        }
    }

    try {
        var validationExceptions: MutableList<ValidationException>? = null

        fun addValidationFail(ve: ValidationException) {
            if (validationExceptions == null) {
                validationExceptions = mutableListOf()
            }
            validationExceptions.add(ve)
        }

        var isChanged = false
        val setChanged = { didChange: Boolean -> if (didChange) isChanged = true }

        val outChanges = mutableListOf<IsChange>()

        val versionBytes = HLC.toStorageBytes(version)
        val requestedChangedReferences = collectRequestedChangedReferences(changes)
        val validateNestedKey = dataModel.Meta.keyDefinition.captureNestedKeyParts {
            DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions).apply { moveToKey(keyBytes, transaction) }
        }
        val currentIsDeleted = transaction.getValue(
            columnFamilies,
            defaultReadOptions,
            null,
            keyBytes + SOFT_DELETE_INDICATOR
        ) { bytes, offset, length -> length == 1 && decodeStoredSoftDeleteFlag(bytes[offset]) } == true
        val targetIsDeleted = changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted ?: currentIsDeleted
        val indexesToMaintain = dataModel.Meta.indexes?.indexesToReconcile(changes, requestedChangedReferences, currentIsDeleted)?.takeIf { it.isNotEmpty() }
        val initialIndexValues = mutableMapOf<IsIndexable, List<ByteArray>>()
        indexesToMaintain?.let { indexes ->
            val storeGetter = DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions)
            storeGetter.moveToKey(keyBytes, transaction)
            indexes.forEach { index ->
                initialIndexValues[index] = try {
                    index.toStorageByteArraysForIndex(storeGetter, keyBytes.copyOf())
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    if (!error.isSkippableDataError()) {
                        throw error
                    }
                    collectCurrentIndexEntriesForKey(
                        transaction = transaction,
                        columnFamilies = columnFamilies,
                        readOptions = defaultReadOptions,
                        indexReference = index.referenceStorageByteArray.bytes,
                        key = keyBytes
                    )
                }
            }
        }

        transaction.setSavePoint()
        savePointSet = true

        val uniqueReferencesToReconcile = if (changes.any { it is ObjectSoftDeleteChange }) null else
            requestedChangedReferences.map { it.toStorageByteArray() }
        val initialUniqueClaims = (if (currentIsDeleted || targetIsDeleted) emptyList() else captureCurrentUniqueClaims(dataModel, transaction, columnFamilies, keyBytes, uniqueReferencesToReconcile)).toMutableList()
        val rememberUniqueClaim = { reference: ByteArray, candidates: List<ByteArray> ->
            initialUniqueClaims += CurrentUniqueClaim(reference.copyOf(), candidates.map { it.copyOf() })
        }
        fun hasActiveType(reference: AnyPropertyReference) =
            transaction.hasActiveStoredType(columnFamilies, defaultReadOptions, keyBytes, reference, null)
        fun requireActiveType(reference: AnyPropertyReference) {
            if (!hasActiveType(reference)) throw RequestException("Property '${reference.completeName}' belongs to an inactive type. Set the multi type parent first.")
        }

        fun hasStoredValue(reference: AnyPropertyReference) = transaction.getValue(columnFamilies, defaultReadOptions, null,
            reference.toStorageByteArray(keyBytes)) { bytes, offset, length ->
            hasStoredValuePayload(reference.comparablePropertyDefinition, bytes, offset, length)
        } == true

        fun requireParents(reference: AnyPropertyReference, allowMissingMapParent: Boolean = false) = requireStoredReferenceParents(reference,
            allowMissingMapParent = allowMissingMapParent,
            hasValue = ::hasStoredValue,
            readCount = { parent -> transaction.getValue(columnFamilies, defaultReadOptions, null,
                parent.toStorageByteArray(keyBytes)) { bytes, offset, length -> readStoredCount(bytes, offset, length) } },
        )

        fun trackChange(reference: AnyPropertyReference): (Boolean) -> Unit {
            val parent = findStoredFinalParent(reference, ::hasStoredValue)
            return { didChange ->
                if (didChange) {
                    if (parent != null) throw AlreadySetException(parent)
                    isChanged = true
                }
            }
        }

        for (change in changes) {
            try {
                when (change) {
                    is ObjectSoftDeleteChange -> {
                        val softDeleteQualifier = keyBytes + SOFT_DELETE_INDICATOR
                        val wasDeleted = transaction.getValue(columnFamilies, defaultReadOptions, null, softDeleteQualifier) { b, o, l ->
                            if (l == 1) decodeStoredSoftDeleteFlag(b[o]) else false
                        } == true

                        if (wasDeleted == change.isDeleted) {
                            continue
                        }

                        setLatestVersion(transaction, columnFamilies, key, versionBytes)
                        transaction.put(
                            columnFamilies.table,
                            softDeleteQualifier,
                            versionBytes + if (change.isDeleted) TRUE else FALSE
                        )

                        if (columnFamilies is HistoricTableColumnFamilies) {
                            val historicReference = combineToByteArray(keyBytes, SOFT_DELETE_INDICATOR, versionBytes)
                            historicReference.invert(historicReference.size - versionBytes.size)
                            transaction.put(
                                columnFamilies.historic.table,
                                historicReference,
                                byteArrayOf(if (change.isDeleted) TRUE else FALSE)
                            )
                        }

                        if (change.isDeleted) {
                            for (reference in getUniqueIndices(dbIndex, columnFamilies.unique, transaction)) {
                                deleteCurrentUniqueIndexEntryForKeyByScan(transaction, columnFamilies,
                                    defaultReadOptions, reference, keyBytes, versionBytes)
                            }
                        }

                        if (!change.isDeleted) {
                            dataModel.Meta.indexes?.forEach { indexable ->
                                val indexReference = indexable.referenceStorageByteArray.bytes
                                initialIndexValues[indexable].orEmpty().forEach { valueAndKeyBytes ->
                                    setIndexValue(
                                        transaction,
                                        columnFamilies,
                                        indexReference,
                                        valueAndKeyBytes,
                                        versionBytes,
                                    )
                                }
                            }
                        }

                        setChanged(true)
                    }
                    is Check -> {
                        val completeValues = if (change.referenceValuePairs.any { it.reference.comparablePropertyDefinition !is IsSimpleValueDefinition<*, *> }) {
                            transaction.getIterator(defaultReadOptions, columnFamilies.table).use { iterator ->
                                dataModel.readTransactionIntoValuesWithMetaData(
                                    iterator, this, persistedVersion, columnFamilies, key, null, null,
                                    stagedVersion = version.timestamp.takeIf { isChanged },
                                ) { _, _, reader -> reader() }?.values
                            }
                        } else null
                        for ((reference, expected) in change.referenceValuePairs) {
                            val actual = if (!hasActiveType(reference)) null else if (reference.comparablePropertyDefinition !is IsSimpleValueDefinition<*, *>) {
                                completeValues?.get(reference)
                            } else transaction.getValue(columnFamilies, defaultReadOptions, null, reference.toStorageByteArray(keyBytes)) { bytes, offset, length ->
                                if (reference is SimpleTypedValueReference<*, *, *>) {
                                    bytes.convertToValue(reference, offset, length)
                                } else {
                                    var readIndex = offset
                                    readValue(reference.comparablePropertyDefinition, { bytes[readIndex++] }) { offset + length - readIndex }
                                }
                            }
                            if (actual != expected) addValidationFail(InvalidValueException(reference, expected.toString()))
                        }
                    }
                    is Change -> {
                        for (pair in change.referenceValuePairs) {
                            @Suppress("UNCHECKED_CAST")
                            val reference = pair.reference as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>
                            reference.comparablePropertyDefinition.validateValueType(pair.value) { reference }
                            val setChanged = trackChange(reference)
                            if (pair.value == null && !hasActiveType(reference)) continue
                            if (pair.value != null) requireActiveType(reference)
                            requireWritableValueReference(reference, pair.value, ::hasStoredValue)
                            if (pair.value != null) {
                                val canInitializeMap = pair.value is Map<*, *> || pair.value is List<*> ||
                                    pair.value is Set<*> || pair.value is Values<*> || pair.value is TypedValue<*, *> ||
                                    (advanceVersionOnNoop && reference is MapValueReference<*, *, *> && reference.parentReference is IncMapReference<*, *, *>)
                                requireParents(reference, canInitializeMap)
                            }
                            when (val value = pair.value) {
                                null -> {
                                    val referenceAsBytes = reference.toStorageByteArray()
                                    try {
                                        if (reference is TypedValueReference<*, *, *>) {
                                            throw RequestException("Type Reference not allowed for deletes. Use the multi type parent.")
                                        }

                                        if ((reference.comparablePropertyDefinition as? IsComparableDefinition<*, *>)?.unique == true) {
                                            deleteCurrentUniqueIndexEntryForKey(
                                                dataModel = dataModel,
                                                dbIndex = dbIndex,
                                                transaction = transaction,
                                                columnFamilies = columnFamilies,
                                                readOptions = defaultReadOptions,
                                                reference = referenceAsBytes,
                                                key = keyBytes,
                                                versionBytes = versionBytes
                                            )
                                        }

                                        deleteByReference(transaction, columnFamilies, defaultReadOptions, key, reference, referenceAsBytes, versionBytes) { _, previousValue ->
                                            @Suppress("UNCHECKED_CAST")
                                            val propertyReference = reference as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
                                            propertyReference.propertyDefinition.validateValueWithRef(
                                                previousValue = previousValue,
                                                newValue = null,
                                                refGetter = { propertyReference }
                                            )

                                            // Extra validations based on reference type
                                            when (reference) {
                                                is MapKeyReference<*, *, *> -> throw RequestException("Not allowed to delete Map key, delete value instead")
                                                is MapAnyValueReference<*, *, *> -> throw RequestException("Not allowed to delete Map with any key reference, delete by map reference instead")
                                                is ListAnyItemReference<*, *> -> throw RequestException("Not allowed to delete List with any item reference, delete by list reference instead")
                                                else -> {}
                                            }
                                        }.also(setChanged)
                                    } catch (e: ValidationException) {
                                        addValidationFail(e)
                                    }
                                }
                                is Map<*, *> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val mapDefinition = reference.propertyDefinition as? IsMapDefinition<Any, Any, IsPropertyContext>
                                        ?: throw TypeException("Expected a Reference to IsMapDefinition for Map change")

                                    @Suppress("UNCHECKED_CAST")
                                    val mapReference = reference as IsPropertyReference<Map<Any, Any>, IsPropertyDefinition<Map<Any, Any>>, *>

                                    val referenceAsBytes = reference.toStorageByteArray()
                                    val currentValues = getCurrentValues(transaction, columnFamilies, key, referenceAsBytes)
                                    val hadPrevValue = hasCurrentComplexValue(currentValues, keyBytes, reference)

                                    @Suppress("UNCHECKED_CAST")
                                    mapDefinition.validateValueWithRef(
                                        if (hadPrevValue) mapOf<Any, Any>() else null,
                                        value as Map<Any, Any>
                                    ) { mapReference }

                                    val qualifiersToKeep = mutableListOf<ByteArray>()

                                    var didWrite = false
                                    val valueWriter = createValueWriter(
                                        dbIndex,
                                        transaction,
                                        columnFamilies,
                                        key,
                                        versionBytes,
                                        qualifiersToKeep,
                                        doesCurrentNotContainExactQualifierAndValue(keyBytes, currentValues),
                                        onWrite = { didWrite = true },
                                        skipCurrentUniqueOwnership = targetIsDeleted,
                                        onUniqueClaim = rememberUniqueClaim,
                                    )

                                    if (!hadPrevValue) checkParentReference(reference, transaction, columnFamilies, key, versionBytes)

                                    writeMapToStorage(
                                        reference.calculateStorageByteLength(),
                                        reference::writeStorageBytes,
                                        valueWriter,
                                        mapDefinition,
                                        value
                                    )

                                    // Delete unneeded old values
                                    val didDelete = unsetNonChangedValues(transaction, columnFamilies, key, currentValues, qualifiersToKeep, versionBytes)
                                    setChanged(didWrite || didDelete)
                                }
                                is List<*> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val listDefinition = reference.propertyDefinition as? IsListDefinition<Any, IsPropertyContext>
                                        ?: throw TypeException("Expected a Reference to IsListDefinition for List change")

                                    val referenceAsBytes = reference.toStorageByteArray()
                                    val currentValues = getCurrentValues(transaction, columnFamilies, key, referenceAsBytes)
                                    val hadPrevValue = hasCurrentComplexValue(currentValues, keyBytes, reference)

                                    @Suppress("UNCHECKED_CAST")
                                    listDefinition.validateValueWithRef(
                                        if (hadPrevValue) listOf<Any>() else null,
                                        value as List<Any>
                                    ) { reference as IsPropertyReference<List<Any>, IsPropertyDefinition<List<Any>>, *> }

                                    val qualifiersToKeep = mutableListOf<ByteArray>()

                                    var didWrite = false
                                    val valueWriter = createValueWriter(
                                        dbIndex,
                                        transaction,
                                        columnFamilies,
                                        key,
                                        versionBytes,
                                        qualifiersToKeep,
                                        doesCurrentNotContainExactQualifierAndValue(keyBytes, currentValues),
                                        onWrite = { didWrite = true },
                                        skipCurrentUniqueOwnership = targetIsDeleted,
                                        onUniqueClaim = rememberUniqueClaim,
                                    )

                                    if (!hadPrevValue) checkParentReference(reference, transaction, columnFamilies, key, versionBytes)

                                    writeListToStorage(
                                        reference.calculateStorageByteLength(),
                                        reference::writeStorageBytes,
                                        valueWriter,
                                        reference.propertyDefinition,
                                        value
                                    )

                                    // Delete unneeded old values
                                    val didDelete = unsetNonChangedValues(transaction, columnFamilies, key, currentValues, qualifiersToKeep, versionBytes)
                                    setChanged(didWrite || didDelete)
                                }
                                is Set<*> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val setDefinition = reference.propertyDefinition as? IsSetDefinition<Any, IsPropertyContext>
                                        ?: throw TypeException("Expected a Reference to IsSetDefinition for Set change")

                                    val referenceAsBytes = reference.toStorageByteArray()
                                    val currentValues = getCurrentValues(transaction, columnFamilies, key, referenceAsBytes)
                                    val hadPrevValue = hasCurrentComplexValue(currentValues, keyBytes, reference)

                                    @Suppress("UNCHECKED_CAST")
                                    setDefinition.validateValueWithRef(
                                        if (hadPrevValue) setOf<Any>() else null,
                                        value as Set<Any>
                                    ) { reference as IsPropertyReference<Set<Any>, IsPropertyDefinition<Set<Any>>, *> }

                                    val qualifiersToKeep = mutableListOf<ByteArray>()

                                    var didWrite = false
                                    val valueWriter = createValueWriter(
                                        dbIndex,
                                        transaction,
                                        columnFamilies,
                                        key,
                                        versionBytes,
                                        qualifiersToKeep,
                                        doesCurrentNotContainExactQualifierAndValue(keyBytes, currentValues),
                                        onWrite = { didWrite = true },
                                        skipCurrentUniqueOwnership = targetIsDeleted,
                                        onUniqueClaim = rememberUniqueClaim,
                                    )

                                    if (!hadPrevValue) checkParentReference(reference, transaction, columnFamilies, key, versionBytes)

                                    writeSetToStorage(
                                        reference.calculateStorageByteLength(),
                                        reference::writeStorageBytes,
                                        valueWriter,
                                        reference.propertyDefinition,
                                        value
                                    )

                                    // Delete unneeded old values
                                    val didDelete = unsetNonChangedValues(transaction, columnFamilies, key, currentValues, qualifiersToKeep, versionBytes)
                                    setChanged(didWrite || didDelete)
                                }
                                is TypedValue<*, *> -> {
                                    if (reference.propertyDefinition !is IsMultiTypeDefinition<*, *, *>) {
                                        throw TypeException("Expected a Reference to IsMultiTypeDefinition for TypedValue change")
                                    }
                                    @Suppress("UNCHECKED_CAST")
                                    val multiTypeDefinition =
                                        reference.propertyDefinition as IsMultiTypeDefinition<MultiTypeEnum<Any>, Any, IsPropertyContext>
                                    @Suppress("UNCHECKED_CAST")
                                    val multiTypeReference = reference as IsPropertyReference<TypedValue<MultiTypeEnum<Any>, Any>, IsPropertyDefinition<TypedValue<MultiTypeEnum<Any>, Any>>, *>

                                    val previous = transaction.getValue(columnFamilies, defaultReadOptions, null, reference.toStorageByteArray(keyBytes)) { bytes, offset, length ->
                                        if (!hasStoredValuePayload(reference.comparablePropertyDefinition, bytes, offset, length)) null else {
                                            var readIndex = offset
                                            when (val marker = readValue(reference.comparablePropertyDefinition, { bytes[readIndex++] }) { offset + length - readIndex }) {
                                                is TypedValue<*, *> -> marker
                                                is MultiTypeEnum<*> -> marker.invoke(Unit)
                                                else -> null
                                            }
                                        }
                                    }
                                    @Suppress("UNCHECKED_CAST")
                                    multiTypeDefinition.validateValueWithRef(
                                        previous as TypedValue<MultiTypeEnum<Any>, Any>?,
                                        value as TypedValue<MultiTypeEnum<Any>, Any>
                                    ) { multiTypeReference }
                                    val current = getCurrentValues(transaction, columnFamilies, key, reference.toStorageByteArray())
                                    val hadPrevValue = hasCurrentComplexValue(current, keyBytes, reference)
                                    val keep = mutableListOf<ByteArray>()
                                    var didWrite = false
                                    val valueWriter = createValueWriter(
                                        dbIndex, transaction, columnFamilies, key, versionBytes, keep,
                                        doesCurrentNotContainExactQualifierAndValue(keyBytes, current),
                                        onWrite = { didWrite = true },
                                        skipCurrentUniqueOwnership = targetIsDeleted,
                                        onUniqueClaim = rememberUniqueClaim,
                                    )

                                    if (!hadPrevValue) checkParentReference(reference, transaction, columnFamilies, key, versionBytes)

                                    writeTypedValueToStorage(
                                        reference.calculateStorageByteLength(),
                                        reference::writeStorageBytes,
                                        valueWriter,
                                        reference.propertyDefinition,
                                        value
                                    )
                                    val didDelete = unsetNonChangedValues(transaction, columnFamilies, key, current, keep, versionBytes)
                                    setChanged(didWrite || didDelete)
                                }
                                is Values<*> -> {
                                    // Process any reference containing values
                                    if (reference.propertyDefinition !is IsEmbeddedValuesDefinition<*, *>) {
                                        throw TypeException("Expected a Reference to IsEmbeddedValuesDefinition for Values change")
                                    }

                                    @Suppress("UNCHECKED_CAST")
                                    val valuesDefinition = reference.propertyDefinition as IsEmbeddedValuesDefinition<IsValuesDataModel, IsPropertyContext>
                                    @Suppress("UNCHECKED_CAST")
                                    val valuesReference = reference as IsPropertyReference<Values<IsValuesDataModel>, IsPropertyDefinition<Values<IsValuesDataModel>>, *>

                                    val referenceAsBytes = reference.toStorageByteArray()
                                    val currentValues = getCurrentValues(transaction, columnFamilies, key, referenceAsBytes)
                                    val hadPrevValue = hasCurrentComplexValue(currentValues, keyBytes, reference)

                                    @Suppress("UNCHECKED_CAST")
                                    valuesDefinition.validateValueWithRef(
                                        if (hadPrevValue) valuesDefinition.dataModel.emptyValues() else null,
                                        value as Values<IsValuesDataModel>
                                    ) { valuesReference }

                                    val qualifiersToKeep = mutableListOf<ByteArray>()
                                    var didWrite = false
                                    val valueWriter = createValueWriter(
                                        dbIndex,
                                        transaction,
                                        columnFamilies,
                                        key,
                                        versionBytes,
                                        qualifiersToKeep,
                                        doesCurrentNotContainExactQualifierAndValue(keyBytes, currentValues),
                                        onWrite = { didWrite = true },
                                        skipCurrentUniqueOwnership = targetIsDeleted,
                                        onUniqueClaim = rememberUniqueClaim,
                                    )

                                    // Write complex values existence indicator
                                    valueWriter(
                                        Embed,
                                        referenceAsBytes,
                                        valuesDefinition,
                                        Unit
                                    )

                                    if (!hadPrevValue) checkParentReference(reference, transaction, columnFamilies, key, versionBytes)

                                    value.writeToStorage(
                                        reference.calculateStorageByteLength(),
                                        reference::writeStorageBytes,
                                        valueWriter
                                    )

                                    // Delete unneeded old values
                                    val didDelete = unsetNonChangedValues(transaction, columnFamilies, key, currentValues, qualifiersToKeep, versionBytes)
                                    setChanged(didWrite || didDelete)
                                }
                                else -> {
                                    try {
                                        val referenceAsBytes = reference.toStorageByteArray()
                                        val keyAndReference = keyBytes + referenceAsBytes

                                        val previousValue = transaction.getValue(columnFamilies, defaultReadOptions, null, keyAndReference) { b, o, l ->
                                            var readIndex = o
                                            readValue(reference.comparablePropertyDefinition, { b[readIndex++] }) {
                                                o + l - readIndex
                                            }
                                        }

                                        if (areSameStoredScalarValues(reference.comparablePropertyDefinition, value, previousValue)) {
                                            // Skip if value is the same
                                            continue
                                        }

                                        if (previousValue == null) {
                                            // Check if parent exists before trying to change
                                            if (reference is IsPropertyReferenceWithParent<*, *, *, *> && reference !is ListItemReference<*, *> && reference.parentReference != null &&
                                                !(advanceVersionOnNoop && reference is MapValueReference<*, *, *> && reference.parentReference is IncMapReference<*, *, *>)) {
                                                transaction.getValue(columnFamilies, defaultReadOptions, null, keyBytes + reference.parentReference!!.toStorageByteArray()) { b, o, l ->
                                                    // Check if parent was deleted
                                                    if (hasStoredValuePayload(reference.parentReference!!.comparablePropertyDefinition, b, o, l)) true else null
                                                } ?: throw RequestException("Property '${reference.completeName}' can only be changed if parent value exists. Set the parent value with this value.")
                                            }

                                            // Extra validations based on reference type
                                            checkParentReference(reference, transaction, columnFamilies, key, versionBytes,
                                                allowMissingParent = advanceVersionOnNoop && reference is MapValueReference<*, *, *> && reference.parentReference is IncMapReference<*, *, *>)
                                        }

                                        reference.propertyDefinition.validateValueWithRef(
                                            previousValue = previousValue,
                                            newValue = value,
                                            refGetter = { reference }
                                        )

                                        val valueWriter = createValueWriter(
                                            dbIndex,
                                            transaction,
                                            columnFamilies,
                                            key,
                                            versionBytes,
                                            skipCurrentUniqueOwnership = targetIsDeleted,
                                            onUniqueClaim = rememberUniqueClaim,
                                        )

                                        valueWriter(Value, referenceAsBytes, reference.comparablePropertyDefinition, value)
                                        setChanged(true)
                                    } catch (e: ValidationException) {
                                        addValidationFail(e)
                                    }
                                }
                            }
                        }
                    }
                    is ListChange -> {
                        for (listChange in change.listValueChanges) {
                            val setChanged = trackChange(listChange.reference)
                            requireActiveType(listChange.reference)
                            requireParents(listChange.reference)
                            @Suppress("UNCHECKED_CAST")
                            val originalList = getList(transaction, columnFamilies, defaultReadOptions, key, listChange.reference as TypedPropertyReference<List<Any>>)
                            val list = originalList.toMutableList()
                            val originalCount = list.size
                            listChange.removeFrom(list)
                            listChange.addValuesAtIndex?.let {
                                for ((index, value) in it) {
                                    list.add(index.toListIndex(), value)
                                }
                            }
                            listChange.addValuesToEnd?.let {
                                for (value in it) {
                                    list.add(value)
                                }
                            }

                            if (list == originalList) {
                                continue
                            }

                            try {
                                @Suppress("UNCHECKED_CAST")
                                val listReference = listChange.reference as TypedPropertyReference<List<Any>>

                                @Suppress("UNCHECKED_CAST")
                                val listDefinition = listReference.comparablePropertyDefinition as IsListDefinition<Any, IsPropertyContext>
                                // getList returns an empty list for both absent and explicitly empty values.
                                val hadList = transaction.getValue(columnFamilies, defaultReadOptions, null,
                                    listReference.toStorageByteArray(keyBytes)) { bytes, offset, length -> readStoredCount(bytes, offset, length) } != null
                                val previousList = originalList.takeIf { hadList }
                                listDefinition.validateValueWithRef(previousList, list) { listReference }

                                if (!hadList && listReference is MapValueReference<*, *, *>) {
                                    @Suppress("UNCHECKED_CAST")
                                    checkParentReference(listReference as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>,
                                        transaction, columnFamilies, key, versionBytes)
                                }
                                val referenceAsBytes = listReference.toStorageByteArray()
                                val currentValues = getCurrentValues(
                                    transaction,
                                    columnFamilies,
                                    key,
                                    referenceAsBytes,
                                )
                                if (
                                    (listDefinition.valueDefinition as? IsComparableDefinition<*, *>)?.unique == true
                                ) {
                                    for (index in 0 until originalCount) {
                                        if (list.getOrNull(index) == originalList[index]) continue
                                        val itemReference = listDefinition
                                            .itemRef(index.toUInt(), listReference as CanContainListItemReference<*, *, *>)
                                            .toStorageByteArray()
                                        deleteCurrentUniqueIndexEntryForKey(
                                            dataModel = dataModel,
                                            dbIndex = dbIndex,
                                            transaction = transaction,
                                            columnFamilies = columnFamilies,
                                            readOptions = defaultReadOptions,
                                            reference = itemReference,
                                            key = keyBytes,
                                            versionBytes = versionBytes,
                                        )
                                    }
                                }

                                val qualifiersToKeep = mutableListOf<ByteArray>()
                                var didWrite = false
                                val valueWriter = createValueWriter(
                                    dbIndex = dbIndex,
                                    transaction = transaction,
                                    columnFamilies = columnFamilies,
                                    key = key,
                                    versionBytes = versionBytes,
                                    qualifiersToKeep = qualifiersToKeep,
                                    shouldWrite = doesCurrentNotContainExactQualifierAndValue(keyBytes, currentValues),
                                    onWrite = { didWrite = true },
                                    skipCurrentUniqueOwnership = targetIsDeleted,
                                    onUniqueClaim = rememberUniqueClaim,
                                )
                                writeListToStorage(
                                    listReference.calculateStorageByteLength(),
                                    listReference::writeStorageBytes,
                                    valueWriter,
                                    listReference.propertyDefinition,
                                    list,
                                )
                                val didDelete = unsetNonChangedValues(
                                    transaction,
                                    columnFamilies,
                                    key,
                                    currentValues,
                                    qualifiersToKeep,
                                    versionBytes,
                                )
                                setChanged(didWrite || didDelete)
                            } catch (e: ValidationException) {
                                addValidationFail(e)
                            }
                        }
                    }
                    is SetChange -> {
                        @Suppress("UNCHECKED_CAST")
                        for (setChange in change.setValueChanges) {
                            val setChanged = trackChange(setChange.reference)
                            requireActiveType(setChange.reference)
                            requireParents(setChange.reference)
                            val setReference = setChange.reference as TypedPropertyReference<Set<Any>>
                            val setDefinition = setReference.comparablePropertyDefinition as IsSetDefinition<Any, IsPropertyContext>
                            val hadSet = transaction.getValue(columnFamilies, defaultReadOptions, null,
                                setReference.toStorageByteArray(keyBytes)) { bytes, offset, length -> readStoredCount(bytes, offset, length) } != null
                            val finalSetPresent = setDefinition.final && hadSet
                            var countChange = 0
                            setChange.addValues?.let {
                                createValidationUmbrellaException({ setReference }) { addException ->
                                    for (value in it) {
                                        val setItemRef = setDefinition.itemRef(value, setReference as CanContainSetItemReference<*, *, *>)
                                        try {
                                            setDefinition.valueDefinition.validateValueWithRef(null, value) { setItemRef as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>? }

                                            val keyAndReference = setItemRef.toStorageByteArray(keyBytes)

                                            // Check if previous value exists and raise count change if it does not
                                            val existed = transaction.getValue(columnFamilies, defaultReadOptions, null, keyAndReference) { b, o, l ->
                                                // Check if parent was deleted
                                                if (l == 0 || b[o] == TypeIndicator.DeletedIndicator.byte) null else true
                                            } != null
                                            if (existed) continue
                                            if (finalSetPresent) throw AlreadySetException(setReference)
                                            countChange++

                                            @Suppress("UNCHECKED_CAST")
                                            createValueWriter(
                                                dbIndex = dbIndex,
                                                transaction = transaction,
                                                columnFamilies = columnFamilies,
                                                key = key,
                                                versionBytes = versionBytes,
                                                skipCurrentUniqueOwnership = targetIsDeleted,
                                                onUniqueClaim = rememberUniqueClaim,
                                            )(
                                                Value,
                                                setItemRef.toStorageByteArray(),
                                                setItemRef.propertyDefinition,
                                                setDefinition.canonicalStoredMember(value),
                                            )
                                            setChanged(true)
                                        } catch (e: ValidationException) {
                                            addException(e)
                                        }
                                    }
                                }
                            }

                            if (countChange != 0 && !hadSet && setReference is MapValueReference<*, *, *>) {
                                @Suppress("UNCHECKED_CAST")
                                checkParentReference(setReference as IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>,
                                    transaction, columnFamilies, key, versionBytes)
                            }
                            if (countChange != 0) createCountUpdater(
                                transaction,
                                columnFamilies,
                                defaultReadOptions,
                                key,
                                setChange.reference,
                                versionBytes,
                                countChange
                            ) {
                                setDefinition.validateSize(it) { setReference }
                            }
                        }
                    }
                    is IncMapChange -> {
                        @Suppress("UNCHECKED_CAST")
                        for (valueChange in change.valueChanges) {
                            val setChanged = trackChange(valueChange.reference)
                            requireActiveType(valueChange.reference)
                            requireParents(valueChange.reference)
                            val incMapReference = valueChange.reference as IncMapReference<Comparable<Any>, Any, IsPropertyContext>
                            val incMapDefinition = incMapReference.propertyDefinition

                            valueChange.addValues?.let { addValues ->
                                if (addValues.isEmpty()) return@let
                                if (incMapDefinition.final && transaction.getValue(columnFamilies, defaultReadOptions, null,
                                        incMapReference.toStorageByteArray(keyBytes)) { bytes, offset, length -> readStoredCount(bytes, offset, length) } != null) {
                                    throw AlreadySetException(incMapReference)
                                }
                                createValidationUmbrellaException({ incMapReference }) { addException ->
                                    for ((index, value) in addValues.withIndex()) {
                                        try {
                                            incMapDefinition.valueDefinition.validateValueWithRef(null, value) { incMapDefinition.addIndexRef(index, incMapReference) }
                                        } catch (e: ValidationException) {
                                            addException(e)
                                        }
                                    }
                                }

                                val currentIncMapKey = getCurrentIncMapKey(
                                    transaction,
                                    columnFamilies,
                                    defaultReadOptions,
                                    key,
                                    incMapReference
                                )
                                val valueWriter = createValueWriter(
                                    dbIndex, transaction, columnFamilies, key, versionBytes, skipCurrentUniqueOwnership = targetIsDeleted, onUniqueClaim = rememberUniqueClaim
                                )

                                val addedKeys = writeIncMapAdditionsToStorage(
                                    currentIncMapKey,
                                    valueWriter,
                                    incMapDefinition.definition,
                                    addValues
                                )

                                // Add increment keys to out changes so requester knows at what key values where added to
                                if (addedKeys.isNotEmpty()) {
                                    setChanged(true)
                                    val addition = outChanges.find { it is IncMapAddition } as IncMapAddition?
                                        ?: IncMapAddition(additions = mutableListOf()).also { outChanges.add(it) }
                                    (addition.additions as MutableList<IncMapKeyAdditions<*, *>>).add(
                                        IncMapKeyAdditions(incMapReference, addedKeys, valueChange.addValues)
                                    )
                                }

                                createCountUpdater(
                                    transaction,
                                    columnFamilies,
                                    defaultReadOptions,
                                    key,
                                    valueChange.reference,
                                    versionBytes,
                                    addValues.size
                                ) {
                                    incMapDefinition.validateSize(it) { incMapReference }
                                }
                            }
                        }
                    }
                    else -> {
                        rollbackToChangeSavePoint()
                        return ServerFail("Unsupported operation $change")
                    }
                }
            } catch (e: ValidationUmbrellaException) {
                for (it in e.exceptions) {
                    addValidationFail(it)
                }
            } catch (e: ValidationException) {
                addValidationFail(e)
            } catch (ue: UniqueException) {
                var index = 0
                val ref = dataModel.getPropertyReferenceByStorageBytes(
                    ue.reference.size,
                    { ue.reference[index++] }
                )

                addValidationFail(
                    AlreadyExistsException(ref, ue.key)
                )
            }
        }

        if (isChanged && validationExceptions == null && validateNestedKey != null) {
            val getter = DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions).apply { moveToKey(keyBytes, transaction) }
            validateNestedKey(getter)?.let(::addValidationFail)
        }

        // Return fail if any validationExceptions were caught
        validationExceptions?.let {
            // Undo snapshot because of validation exceptions
            rollbackToChangeSavePoint()
            return when (it.size) {
                1 -> ValidationFail(it.first())
                else -> ValidationFail(it)
            }
        }

        if (!isChanged) {
            rollbackToChangeSavePoint()
            if (advanceVersionOnNoop) {
                // An accepted replication event fences older events even when its value is equal.
                setLatestVersion(transaction, columnFamilies, key, versionBytes, retainWatermark = true)
                if (columnFamilies.updateHistory != null) {
                    transaction.writeRecordHistory(columnFamilies, version.timestamp, keyBytes, EMPTY_ARRAY)
                    transaction.put(columnFamilies.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
                }
                updateHandler?.invoke(Update.Change(dataModel, key, version.timestamp, emptyList()))
                return ChangeSuccess(version.timestamp, outChanges)
            }
            return ChangeSuccess(persistedVersion, outChanges)
        }

        reconcileCurrentUniqueClaims(dataModel, transaction, columnFamilies, keyBytes, versionBytes,
            initialUniqueClaims, targetIsDeleted, uniqueReferencesToReconcile)

        if (version.timestamp > persistedVersion) {
            setLatestVersion(transaction, columnFamilies, key, versionBytes)
        }
        if (columnFamilies.updateHistory != null) {
            transaction.writeRecordHistory(columnFamilies, version.timestamp, keyBytes, EMPTY_ARRAY)
            if (advanceVersionOnNoop) transaction.put(columnFamilies.model, UpdateHistoryReplayRevisionKey.bytes, Uuid.random().toByteArray())
        }

        var indexUpdates: MutableList<IsIndexUpdate>? = null

        // Process indexes
        indexesToMaintain?.let { indexes ->
            indexUpdates = mutableListOf()

            val transactionGetter = DBAccessorStoreValuesGetter(columnFamilies, defaultReadOptions)
            transactionGetter.moveToKey(keyBytes, transaction)

            for (index in indexes) {
                val oldValues = initialIndexValues[index].orEmpty()
                val finalValues = try {
                    index.toStorageByteArraysForIndex(transactionGetter, keyBytes.copyOf())
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    if (
                        !error.isSkippableDataError() ||
                        index.isAffectedByAnyReference(requestedChangedReferences)
                    ) {
                        throw error
                    }
                    oldValues
                }

                if (targetIsDeleted) {
                    val removedHistoricValues = diffIndexValues(oldValues, finalValues).removed
                    oldValues.forEach { oldValue ->
                        deleteIndexValue(
                            transaction,
                            columnFamilies,
                            index.referenceStorageByteArray.bytes,
                            oldValue,
                            versionBytes,
                            hardDelete = true,
                        )
                        indexUpdates.add(IndexDelete(index.referenceStorageByteArray, Bytes(oldValue)))
                    }
                    removedHistoricValues.forEach { oldValue ->
                        deleteIndexValue(
                            transaction,
                            columnFamilies,
                            index.referenceStorageByteArray.bytes,
                            oldValue,
                            versionBytes,
                        )
                    }
                    finalValues.forEach { finalValue ->
                        deleteIndexValue(
                            transaction,
                            columnFamilies,
                            index.referenceStorageByteArray.bytes,
                            finalValue,
                            versionBytes,
                            historicValue = TRUE_ARRAY,
                        )
                    }
                    continue
                }

                (val removed, val added) = diffIndexValues(oldValues, finalValues)

                if (removed.size == 1 && added.size == 1) {
                    val oldValue = removed.first()
                    val newValue = added.first()
                    deleteIndexValue(transaction, columnFamilies, index.referenceStorageByteArray.bytes, oldValue, versionBytes)
                    setIndexValue(transaction, columnFamilies, index.referenceStorageByteArray.bytes, newValue, versionBytes)
                    indexUpdates.add(IndexUpdate(index.referenceStorageByteArray, Bytes(newValue), Bytes(oldValue)))
                } else {
                    removed.forEach { oldValue ->
                        deleteIndexValue(transaction, columnFamilies, index.referenceStorageByteArray.bytes, oldValue, versionBytes)
                        indexUpdates.add(IndexDelete(index.referenceStorageByteArray, Bytes(oldValue)))
                    }
                    added.forEach { newValue ->
                        setIndexValue(transaction, columnFamilies, index.referenceStorageByteArray.bytes, newValue, versionBytes)
                        indexUpdates.add(IndexUpdate(index.referenceStorageByteArray, Bytes(newValue), null))
                    }
                }
            }
        }

        indexUpdates?.let {
            if (it.isNotEmpty()) {
                outChanges += IndexChange(it)
            }
        }

        updateHandler?.invoke(Update.Change(dataModel, key, version.timestamp, changes + outChanges))

        // Nothing skipped out so must be a success
        return ChangeSuccess(version.timestamp, outChanges)
    } catch (exception: UniqueException) {
        rollbackToChangeSavePoint()
        var offset = 0
        val reference = dataModel.getPropertyReferenceByStorageBytes(exception.reference.size, { exception.reference[offset++] })
        return ValidationFail(listOf(AlreadyExistsException(reference, exception.key)))
    } catch (e: Throwable) {
        e.rethrowIfFatal()
        rollbackToChangeSavePoint()
        return ServerFail(e.toString(), e)
    }
}

private fun <DM : IsRootDataModel> RocksDBDataStore.checkParentReference(
    reference: IsPropertyReference<Any, IsChangeableValueDefinition<Any, IsPropertyContext>, *>,
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<DM>,
    versionBytes: ByteArray,
    isNewMapEntry: Boolean = true,
    allowMissingParent: Boolean = true,
) {
    when (reference) {
        is ListItemReference<*, *> -> throw RequestException("ListItem can only be changed if it exists. To add a new one use ListChange.")
        is MapValueReference<*, *, *> -> {
            if (!isNewMapEntry) return
            if (!allowMissingParent) {
                val parentReference = reference.parentReference!!
                transaction.getValue(columnFamilies, defaultReadOptions, null, key.bytes + parentReference.toStorageByteArray()) { bytes, offset, length ->
                    if (hasStoredValuePayload(parentReference.comparablePropertyDefinition, bytes, offset, length)) true else null
                } ?: throw RequestException("Property '${reference.completeName}' can only be changed if parent value exists. Set the parent value with this value.")
            }
            @Suppress("UNCHECKED_CAST")
            val mapDefinition =
                reference.mapDefinition as IsMapDefinition<Any, Any, IsPropertyContext>
            @Suppress("UNCHECKED_CAST")
            mapDefinition.keyDefinition.validateValueWithRef(
                null,
                reference.key
            ) {
                mapDefinition.keyRef(
                    reference.key,
                    reference.parentReference
                )
            }

            createCountUpdater(
                transaction,
                columnFamilies,
                defaultReadOptions,
                key,
                reference.parentReference as IsPropertyReference<*, *, *>,
                versionBytes,
                1
            ) {
                @Suppress("UNCHECKED_CAST")
                (reference as MapValueReference<Any, Any, IsPropertyContext>).mapDefinition.validateSize(it) { reference.parentReference as TypedPropertyReference<Map<Any, Any>> }
            }
        }

        is SetItemReference<*, *> -> throw RequestException("Not allowed to add with a Set Item reference, use SetChange instead")
        is MapKeyReference<*, *, *> -> throw RequestException("Not allowed to add with a Map key, use Map value instead")
        is MapAnyValueReference<*, *, *> -> throw RequestException("Not allowed to add Map with any key reference")
        is ListAnyItemReference<*, *> -> throw RequestException("Not allowed to add List with any item reference")
    }
}

/**
 * Create a ValueWriter into [transaction] in [columnFamilies] at [versionBytes]
 * for values at [key]
 */
internal fun RocksDBDataStore.createValueWriter(
    dbIndex: UInt,
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    key: Key<*>,
    versionBytes: ByteArray,
    qualifiersToKeep: MutableList<ByteArray>? = null,
    shouldWrite: ((ByteArray, ByteArray) -> Boolean)? = null,
    onWrite: (() -> Unit)? = null,
    skipCurrentUniqueOwnership: Boolean = false,
    onUniqueClaim: ((ByteArray, List<ByteArray>) -> Unit)? = null,
): ValueWriter<IsPropertyDefinition<*>> = { type, reference, definition, value ->
    when (type) {
        ObjectDelete -> {} // Cannot happen on new add
        Value -> {
            val storableDefinition = Value.castDefinition(definition)
            val valueBytes = storableDefinition.toStorageBytes(value, TypeIndicator.NoTypeIndicator.byte)

            qualifiersToKeep?.add(reference)
            if (shouldWrite?.invoke(reference, valueBytes) != false) {
                onWrite?.invoke()
                // If a unique index, check if exists, and then write
                if (!skipCurrentUniqueOwnership && (definition is IsComparableDefinition<*, *>) && definition.unique) {
                    val uniqueReferences = mapUniqueValueByteCandidates(dbIndex, reference, valueBytes)
                        .map { uniqueValue -> reference + uniqueValue }
                    val uniqueReference = uniqueReferences.first()
                    onUniqueClaim?.invoke(reference, uniqueReferences.map { it.copyOfRange(reference.size, it.size) })

                    try {
                        for (candidateReference in uniqueReferences) {
                            transaction.getForUpdate(defaultReadOptions, columnFamilies.unique, candidateReference)
                                ?.takeIf { it.size == VERSION_BYTE_SIZE + key.size }
                                ?.let {
                                    throw UniqueException(
                                        reference,
                                        Key<IsValuesDataModel>(
                                            it.copyOfRange(fromIndex = it.size - key.size, toIndex = it.size)
                                        )
                                    )
                                }
                        }

                        deleteCurrentUniqueIndexEntryForKey(
                            dataModel = dataModelsById.getValue(dbIndex),
                            dbIndex = dbIndex,
                            transaction = transaction,
                            columnFamilies = columnFamilies,
                            readOptions = defaultReadOptions,
                            reference = reference,
                            key = key.bytes,
                            versionBytes = versionBytes
                        )

                        // Creates index reference on the table if it not exists so delete can find
                        // what values to delete from the unique indexes.
                        createUniqueIndexIfNotExists(dbIndex, columnFamilies.unique, reference, transaction)
                        setUniqueIndexValue(columnFamilies, transaction, uniqueReference, reference.size, versionBytes, key)
                    } catch (e: UniqueException) {
                        // Only throw if key is not equal otherwise ignore as it is the same as existing key
                        if (e.key != key) {
                            throw e
                        }
                    }
                }

                val encryptedValue = encryptValueIfSensitive(dbIndex, key.bytes, reference, valueBytes)
                setValue(transaction, columnFamilies, key, reference, versionBytes, encryptedValue)
            }
        }
        ListSize,
        SetSize,
        MapSize -> {
            val valueBytes = (value as Int).toVarBytes()

            qualifiersToKeep?.add(reference)
            if (shouldWrite?.invoke(reference, valueBytes) != false) {
                onWrite?.invoke()
                setValue(transaction, columnFamilies, key, reference, versionBytes, valueBytes)
            }
        }
        TypeValue -> {
            val wrappedShouldWrite = if (shouldWrite == null && onWrite == null) {
                null
            } else {
                { referenceBytes: ByteArray, valueBytes: ByteArray ->
                    val allowed = shouldWrite?.invoke(referenceBytes, valueBytes) != false
                    if (allowed) onWrite?.invoke()
                    allowed
                }
            }
            setTypedValue(value, definition, transaction, columnFamilies, key, reference, versionBytes, qualifiersToKeep, wrappedShouldWrite)
        }
        Embed -> {
            // Indicates value exists and is an embed
            // Is for the root of embed
            val valueBytes = byteArrayOf(TypeIndicator.EmbedIndicator.byte, TRUE)

            qualifiersToKeep?.add(reference)
            if (shouldWrite?.invoke(reference, valueBytes) != false) {
                onWrite?.invoke()
                setValue(transaction, columnFamilies, key, reference, versionBytes, valueBytes)
            }
        }
    }
}

private fun RocksDBDataStore.deleteCurrentUniqueIndexEntryForKey(
    dataModel: IsRootDataModel,
    dbIndex: UInt,
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    reference: ByteArray,
    key: ByteArray,
    versionBytes: ByteArray
) {
    findCurrentUniqueReferenceForKey(
        dataModel = dataModel,
        dbIndex = dbIndex,
        transaction = transaction,
        columnFamilies = columnFamilies,
        readOptions = readOptions,
        reference = reference,
        key = key
    )?.takeIf { uniqueReference ->
        transaction.getForUpdate(readOptions, columnFamilies.unique, uniqueReference)
            ?.let { storedValue ->
                storedValue.size == VERSION_BYTE_SIZE + key.size &&
                    storedValue.matchesRangePart(VERSION_BYTE_SIZE, key)
            } == true
    }?.let { uniqueReference ->
        deleteUniqueIndexValue(
            transaction = transaction,
            columnFamilies = columnFamilies,
            indexReference = reference,
            value = uniqueReference,
            valueOffset = reference.size,
            valueLength = uniqueReference.size - reference.size,
            version = versionBytes,
            hardDelete = false,
        )
        return
    }

    deleteCurrentUniqueIndexEntryForKeyByScan(
        transaction = transaction,
        columnFamilies = columnFamilies,
        readOptions = readOptions,
        reference = reference,
        key = key,
        versionBytes = versionBytes
    )
}

private fun RocksDBDataStore.findCurrentUniqueReferenceForKey(
    dataModel: IsRootDataModel,
    dbIndex: UInt,
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    reference: ByteArray,
    key: ByteArray
): ByteArray? {
    return try {
        var index = 0
        @Suppress("UNCHECKED_CAST")
        val propertyReference = dataModel.getPropertyReferenceByStorageBytes(
            reference.size,
            { reference[index++] },
            null
        ) as IsPropertyReference<Any, IsPropertyDefinition<Any>, *>
        transaction.getValue(
            columnFamilies = columnFamilies,
            readOptions = readOptions,
            toVersion = null,
            keyAndReference = key + reference
        ) { valueBytes, offset, length ->
            for (candidateLength in length downTo 1) {
                try {
                    var readIndex = offset
                    val currentValue = readValue(propertyReference.comparablePropertyDefinition, { valueBytes[readIndex++] }) {
                        offset + candidateLength - readIndex
                    } ?: continue

                    if (readIndex != offset + candidateLength) {
                        continue
                    }

                    val storableDefinition = Value.castDefinition(propertyReference.comparablePropertyDefinition)
                    @Suppress("UNCHECKED_CAST")
                    val canonicalValueBytes =
                        (storableDefinition as IsStorageBytesEncodable<Any>).toStorageBytes(
                            currentValue,
                            TypeIndicator.NoTypeIndicator.byte
                        )
                    return@getValue reference + mapUniqueValueBytes(
                        modelId = dbIndex,
                        reference = reference,
                        value = canonicalValueBytes
                    )
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    if (!error.isSkippableDataError()) {
                        throw error
                    }
                }
            }
            null
        }
    } catch (error: Throwable) {
        error.rethrowIfFatal()
        if (!error.isSkippableDataError()) {
            throw error
        }
        null
    }
}

private fun collectCurrentIndexEntriesForKey(
    transaction: Transaction,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    indexReference: ByteArray,
    key: ByteArray
): List<ByteArray> {
    val indexKeyPrefix = createIndexKeyPrefix(indexReference)
    val valueAndKeys = mutableListOf<ByteArray>()

    transaction.getIterator(readOptions, columnFamilies.index).use { iterator ->
        iterator.seek(indexKeyPrefix)

        while (iterator.isValid()) {
            val indexRecord = iterator.key()
            if (!indexRecord.matchesRangePart(0, indexKeyPrefix, length = indexKeyPrefix.size)) {
                break
            }

            val keyOffset = indexRecord.size - key.size
            if (keyOffset >= indexKeyPrefix.size && indexRecord.matchesRangePart(keyOffset, key, length = key.size)) {
                valueAndKeys += indexRecord.copyOfRange(indexKeyPrefix.size, indexRecord.size)
            }
            iterator.next()
        }
    }

    return valueAndKeys
}

private fun collectRequestedChangedReferences(changes: List<IsChange>) = buildSet<AnyPropertyReference> {
    changes.forEach { change ->
        when (change) {
            is Change -> change.referenceValuePairs.forEach {
                val reference = it.reference
                add(reference)
                // Deleting one item shifts every following item's descendants and claims.
                if (it.value == null && reference is ListItemReference<*, *>) add(requireNotNull(reference.parentReference))
            }
            is ListChange -> change.listValueChanges.forEach { add(it.reference) }
            is SetChange -> change.setValueChanges.forEach { add(it.reference) }
            is IncMapChange -> change.valueChanges.forEach { add(it.reference) }
            else -> {}
        }
    }
}

private fun IsIndexable.isAffectedByAnyReference(references: Set<AnyPropertyReference>) =
    references.any { reference -> this.isAffectedByReference(reference) }

private fun IsIndexable.isAffectedByReference(reference: AnyPropertyReference): Boolean = when (this) {
    is IsIndexablePropertyReference<*> -> this.isForPropertyReference(reference)
    is Multiple -> this.references.any { it.isAffectedByReference(reference) }
    is AnyOf -> this.references.any { it.isForPropertyReference(reference) }
    else -> false
}

private fun doesCurrentNotContainExactQualifierAndValue(
    keyBytes: ByteArray,
    currentValues: List<Pair<ByteArray, ByteArray>>
): (ByteArray, ByteArray) -> Boolean =
    { qualifier, value ->
        // getCurrentValues walks one ordered record prefix. Seek each replacement cell
        // independently because a map's iteration order can differ from storage order.
        val index = currentValues.binarySearch { -qualifier.compareToRange(it.first, keyBytes.size) }
        val current = currentValues.getOrNull(index)?.second
        current == null || current.size <= VERSION_BYTE_SIZE ||
            current.size - VERSION_BYTE_SIZE != value.size ||
            !current.matchesRangePart(VERSION_BYTE_SIZE, value, sourceLength = value.size)
    }

private fun hasCurrentComplexValue(
    currentValues: List<Pair<ByteArray, ByteArray>>,
    keyBytes: ByteArray,
    reference: IsPropertyReference<*, *, *>,
): Boolean {
    val qualifiedKey = keyBytes + reference.toStorageByteArray()
    val stored = currentValues.firstOrNull { it.first.contentEquals(qualifiedKey) }?.second ?: return false
    return hasStoredValuePayload(reference.comparablePropertyDefinition, stored, VERSION_BYTE_SIZE, stored.size - VERSION_BYTE_SIZE)
}
