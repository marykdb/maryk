package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.readVersionBytesIfPresent
import maryk.lib.recyclableByteArray
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.rocksDBNotFound

internal fun ByteArray.currentSoftDeleteFlag(valueLength: Int = size): Boolean {
    if (valueLength != VERSION_BYTE_SIZE + 1) invalidCurrentSoftDeleteLength(valueLength)
    return decodeStoredSoftDeleteFlag(this[VERSION_BYTE_SIZE])
}

private fun invalidCurrentSoftDeleteLength(length: Int): Nothing =
    throw StorageException("Invalid stored soft-delete marker length: $length")

internal fun ByteArray.currentSoftDeleteVersion(valueLength: Int = size): ULong =
    readVersionBytesIfPresent(valueLength)
        ?: throw StorageException("Missing version in stored soft-delete marker")

internal fun ByteArray.historicalSoftDeleteFlag(): Boolean {
    // Older RocksDB histories used an empty object-delete payload for a deletion.
    if (isEmpty()) return true
    if (size != 1) throw StorageException("Invalid historic soft-delete marker length: $size")
    return decodeStoredSoftDeleteFlag(this[0])
}

internal fun DBAccessor.softDeletionRevision(
    families: TableColumnFamilies, options: ReadOptions, key: ByteArray, fromVersion: ULong, toVersion: ULong?,
): ULong? {
    val upper = toVersion ?: ULong.MAX_VALUE
    if (fromVersion > upper) return null
    val qualifier = key + SOFT_DELETE_INDICATOR
    if (families is HistoricTableColumnFamilies && toVersion != null) {
        return historicalSoftDeleteState(families, options, upper, qualifier, reader = null, lower = fromVersion)
            ?.takeIf { it.isDeleted }?.version
    }
    val current = get(families.table, options, qualifier) ?: return null
    return current.currentSoftDeleteVersion().takeIf { it in fromVersion..upper && current.currentSoftDeleteFlag() }
}

/** Check if Object is soft deleted */
internal fun isSoftDeleted(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    toVersion: ULong?,
    key: ByteArray,
    keyOffset: Int = 0,
    keyLength: Int = key.size,
    historicalTableReader: HistoricalTableReader? = null,
    creationVersion: ULong? = null,
): Boolean {
    val softDeleteQualifier = ByteArray(keyLength + 1)
    key.copyInto(softDeleteQualifier, 0, keyOffset, keyOffset + keyLength)
    softDeleteQualifier[keyLength] = SOFT_DELETE_INDICATOR

    if (toVersion != null) {
        val historicalFamilies = columnFamilies as? HistoricTableColumnFamilies
            ?: throw RequestException("Cannot use toVersion on a non historic table")
        return dbAccessor.historicalSoftDeleteState(
            historicalFamilies, readOptions, toVersion, softDeleteQualifier, historicalTableReader,
            lower = creationVersion ?: 0uL,
        )?.isDeleted == true
    }

    val value = recyclableByteArray
    val size = dbAccessor.get(columnFamilies.table, readOptions, softDeleteQualifier, value)
    return size != rocksDBNotFound && value.currentSoftDeleteFlag(size)
}

internal data class HistoricalSoftDeleteState(val version: ULong, val isDeleted: Boolean)

/** The caller supplies a metadata qualifier and options pinned to the row's snapshot. */
internal fun DBAccessor.historicalSoftDeleteState(
    families: HistoricTableColumnFamilies,
    options: ReadOptions,
    upper: ULong,
    qualifier: ByteArray,
    reader: HistoricalTableReader?,
    lower: ULong = 0uL,
    skipArchivedLookup: (() -> Boolean)? = null,
): HistoricalSoftDeleteState? {
    // Older stores can have the latest marker in the current table only.
    val buffer = recyclableByteArray
    val size = get(families.table, options, qualifier, buffer)
    if (size == rocksDBNotFound && skipArchivedLookup?.invoke() == true) return null
    return mergeHistoricalSoftDeleteState(buffer, upper, lower, size) { handle ->
        if (reader != null) reader.getVersionedMetadata(qualifier, handle)
        else HistoricalTableReader(this, families, options, upper).use { it.getVersionedMetadata(qualifier, handle) }
    }
}

internal fun mergeHistoricalSoftDeleteState(
    current: ByteArray?,
    upper: ULong,
    lower: ULong,
    size: Int = current?.size ?: rocksDBNotFound,
    readArchived: ((ByteArray, ULong) -> HistoricalSoftDeleteState?) -> HistoricalSoftDeleteState?,
): HistoricalSoftDeleteState? {
    val currentRevision = if (size == rocksDBNotFound) null
        else requireNotNull(current).currentSoftDeleteVersion(size).takeIf { it in lower..upper }
    val currentFlag = if (size == VERSION_BYTE_SIZE + 1) requireNotNull(current)[VERSION_BYTE_SIZE] else null

    fun currentState() = currentRevision?.let {
        val flag = currentFlag ?: invalidCurrentSoftDeleteLength(size)
        HistoricalSoftDeleteState(it, decodeStoredSoftDeleteFlag(flag))
    }

    val archived = readArchived { bytes, version ->
        if (version < lower || currentRevision != null && version < currentRevision) null
        else HistoricalSoftDeleteState(version, bytes.historicalSoftDeleteFlag())
    } ?: return currentState()
    if (archived.version == currentRevision && archived.isDeleted != currentState()?.isDeleted) {
        throw StorageException("Conflicting soft-delete states at revision $currentRevision")
    }
    return archived
}

internal fun <DM : IsRootDataModel> ValuesWithMetaData<DM>.withHistoricalSoftDelete(
    state: HistoricalSoftDeleteState?,
): ValuesWithMetaData<DM> {
    val marker = state?.takeIf { it.version >= firstVersion }
    val deleted = marker?.isDeleted == true
    val revision = maxOf(lastVersion, marker?.version ?: firstVersion)
    return if (isDeleted == deleted && lastVersion == revision) this
    else copy(isDeleted = deleted, lastVersion = revision)
}
