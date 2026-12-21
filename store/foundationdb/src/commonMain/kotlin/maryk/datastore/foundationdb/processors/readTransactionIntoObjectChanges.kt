package maryk.datastore.foundationdb.processors

import maryk.datastore.foundationdb.processors.helpers.expandField
import maryk.datastore.foundationdb.processors.helpers.isFieldManifest
import maryk.foundationdb.Transaction
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.StorageTypeEnum.Embed
import maryk.core.processors.datastore.StorageTypeEnum.ListSize
import maryk.core.processors.datastore.StorageTypeEnum.MapSize
import maryk.core.processors.datastore.StorageTypeEnum.ObjectDelete
import maryk.core.processors.datastore.StorageTypeEnum.SetSize
import maryk.core.processors.datastore.StorageTypeEnum.TypeValue
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.readStorageToChanges
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.VersionedChanges
import maryk.datastore.foundationdb.FoundationDBReadBudget
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01OrNull
import maryk.datastore.foundationdb.processors.helpers.FDBIterator
import maryk.datastore.foundationdb.processors.helpers.HistoricProjectedQualifierReader
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.boundedRows
import maryk.datastore.foundationdb.processors.helpers.fullHistoricSelection
import maryk.datastore.foundationdb.processors.helpers.prepareStructuralRecordRead
import maryk.datastore.foundationdb.processors.helpers.PreparedRecordRead
import maryk.datastore.foundationdb.processors.helpers.prepareRecordRead
import maryk.datastore.foundationdb.processors.helpers.prepareChangeSelection
import maryk.datastore.foundationdb.processors.helpers.readHistoricChangeRows
import maryk.datastore.foundationdb.processors.helpers.checkExistence
import maryk.datastore.foundationdb.processors.helpers.historicQualifierRetriever
import maryk.datastore.foundationdb.processors.helpers.isHistoricDeleteMarker
import maryk.datastore.foundationdb.processors.helpers.nonHistoricQualifierRetriever
import maryk.datastore.foundationdb.processors.helpers.packHistoricTableKey
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.readVersionBytes
import maryk.datastore.foundationdb.processors.helpers.withCurrentPayload
import maryk.datastore.shared.readValue
import maryk.datastore.shared.readStoredCount
import maryk.datastore.shared.withReplayWatermarks
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range as FDBRange

internal fun IsTableDirectories.changeReadVersion(fromVersion: ULong, toVersion: ULong?): ULong? =
    toVersion ?: if (this is HistoricTableDirectories && fromVersion != 0uL) ULong.MAX_VALUE else null

