package maryk.datastore.rocksdb

import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.graph
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.LegacyNormalize
import maryk.core.properties.definitions.index.LegacyNormalizeV2
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.UUIDv4Key
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.definitions.wrapper.EmbeddedValuesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.graph.graph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.processors.EMPTY_ARRAY
import maryk.datastore.rocksdb.processors.FALSE_ARRAY
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.rocksdb.processors.TRUE_ARRAY
import maryk.datastore.rocksdb.processors.findIndexValueSize
import maryk.datastore.rocksdb.processors.StoreValuesGetter
import maryk.datastore.rocksdb.processors.isSoftDeleted
import maryk.datastore.rocksdb.processors.readTransactionIntoValuesWithMetaData
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.createHistoricIndexKey
import maryk.datastore.rocksdb.processors.helpers.createIndexKey
import maryk.datastore.rocksdb.processors.helpers.createIndexKeyPrefix
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.shared.SecondaryIndexCheck
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.extensions.compare.nextByteInSameLength
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.ReadOptions

/**
 * Walks all existing data records for [columnFamilies] of model in [dataStore]
 * Will index any [indexesToIndex] with relevant values
 */
internal fun walkDataRecordsAndFillIndex(
    dataStore: RocksDBDataStore,
    columnFamilies: TableColumnFamilies,
    indexesToIndex: List<IsIndexable>,
    verify: Boolean = false,
    replaceExisting: Boolean = false,
    checkActive: () -> Unit = {},
): SecondaryIndexCheck {
    val keySize = dataStore.dataModelsById.getValue(columnFamilies.modelId).Meta.keyByteSize
    var missingCurrent = 0L
    var missingHistoric = 0L
    var expectedEntriesPresent = 0L
    var unexpectedCurrent = 0L
    var unexpectedHistoric = 0L
    val verifiedCurrentKeys = if (verify) HashSet<Bytes>() else null
    val historicIndex = (columnFamilies as? HistoricTableColumnFamilies)?.historic?.index
    Transaction(dataStore).use { transaction ->
        if (verify || replaceExisting) {
            verifyPrimaryCreationMetadata(transaction, columnFamilies, dataStore.maintenanceReadOptions, checkActive)
        }
        if (replaceExisting) {
            transaction.deletePrefix(columnFamilies.index, byteArrayOf())
            historicIndex?.let { transaction.deletePrefix(it, byteArrayOf()) }
        }
        fun emit(family: ColumnFamilyHandle, key: ByteArray, value: ByteArray) {
            if (!verify) {
                transaction.put(family, key, value)
                return
            }
            if (family === columnFamilies.index && verifiedCurrentKeys?.add(Bytes(key)) == false) return
            val stored = transaction.get(family, dataStore.maintenanceReadOptions, key)
            if (family === historicIndex) {
                if (stored != null && stored.contentEquals(value)) return
                missingHistoric++
            } else {
                if (stored != null) expectedEntriesPresent++
                if (stored?.readVersionBytesIfExact() != null) return
                missingCurrent++
            }
        }

        if (indexesToIndex.isNotEmpty()) transaction.getIterator(dataStore.maintenanceReadOptions, columnFamilies.keys).use { iterator ->
            val storeGetter = StoreValuesGetter(
                null,
                dataStore,
                columnFamilies,
                dataStore.maintenanceReadOptions,
                captureVersion = true,
                decryptValue = { key, reference, value, offset, length ->
                    dataStore.decryptValueIfNeeded(columnFamilies.modelId, key, reference, value, offset, length)
                }
            )
            iterator.seekToFirst()
            while (iterator.isValid()) {
                checkActive()
                verifiedCurrentKeys?.clear()
                val key = iterator.key()
                val creationVersion = iterator.value().readVersionBytesIfExact()
                if (key.size != keySize || creationVersion == null) {
                    iterator.next()
                    continue
                }

                storeGetter.moveToKey(key)
                if (columnFamilies !is HistoricTableColumnFamilies &&
                    !isSoftDeleted(transaction, columnFamilies, dataStore.maintenanceReadOptions, null, key)
                ) {
                    for (index in indexesToIndex) {
                        storeGetter.lastVersion = null
                        index.toStorageByteArraysForIndex(storeGetter, key).forEach { indexValue ->
                            emit(
                                columnFamilies.index,
                                createIndexKey(index.referenceStorageByteArray.bytes, indexValue),
                                (storeGetter.lastVersion ?: creationVersion).toByteArray()
                            )
                        }
                    }
                }
                if (columnFamilies is HistoricTableColumnFamilies) {
                    rebuildHistoricalIndexes(dataStore, transaction, columnFamilies, key, creationVersion, indexesToIndex, storeGetter, ::emit, checkActive, verify)
                }
                iterator.next()
            }
        }
        checkActive()
        if (verify) {
            var currentEntries = 0L
            transaction.getIterator(dataStore.maintenanceReadOptions, columnFamilies.index).use { iterator ->
                iterator.seekToFirst()
                while (iterator.isValid()) {
                    checkActive()
                    currentEntries++
                    iterator.next()
                }
            }
            unexpectedCurrent = currentEntries - expectedEntriesPresent
            if (columnFamilies is HistoricTableColumnFamilies) {
                unexpectedHistoric = countUnexpectedHistoricalIndexRows(dataStore, transaction, columnFamilies, indexesToIndex, checkActive)
            }
        } else {
            transaction.commit()
        }
    }
    return SecondaryIndexCheck(missingCurrent, missingHistoric, unexpectedCurrent, unexpectedHistoric)
}

