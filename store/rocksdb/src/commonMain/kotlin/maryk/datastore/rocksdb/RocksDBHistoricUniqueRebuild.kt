package maryk.datastore.rocksdb

import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationException
import maryk.core.processors.datastore.StorageTypeEnum.Value
import maryk.core.processors.datastore.writeToStorage
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.mayContainUniqueValues
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.datastore.rocksdb.processors.helpers.HistoricUniqueRelease
import maryk.datastore.rocksdb.processors.helpers.HISTORIC_UNIQUE_CLAIM
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.historicUniqueKey
import maryk.datastore.rocksdb.processors.helpers.historicUniqueOwner
import maryk.datastore.rocksdb.processors.helpers.historicUniquePrefix
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfExact
import maryk.datastore.rocksdb.processors.readTransactionIntoValuesWithMetaDataPrepared
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.WriteBatch
import maryk.rocksdb.WriteOptions

internal val FramedHistoricUniqueReadyKey = "maryk.history/framed-unique-ready".encodeToByteArray()

/** Only called while opening under RocksDB's exclusive lock, before requests are served. */
internal fun RocksDBDataStore.rebuildHistoricUniqueIndex(model: IsRootDataModel, families: HistoricTableColumnFamilies) {
    val target = families.historic.unique
    // An interrupted rebuild always clears its unpublished output and replays from the source.
    WriteOptions().use { options ->
        DBIterator(db.newIterator(target, maintenanceReadOptions)).use { iterator ->
            iterator.seekToFirst()
            while (iterator.isValid()) {
                WriteBatch().use { batch ->
                    repeat(512) {
                        if (iterator.isValid()) {
                            batch.delete(target, iterator.key())
                            iterator.next()
                        }
                    }
                    db.write(options, batch)
                }
            }
        }

        if (model.mayContainUniqueValues()) stageOwnershipEvents(model, families, options)
        publishOwnershipEvents(model, target, options)
    }
}

private fun RocksDBDataStore.stageOwnershipEvents(
    model: IsRootDataModel,
    families: HistoricTableColumnFamilies,
    options: WriteOptions,
) {
    val target = families.historic.unique
    DBIterator(db.newIterator(families.table, maintenanceReadOptions)).use { currentRows ->
        DBIterator(db.newIterator(families.keys, maintenanceReadOptions)).use { keys ->
            DBIterator(db.newIterator(families.historic.table, maintenanceReadOptions)).use { history ->
                DBIterator(db.newIterator(families.historic.table, maintenanceReadOptions)).use { snapshots ->
                    keys.seekToFirst()
                    while (keys.isValid()) {
                        val bytes = keys.key()
                        if (bytes.size != model.Meta.keyByteSize) {
                            keys.next()
                            continue
                        }
                        val key = Key<IsRootDataModel>(bytes)
                        val creation = keys.value().readVersionBytesIfExact()
                            ?: throw MigrationException("Invalid record creation metadata for ${model.Meta.name}/$key")
                        val latest = db.get(families.table, key.bytes + LAST_VERSION_INDICATOR)?.readVersionBytesIfExact()
                            ?: throw MigrationException("Missing latest record revision for ${model.Meta.name}/$key")
                        history.seek(key.bytes)
                        if (!history.isValid() || !history.key().contentEquals(key.bytes) ||
                            history.value().readVersionBytesIfExact() != creation
                        ) throw MigrationException("Missing primary creation history for ${model.Meta.name}/$key")

                        val retainedVersions = sortedSetOfVersions(history, key, creation, latest, model)
                        // Replication can advance the latest revision without writing a property cell.
                        val versions = if (retainedVersions.last() == latest) retainedVersions else retainedVersions + latest
                        var previous = emptySet<Bytes>()
                        val owner = historicUniqueOwner(key.bytes)
                        for (version in versions) {
                            snapshots.seek(key.bytes)
                            val record = model.readTransactionIntoValuesWithMetaDataPrepared(
                                snapshots, this, creation, families, key, null, version, null,
                            ) { _, _, read -> read() }
                                ?: throw MigrationException("Could not read primary history for ${model.Meta.name}/$key at $version")
                            if (version == latest) {
                                currentRows.seek(key.bytes)
                                val current = model.readTransactionIntoValuesWithMetaDataPrepared(
                                    currentRows, this, creation, families, key, null, null, null,
                                ) { _, _, read -> read() }
                                if (current == null || record.isDeleted != current.isDeleted || record.values != current.values) {
                                    throw MigrationException("Primary history diverges from the current record for ${model.Meta.name}/$key")
                                }
                            }
                            val next = buildSet {
                                if (!record.isDeleted) record.values.writeToStorage { type, reference, definition, value ->
                                    if (type == Value && definition is IsComparableDefinition<*, *> && definition.unique) {
                                        val encoded = Value.castDefinition(definition).toStorageBytes(value, TypeIndicator.NoTypeIndicator.byte)
                                        val token = mapUniqueValueBytes(families.modelId, reference, encoded)
                                        add(Bytes(historicUniquePrefix(reference, token)))
                                    }
                                }
                            }
                            if (previous != next) {
                                val versionBytes = encodeHistoricUniqueRevision(version)
                                WriteBatch().use { batch ->
                                    for (prefix in previous - next) {
                                        val event = historicUniqueKey(prefix.bytes, versionBytes)
                                        batch.put(target, event + HistoricUniqueRelease + key.bytes, byteArrayOf())
                                    }
                                    for (prefix in next - previous) {
                                        val event = historicUniqueKey(prefix.bytes, versionBytes)
                                        batch.put(target, event + owner, byteArrayOf())
                                    }
                                    db.write(options, batch)
                                }
                            }
                            previous = next
                        }
                        keys.next()
                    }
                }
            }
        }
    }
}

