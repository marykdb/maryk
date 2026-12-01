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
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.lib.recyclableByteArray
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.rocksDBNotFound

internal fun ByteArray.currentSoftDeleteFlag(valueLength: Int = size): Boolean {
    if (valueLength != VERSION_BYTE_SIZE + 1) {
        throw StorageException("Invalid stored soft-delete marker length: $valueLength")
    }
    return decodeStoredSoftDeleteFlag(this[VERSION_BYTE_SIZE])
}

internal fun DBAccessor.softDeletionRevision(
    families: TableColumnFamilies, options: ReadOptions, key: ByteArray, fromVersion: ULong, toVersion: ULong?,
): ULong? {
    val upper = toVersion ?: ULong.MAX_VALUE
    if (fromVersion > upper) return null
    val qualifier = key + SOFT_DELETE_INDICATOR
    val current = get(families.table, options, qualifier)
    if (current != null) {
        val deleted = current.currentSoftDeleteFlag()
        val version = current.readVersionBytes()
        if (version <= upper) {
            return version.takeIf { it >= fromVersion && deleted }
        }
    }
    if (families !is HistoricTableColumnFamilies || toVersion == null) return null
    return getIterator(options, families.historic.table).use { iterator ->
        iterator.seek(qualifier + upper.toReversedVersionBytes())
        while (iterator.isValid()) {
            val row = iterator.key()
            if (!row.matchesRangePart(0, qualifier)) break
            if (row.size == qualifier.size + ULong.SIZE_BYTES) {
                val version = row.readReversedVersionBytes(qualifier.size)
                val flag = iterator.value().singleOrNull() ?: return@use null
                return@use version.takeIf { it >= fromVersion && decodeStoredSoftDeleteFlag(flag) }
            }
            iterator.next()
        }
        null
    }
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
    historicalTableReader: HistoricalTableReader? = null
): Boolean {
    val softDeleteQualifier = ByteArray(keyLength + 1)
    key.copyInto(softDeleteQualifier, 0, keyOffset, keyOffset + keyLength)
    softDeleteQualifier[keyLength] = SOFT_DELETE_INDICATOR

    if (toVersion != null) {
        val historicalFamilies = columnFamilies as? HistoricTableColumnFamilies
            ?: throw RequestException("Cannot use toVersion on a non historic table")
        return dbAccessor.historicalSoftDeleteState(
            historicalFamilies, readOptions, toVersion, softDeleteQualifier, historicalTableReader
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
): HistoricalSoftDeleteState? {
    // Older stores can have the latest marker in the current table only.
    val buffer = recyclableByteArray
    val size = get(families.table, options, qualifier, buffer)
    if (size != rocksDBNotFound) {
        val deleted = buffer.currentSoftDeleteFlag(size)
        val version = buffer.readVersionBytes()
        if (version <= upper) {
            return HistoricalSoftDeleteState(version, deleted)
        }
    }

    fun read(historic: HistoricalTableReader) = historic.getVersionedValue(qualifier) { bytes, version ->
        bytes.singleOrNull()?.let { HistoricalSoftDeleteState(version, decodeStoredSoftDeleteFlag(it)) }
    }
    return if (reader != null) read(reader)
    else HistoricalTableReader(this, families, options, upper).use(::read)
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
