package maryk.datastore.rocksdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.lib.recyclableByteArray
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.rocksDBNotFound

internal fun <DM : IsRootDataModel> addSoftDeleteChangeIfMissing(
    dbAccessor: DBAccessor,
    columnFamilies: TableColumnFamilies,
    readOptions: ReadOptions,
    key: Key<DM>,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    objectChange: DataObjectVersionedChange<DM>?,
    sortingKey: ByteArray? = null
): DataObjectVersionedChange<DM>? {
    val softDeleteQualifier = key.bytes + SOFT_DELETE_INDICATOR
    val value = recyclableByteArray
    val valueLength = dbAccessor.get(columnFamilies.table, readOptions, softDeleteQualifier, value)
    if (valueLength == rocksDBNotFound) return objectChange
    return addCurrentSoftDeleteChangeIfMissing(key, fromVersion, toVersion, maxVersions, objectChange, value, valueLength, sortingKey)
}

internal fun <DM : IsRootDataModel> addCurrentSoftDeleteChangeIfMissing(
    key: Key<DM>,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    objectChange: DataObjectVersionedChange<DM>?,
    value: ByteArray,
    valueLength: Int = value.size,
    sortingKey: ByteArray? = null,
): DataObjectVersionedChange<DM>? {
    val version = value.currentSoftDeleteVersion(valueLength)
    // A legacy current marker belongs only to its own version window.
    // In finite history, the window is the single indexed revision.
    if (version < fromVersion || (toVersion != null && version > toVersion)) return objectChange

    val isDeleted = value.currentSoftDeleteFlag(valueLength)
    val existingChanges = objectChange?.changes.orEmpty()
    val updatedChanges = addChangeVersion(
        changes = existingChanges,
        version = version,
        change = ObjectSoftDeleteChange(isDeleted)
    )
    if (toVersion == fromVersion && updatedChanges === existingChanges) return objectChange
    val retainedSoftDeleteVersions = updatedChanges.asReversed()
        .filter { versioned -> versioned.changes.any { it is ObjectSoftDeleteChange } }
        .take(maxVersions.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt())
        .mapTo(mutableSetOf()) { it.version }
    val limitedChanges = updatedChanges.mapNotNull { versioned ->
        if (versioned.version in retainedSoftDeleteVersions) versioned else {
            val remaining = versioned.changes.filterNot { it is ObjectSoftDeleteChange }
            when {
                remaining.size == versioned.changes.size -> versioned
                remaining.isEmpty() -> null
                else -> versioned.copy(changes = remaining)
            }
        }
    }
    return DataObjectVersionedChange(
        key = key,
        sortingKey = objectChange?.sortingKey ?: sortingKey?.let(::Bytes),
        changes = limitedChanges
    )
}

private fun addChangeVersion(
    changes: List<VersionedChanges>,
    version: ULong,
    change: ObjectSoftDeleteChange
): List<VersionedChanges> {
    val index = changes.indexOfFirst { it.version == version }
    if (index >= 0) {
        val existing = changes[index]
        val existingState = existing.changes.firstNotNullOfOrNull { it as? ObjectSoftDeleteChange }
        if (existingState != null) {
            if (existingState != change) throw StorageException("Conflicting soft-delete states at revision $version")
            return changes
        }
        val updated = existing.copy(changes = existing.changes + change)
        return changes.toMutableList().also { it[index] = updated }
    }

    val insertIndex = changes.binarySearch { it.version compareTo version }
    val mutable = changes.toMutableList()
    val position = if (insertIndex < 0) (insertIndex * -1) - 1 else insertIndex
    mutable.add(position, VersionedChanges(version, listOf(change)))
    return mutable
}