internal fun verifyPrimaryCreationMetadata(
    accessor: DBAccessor,
    families: TableColumnFamilies,
    options: ReadOptions,
    checkActive: () -> Unit = {},
    useRetainedHistory: Boolean = true,
    historyCutoff: ULong? = null,
) {
    // A record can have lost every derived row, so check the independent primary table.
    val keySize = families.keyByteSize
    val primaryTable = if (useRetainedHistory && families is HistoricTableColumnFamilies) families.historic.table else families.table
    accessor.getIterator(options, primaryTable).use { table ->
        table.seekToFirst()
        while (table.isValid()) {
            checkActive()
            val row = table.key()
            if (row.size < keySize) {
                table.next()
                continue
            }
            val owner = if (row.size == keySize) row else row.copyOf(keySize)
            val anchor = if (row.size == keySize) table.value() else accessor.get(primaryTable, options, owner)
            val primaryCreation = anchor?.readVersionBytesIfExact()
            val keyCreation = accessor.get(families.keys, options, owner)?.readVersionBytesIfExact()
            if (primaryCreation == null || primaryCreation != keyCreation) {
                throw StorageException("Primary table has missing or inconsistent creation metadata for ${Bytes(owner)}")
            }
            val nextOwner = owner.nextByteInSameLength()
            if (owner.contentEquals(nextOwner)) break
            table.seek(nextOwner)
        }
    }
    if (historyCutoff != null && families is HistoricTableColumnFamilies) {
        accessor.getIterator(options, families.keys).use { keys ->
            keys.seekToFirst()
            while (keys.isValid()) {
                checkActive()
                val key = keys.key()
                val creation = keys.value().readVersionBytesIfExact()
                if (key.size == keySize && creation != null && creation <= historyCutoff &&
                    accessor.get(families.historic.table, options, key)?.readVersionBytesIfExact() != creation
                ) {
                    throw StorageException("Primary table has missing or inconsistent retained creation metadata for ${Bytes(key)}")
                }
                keys.next()
            }
        }
    }
}

