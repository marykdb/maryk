package maryk.datastore.foundationdb.processors.helpers

import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Key
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.foundationdb.Transaction

internal fun ByteArray.readHLCTimestampIfPresent(offset: Int = 0): ULong? {
    return if (offset >= 0 && size - offset >= VERSION_BYTE_SIZE) {
        HLC.fromStorageBytes(this, offset, VERSION_BYTE_SIZE).timestamp
    } else {
        null
    }
}

internal fun ByteArray.readHLCTimestampIfExact(offset: Int = 0): ULong? {
    return if (offset >= 0 && size - offset == VERSION_BYTE_SIZE) {
        HLC.fromStorageBytes(this, offset, VERSION_BYTE_SIZE).timestamp
    } else {
        null
    }
}

internal fun ByteArray?.requireStoredLatestVersion(key: Key<*>, creationVersion: ULong): ULong {
    val latestVersion = this?.readHLCTimestampIfExact()
        ?: throw StorageException("Missing or invalid stored latest version for $key")
    if (latestVersion < creationVersion) {
        throw StorageException("Stored latest version $latestVersion precedes creation version $creationVersion for $key")
    }
    return latestVersion
}

/** Read last stored version timestamp for a key. Returns 0u if absent. */
internal fun getLastVersion(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: Key<*>
): ULong {
    val latest = tr.get(packKey(tableDirs.tablePrefix, key.bytes)).awaitResult() ?: return 0u
    if (latest.size != VERSION_BYTE_SIZE) {
        throw StorageException("Invalid stored latest version: ${latest.size} bytes")
    }
    return HLC.fromStorageBytes(latest).timestamp
}

internal fun ByteArray.readReplicationTombstoneVersion(): ULong =
    readHLCTimestampIfExact() ?: throw StorageException("Invalid FoundationDB replication tombstone version")
