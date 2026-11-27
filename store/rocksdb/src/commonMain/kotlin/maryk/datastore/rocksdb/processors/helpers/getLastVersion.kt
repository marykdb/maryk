package maryk.datastore.rocksdb.processors.helpers

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.lib.recyclableByteArray
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.rocksDBNotFound

/**
 * Get last version for given key to compare with. Object should exist, or it throws an exception.
 */
internal fun <DM : IsRootDataModel> getLastVersion(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    key: Key<DM>,
    creationVersion: ULong,
): ULong {
    val latestKey = key.bytes + LAST_VERSION_INDICATOR
    val valueLength = dbAccessor.get(columnFamilies.table, readOptions, latestKey, recyclableByteArray)

    if (valueLength == rocksDBNotFound) {
        throw StorageException("Latest version is missing for $key")
    }

    return recyclableByteArray.requireStoredLatestVersion(key, creationVersion, valueLength)
}

internal fun ByteArray.requireStoredLatestVersion(
    key: Key<*>,
    creationVersion: ULong,
    valueLength: Int = size,
): ULong {
    val latestVersion = readVersionBytesIfExact(valueLength)
        ?: throw StorageException("Invalid stored latest version for $key: $valueLength bytes")
    if (latestVersion < creationVersion) {
        throw StorageException("Stored latest version $latestVersion precedes creation version $creationVersion for $key")
    }
    return latestVersion
}