private fun countUnexpectedHistoricalIndexRows(
    store: RocksDBDataStore,
    transaction: Transaction,
    families: HistoricTableColumnFamilies,
    indexes: List<IsIndexable>,
    checkActive: () -> Unit,
): Long {
    val model = store.dataModelsById.getValue(families.modelId)
    val scopes = indexes.map { index ->
        Triple(createIndexKeyPrefix(index.referenceStorageByteArray.bytes), index, model.indexSelection(listOf(index)))
    }
    val options = store.maintenanceReadOptions
    var unexpected = 0L
    transaction.getIterator(options, families.historic.table).use { table ->
        transaction.getIterator(options, families.historic.index).use { rows ->
            rows.seekToFirst()
            while (rows.isValid()) {
                checkActive()
                val row = rows.key()
                val marker = rows.value()
                val versionOffset = row.size - VERSION_BYTE_SIZE
                val ownerOffset = versionOffset - model.Meta.keyByteSize
                val deletedMarker = marker.contentEquals(TRUE_ARRAY)
                val scope = scopes.firstOrNull { (prefix, index, _) ->
                    ownerOffset > prefix.size && row.matchesRangePart(0, prefix) &&
                        findIndexValueSize(row, prefix.size, versionOffset, model.Meta.keyByteSize, index.indexPartCount) >= 0
                }
                if (scope == null || marker.isNotEmpty() && !marker.contentEquals(FALSE_ARRAY) && !deletedMarker) {
                    unexpected++
                    rows.next()
                    continue
                }
                val (prefix, index, select) = scope
                val owner = row.copyOfRange(ownerOffset, versionOffset)
                val version = row.readReversedVersionBytes(versionOffset)
                val creation = transaction.get(families.keys, options, owner)?.readVersionBytesIfExact()
                if (creation == null || creation > version) {
                    unexpected++
                    rows.next()
                    continue
                }
                val deleted = isSoftDeleted(transaction, families, options, version, owner, creationVersion = creation)
                val active = marker.isEmpty() || deletedMarker
                if (deletedMarker && !deleted) {
                    unexpected++
                } else if (active || !deleted) {
                    val snapshot = model.readTransactionIntoValuesWithMetaData(
                        table, store, creation, families, Key<IsRootDataModel>(owner), select, version,
                    ) { _, _, read -> read() }
                    val indexedValue = row.copyOfRange(prefix.size, versionOffset)
                    val expected = snapshot?.let {
                        index.toStorageByteArraysForIndex(it.values, owner).any { value -> value.contentEquals(indexedValue) }
                    }
                    if (expected != active) unexpected++
                }
                rows.next()
            }
        }
    }
    return unexpected
}

/** Diff complete states so fan-out entries and deletion boundaries remain independent. */
private fun rebuildHistoricalIndexes(
    dataStore: RocksDBDataStore,
    transaction: Transaction,
    columnFamilies: HistoricTableColumnFamilies,
    keyBytes: ByteArray,
    creationVersion: ULong,
    indexes: List<IsIndexable>,
    currentValues: StoreValuesGetter,
    emit: (ColumnFamilyHandle, ByteArray, ByteArray) -> Unit,
    checkActive: () -> Unit,
    verify: Boolean,
) {
    val versions = mutableSetOf(creationVersion)
    val latestDeleteMarker = transaction.get(
        columnFamilies.table, dataStore.maintenanceReadOptions, keyBytes + SOFT_DELETE_INDICATOR,
    )?.takeIf { it.size == VERSION_BYTE_SIZE + 1 }
    val latestDeleteVersion = latestDeleteMarker?.readVersionBytes()
    latestDeleteVersion?.takeIf { it >= creationVersion }?.let { versions += it }
    transaction.getIterator(dataStore.maintenanceReadOptions, columnFamilies.historic.table).use { iterator ->
        iterator.seek(keyBytes)
        while (iterator.isValid()) {
            checkActive()
            val storedKey = iterator.key()
            if (!storedKey.matchesRangePart(0, keyBytes)) break
            if (storedKey.size > keyBytes.size + VERSION_BYTE_SIZE) {
                val version = storedKey.readReversedVersionBytes(storedKey.size - VERSION_BYTE_SIZE)
                if (version >= creationVersion) versions += version
            }
            iterator.next()
        }
    }
    val model = dataStore.dataModelsById.getValue(columnFamilies.modelId)
    val key = Key<IsRootDataModel>(keyBytes)
    val select = model.indexSelection(indexes)
    var previous = List(indexes.size) { emptyMap<Bytes, ByteArray>() }
    val activeVersions = List(indexes.size) { mutableMapOf<Bytes, ULong>() }
    transaction.getIterator(dataStore.maintenanceReadOptions, columnFamilies.historic.table).use { iterator ->
        for (version in versions.sorted()) {
            checkActive()
            val snapshot = model.readTransactionIntoValuesWithMetaData(
                iterator, dataStore, creationVersion, columnFamilies, key, select, version,
            ) { _, _, read -> read() }
            val isDeleted = if (latestDeleteVersion != null && latestDeleteVersion <= version) {
                decodeStoredSoftDeleteFlag(latestDeleteMarker[VERSION_BYTE_SIZE])
            } else snapshot?.isDeleted == true
            val current = indexes.map { index ->
                if (snapshot == null || isDeleted) emptyMap()
                else index.toStorageByteArraysForIndex(snapshot.values, keyBytes).associateBy { Bytes(it) }
            }
            for ((position, index) in indexes.withIndex()) {
                val reference = index.referenceStorageByteArray.bytes
                val reversedVersion = version.toReversedVersionBytes()
                for ((identity, value) in previous[position]) {
                    if (identity !in current[position]) {
                        activeVersions[position].remove(identity)
                        // Primary metadata filters deleted records, including legacy soft-delete markers.
                        if (!verify || !isDeleted) {
                            emit(columnFamilies.historic.index, createHistoricIndexKey(reference, value, reversedVersion), FALSE_ARRAY)
                        }
                    }
                }
                for ((identity, value) in current[position]) {
                    if (identity !in previous[position]) {
                        activeVersions[position][identity] = version
                        emit(columnFamilies.historic.index, createHistoricIndexKey(reference, value, reversedVersion), EMPTY_ARRAY)
                    }
                }
            }
            previous = current
        }
    }
    // Valid history cannot make an unreadable current cell safe to publish in the current index.
    if (isSoftDeleted(transaction, columnFamilies, dataStore.maintenanceReadOptions, null, keyBytes)) return
    for ((position, index) in indexes.withIndex()) {
        currentValues.lastVersion = null
        for (value in index.toStorageByteArraysForIndex(currentValues, keyBytes)) {
            val version = activeVersions[position][Bytes(value)] ?: currentValues.lastVersion ?: creationVersion
            emit(
                columnFamilies.index,
                createIndexKey(index.referenceStorageByteArray.bytes, value),
                version.toByteArray(),
            )
        }
    }
}