/** Collapses each complete revision in chronological order and detects overlapping owners. */
private fun RocksDBDataStore.publishOwnershipEvents(
    model: IsRootDataModel,
    target: ColumnFamilyHandle,
    options: WriteOptions,
) {
    val ownerSize = model.Meta.keyByteSize
    DBIterator(db.newIterator(target, maintenanceReadOptions)).use { iterator ->
        iterator.seekToLast()
        var previousPrefix: ByteArray? = null
        var owner: ByteArray? = null
        while (iterator.isValid()) {
            val row = iterator.key()
            val eventSize = row.size - ownerSize - 1
            val event = row.copyOf(eventSize)
            val prefix = event.copyOf(eventSize - VERSION_BYTE_SIZE)
            if (previousPrefix == null || !previousPrefix.contentEquals(prefix)) {
                owner = null
                previousPrefix = prefix
            }
            var release: ByteArray? = null
            var claim: ByteArray? = null
            WriteBatch().use { batch ->
                while (iterator.isValid()) {
                    val staged = iterator.key()
                    if (staged.size != row.size || !staged.matchesRangePart(0, event)) break
                    val eventOwner = staged.copyOfRange(eventSize + 1, staged.size)
                    if (staged[eventSize] == HISTORIC_UNIQUE_CLAIM) {
                        if (claim != null) throw MigrationException("Multiple unique claims in one revision for ${model.Meta.name}")
                        claim = eventOwner
                    } else {
                        if (release != null) throw MigrationException("Multiple unique releases in one revision for ${model.Meta.name}")
                        release = eventOwner
                    }
                    batch.delete(target, staged)
                    iterator.prev()
                }
                if (release != null) {
                    if (owner?.contentEquals(release) != true) throw MigrationException("Unique release without prior ownership for ${model.Meta.name}")
                    owner = null
                }
                if (claim != null) {
                    if (owner != null) throw MigrationException("Overlapping historical unique owners for ${model.Meta.name}")
                    owner = claim
                }
                batch.put(target, event, owner?.let(::historicUniqueOwner) ?: HistoricUniqueRelease)
                db.write(options, batch)
            }
        }
    }
}

private fun sortedSetOfVersions(
    history: DBIterator,
    key: Key<IsRootDataModel>,
    creation: ULong,
    latest: ULong,
    model: IsRootDataModel,
): List<ULong> {
    if (latest < creation) throw MigrationException("Invalid primary record lifetime for ${model.Meta.name}/$key")
    val versions = mutableSetOf(creation)
    history.next()
    while (history.isValid()) {
        val cell = history.key()
        if (!cell.matchesRangePart(0, key.bytes)) break
        if (cell.size <= key.size + VERSION_BYTE_SIZE) {
            throw MigrationException("Invalid primary history key for ${model.Meta.name}/$key")
        }
        val version = cell.readReversedVersionBytes(cell.size - VERSION_BYTE_SIZE)
        if (version !in creation..latest) {
            throw MigrationException("Primary history revision is outside the record lifetime for ${model.Meta.name}/$key")
        }
        versions.add(version)
        history.next()
    }
    return versions.sorted()
}

private fun encodeHistoricUniqueRevision(version: ULong): ByteArray =
    ByteArray(VERSION_BYTE_SIZE) { (version shr ((VERSION_BYTE_SIZE - 1 - it) * 8)).toByte() }