/** Process values for [key] from FDB transaction to a DataObjectVersionedChange */
internal fun <DM : IsRootDataModel> DM.readTransactionIntoObjectChanges(
    tr: Transaction,
    creationVersion: ULong,
    tableDirs: IsTableDirectories,
    key: Key<DM>,
    select: RootPropRefGraph<DM>?,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    sortingKey: ByteArray?,
    cachedRead: (IsPropertyReferenceForCache<*, *>, ULong, () -> Any?) -> Any?,
    decryptValue: DecryptValue? = null,
    readBudget: FoundationDBReadBudget,
    preparedRead: PreparedRecordRead? = null,
    onRetainedVersion: ((ULong) -> Unit)? = null,
): DataObjectVersionedChange<DM>? {
    // Current cells omit removed qualifiers. Incremental readers of retained
    // history must see their tombstones even for an unbounded, one-version read.
    val changeReadVersion = tableDirs.changeReadVersion(fromVersion, toVersion)
    val ownedRead = when {
        preparedRead != null -> null
        maxVersions == 1u -> prepareRecordRead(
            tr, tableDirs, key.bytes, prepareChangeSelection(select, changeReadVersion, fromVersion), changeReadVersion, readBudget,
        )
        select == null && tableDirs is HistoricTableDirectories -> prepareRecordRead(
            tr, tableDirs, key.bytes, fullHistoricSelection, changeReadVersion ?: ULong.MAX_VALUE, readBudget,
        )
        else -> null
    }
    val effectiveRead = preparedRead ?: ownedRead
    try {
        val recordBudget = effectiveRead?.readBudget
            ?: FoundationDBReadBudget(tableDirs.dataStore.executionConfiguration.maxRecordReadBytes, readBudget)
        val changes: List<VersionedChanges>
        val watermarks = mutableListOf<ULong>()
        val readValuesAtVersion = { version: ULong, snapshotSelect: RootPropRefGraph<DM> ->
            val snapshotVersion = if (tableDirs is HistoricTableDirectories) version else null
            val prepared = prepareStructuralRecordRead(tr, tableDirs, key.bytes, snapshotSelect, snapshotVersion, recordBudget)
            try {
                requireNotNull(readTransactionIntoValuesWithMetaData(
                    tr, creationVersion, tableDirs, key, snapshotSelect, snapshotVersion,
                    { _, _, reader -> reader() }, decryptValue, preparedRead = prepared, readBudget = recordBudget,
                )).values
            } finally { prepared.release() }
        }

        if (changeReadVersion == null && maxVersions == 1u) {
            val prefixWithKeyRange = packKey(tableDirs.tablePrefix, key.bytes)

            val iterator = FDBIterator(
                (effectiveRead?.awaitRows()
                    ?: tr.boundedRows(FDBRange.startsWith(prefixWithKeyRange), recordBudget).awaitResult()).iterator()
            )

            checkExistence(iterator, prefixWithKeyRange)
            val headBytes = iterator.current.value

            // Will start by going to next key so will miss the creation timestamp
            val getQualifier = iterator.nonHistoricQualifierRetriever(prefixWithKeyRange)

            var index: Int
            changes = this.readStorageToChanges(
                getQualifier = getQualifier,
                select = select,
                creationVersion = if (creationVersion >= fromVersion) creationVersion else null,
                readSelectedValuesAtVersion = readValuesAtVersion,
                processValue = { storageType, reference, valueWithVersionReader ->
                    val currentVersion: ULong
                    val keyBytes = iterator.current.key
                    val stored = iterator.current.value
                    val valueBytes = if (stored.isFieldManifest(VERSION_BYTE_SIZE)) {
                        tr.expandField(tableDirs, key.bytes, keyBytes.copyOfRange(prefixWithKeyRange.size, keyBytes.size), stored, budget = recordBudget)
                    } else stored

                    val value = when (storageType) {
                        ObjectDelete -> {
                            val qualifierOffset = prefixWithKeyRange.size
                            if (keyBytes.size == qualifierOffset + 1 && keyBytes[qualifierOffset] == SOFT_DELETE_INDICATOR) {
                                val deleted = valueBytes.requireCurrentSoftDeleteFlag()
                                currentVersion = valueBytes.readVersionBytes()
                                if (currentVersion >= fromVersion) deleted else null
                            } else {
                                currentVersion = 0uL
                                null
                            }
                        }
                        Value -> {
                            currentVersion = valueBytes.readVersionBytes()
                            if (currentVersion >= fromVersion) {
                                cachedRead(reference, currentVersion) {
                                    val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                        ?: reference.propertyDefinition

                                    valueBytes.withCurrentPayload(decryptValue, tableDirs.modelId, key.bytes, keyBytes.copyOfRange(prefixWithKeyRange.size, keyBytes.size)) { payload, offset, length ->
                                        index = offset
                                        val reader = { payload[index++] }

                                        readValue(definition, reader) {
                                            offset + length - index
                                        }
                                    }
                                }
                            } else null
                        }
                        ListSize -> {
                            currentVersion = valueBytes.readVersionBytes()
                            if (currentVersion >= fromVersion) {
                                cachedRead(reference, currentVersion) {
                                    valueBytes.withCurrentPayload(decryptValue, tableDirs.modelId, key.bytes, keyBytes.copyOfRange(prefixWithKeyRange.size, keyBytes.size)) { payload, offset, length ->
                                        readStoredCount(payload, offset, length)
                                    }
                                }
                            } else null
                        }
                        SetSize -> {
                            currentVersion = valueBytes.readVersionBytes()
                            if (currentVersion >= fromVersion) {
                                cachedRead(reference, currentVersion) {
                                    valueBytes.withCurrentPayload(decryptValue, tableDirs.modelId, key.bytes, keyBytes.copyOfRange(prefixWithKeyRange.size, keyBytes.size)) { payload, offset, length ->
                                        readStoredCount(payload, offset, length)
                                    }
                                }
                            } else null
                        }
                        MapSize -> {
                            currentVersion = valueBytes.readVersionBytes()
                            if (currentVersion >= fromVersion) {
                                cachedRead(reference, currentVersion) {
                                    valueBytes.withCurrentPayload(decryptValue, tableDirs.modelId, key.bytes, keyBytes.copyOfRange(prefixWithKeyRange.size, keyBytes.size)) { payload, offset, length ->
                                        readStoredCount(payload, offset, length)
                                    }
                                }
                            } else null
                        }
                        Embed -> {
                            currentVersion = valueBytes.readVersionBytes()
                            null
                        }
                        TypeValue -> throw StorageException("Not used in direct encoding")
                    }
                    if (currentVersion >= fromVersion) {
                        valueWithVersionReader(currentVersion, value)
                    }
                }
            )
            val head = headBytes.readHLCTimestampIfExact()
            if (select == null && tableDirs is HistoricTableDirectories && head != null &&
                head >= fromVersion && head > (changes.lastOrNull()?.version ?: creationVersion)
            ) {
                // An acknowledged no-op has a head but no current property cell at that revision.
                val watermarkKey = packHistoricTableKey(
                    tableDirs.historicTablePrefix, key.bytes, byteArrayOf(REPLAY_WATERMARK_INDICATOR), headBytes,
                )
                tr.get(watermarkKey).awaitResult()?.let { stored ->
                    recordBudget.consume(KeyValue(watermarkKey, stored))
                    if (stored.isEmpty()) watermarks += head
                }
            }
        } else {
            if (tableDirs !is HistoricTableDirectories) {
                throw RequestException("No historic table present so cannot use `toVersion` on get changes")
            }

            val prefixWithKeyRange = packKey(tableDirs.historicTablePrefix, key.bytes)
            val upperVersion = changeReadVersion ?: ULong.MAX_VALUE
            val qualifiers = if (effectiveRead == null) {
                select?.let { prepareChangeSelection(it, upperVersion, fromVersion).qualifiers }
            } else null
            val rows = when {
                effectiveRead != null -> effectiveRead.awaitRows()
                qualifiers != null -> tr.readHistoricChangeRows(
                    prefixWithKeyRange, qualifiers, fromVersion, upperVersion, maxVersions, recordBudget,
                )
                else -> tr.get(prefixWithKeyRange).awaitResult()?.let { value ->
                    listOf(KeyValue(prefixWithKeyRange, value).also(recordBudget::consume))
                }.orEmpty()
            }
            val historyReader = if (effectiveRead != null) {
                effectiveRead.historicQualifierReader(tr, prefixWithKeyRange, upperVersion, fromVersion, maxVersions)
            } else if (qualifiers == null) {
                HistoricProjectedQualifierReader(
                    tr, prefixWithKeyRange, upperVersion, { recordBudget.consumeMemoizedBytes(it.toLong()) },
                    fromVersion, maxVersions,
                )
            } else null
            val iterator = FDBIterator(rows.iterator())

            checkExistence(iterator, prefixWithKeyRange)

            var currentVersion: ULong = creationVersion
            val recordVersion = { version: ULong ->
                currentVersion = version
                onRetainedVersion?.invoke(version)
                Unit
            }
            val getQualifier = if (historyReader == null) {
                iterator.historicQualifierRetriever(prefixWithKeyRange, upperVersion, maxVersions, fromVersion, recordVersion)
            } else {
                { emit: ((Int) -> Byte, Int) -> Unit ->
                    historyReader.next(emit).also { if (it) recordVersion(historyReader.version) }
                }
            }

            changes = this.readStorageToChanges(
                getQualifier = getQualifier,
                select = select,
                creationVersion = creationVersion.takeIf { it in fromVersion..upperVersion },
                readSelectedValuesAtVersion = readValuesAtVersion,
                processValue = { storageType, reference, valueWithVersionReader ->
                    if (currentVersion >= fromVersion) {
                        val storedKey = historyReader?.key ?: iterator.current.key
                        val qualifierEnd = storedKey.size - VERSION_BYTE_SIZE - 1
                        val qualifier = decodeZeroFreeUsing01OrNull(
                            storedKey, prefixWithKeyRange.size, qualifierEnd - prefixWithKeyRange.size
                        ) ?: return@readStorageToChanges
                        if (storageType == ObjectDelete && qualifier.singleOrNull() == REPLAY_WATERMARK_INDICATOR) {
                            if (select == null) watermarks += currentVersion
                            return@readStorageToChanges
                        }
                        val value = if (storageType == ObjectDelete) {
                            if (qualifier.singleOrNull() == SOFT_DELETE_INDICATOR) {
                                (historyReader?.value() ?: iterator.current.value).requireHistoricSoftDeleteFlag()
                            } else null
                        } else cachedRead(reference, currentVersion) {
                            fun readPayload(): ByteArray {
                                val stored = tr.expandField(tableDirs, key.bytes, qualifier, historyReader?.value() ?: iterator.current.value,
                                    0, recordBudget, currentVersion)
                                return decryptValue?.invoke(tableDirs.modelId, stored, 0, stored.size, key.bytes, qualifier)
                                    ?: stored
                            }
                            when (storageType) {
                                ObjectDelete -> null
                                Value -> {
                                    val v = readPayload()
                                    if (v.isHistoricDeleteMarker()) {
                                        return@cachedRead null
                                    }
                                    var index = 0
                                    val reader = { v[index++] }

                                    val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
                                        ?: reference.propertyDefinition
                                    readValue(definition, reader) {
                                        v.size - index
                                    }
                                }
                                ListSize, SetSize, MapSize -> {
                                    val v = readPayload()
                                    if (v.isHistoricDeleteMarker()) {
                                        return@cachedRead null
                                    }
                                    readStoredCount(v)
                                }
                                Embed -> {}
                                TypeValue -> throw StorageException("Not used in direct encoding")
                            }
                        }
                        valueWithVersionReader(currentVersion, value)
                    }
                }
            )
        }

        val retainedChanges = changes.withReplayWatermarks(watermarks)
        if (retainedChanges.isEmpty()) return null
        return DataObjectVersionedChange(
            key = key,
            sortingKey = sortingKey?.let(::Bytes),
            changes = retainedChanges
        )
    } finally {
        ownedRead?.release()
    }
}