/** Built-in indexes declare their dependencies through references and transforms. */
private fun IsIndexable.collectIndexReferences(references: MutableList<AnyPropertyReference>): Boolean = when (this) {
    is Multiple -> this.references.all { it.collectIndexReferences(references) }
    is AnyOf -> this.references.all { it.collectIndexReferences(references) }
    is Normalize -> reference.collectIndexReferences(references)
    is LegacyNormalize -> reference.collectIndexReferences(references)
    is LegacyNormalizeV2 -> reference.collectIndexReferences(references)
    is Split -> reference.collectIndexReferences(references)
    is GeoHash -> reference.collectIndexReferences(references)
    is Reversed<*> -> reference.collectIndexReferences(references)
    is ReferenceToMax<*> -> reference.collectIndexReferences(references)
    is AnyPropertyReference -> { references += this; true }
    UUIDv4Key, UUIDv7Key -> true
    else -> false
}

private fun IsRootDataModel.indexSelection(indexes: List<IsIndexable>): RootPropRefGraph<IsRootDataModel>? {
    val references = mutableListOf<AnyPropertyReference>()
    // Custom indexes have no dependency contract, so retain the conservative full selection.
    if (!indexes.all { it.collectIndexReferences(references) }) return null
    return graph { indexSelectionNodes(references.map { it.unwrap() }) }
}

@Suppress("UNCHECKED_CAST")
private fun <DM : IsValuesDataModel> DM.indexSelectionNodes(
    paths: List<List<AnyPropertyReference>>,
): List<IsPropRefGraphNode<DM>> = paths.groupBy {
    (it.first().propertyDefinition as IsDefinitionWrapper<*, *, *, *>).index
}.entries.sortedBy { it.key }.map { (index, branches) ->
    val wrapper = requireNotNull(this[index])
    if (wrapper is EmbeddedValuesDefinitionWrapper<*, *> && branches.all { it.size > 1 }) {
        graph(wrapper as EmbeddedValuesDefinitionWrapper<IsValuesDataModel, IsPropertyContext>) {
            indexSelectionNodes(branches.map { it.drop(1) })
        }
    } else {
        // Collection and typed references need their enclosing value to resolve index components.
        wrapper
    }
}
