package maryk.datastore.foundationdb.processors

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeSuffixUsing01
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.readCreationVersion
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.KeyValue
import maryk.foundationdb.async.CloseableAsyncIterator

internal fun <DM : IsRootDataModel> addSoftDeleteChangeIfMissing(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: Key<DM>,
    fromVersion: ULong,
    objectChange: DataObjectVersionedChange<DM>?,
    sortingKey: ByteArray? = null,
    toVersion: ULong? = null,
    maxVersions: UInt = UInt.MAX_VALUE,
    currentStateCache: HistoryReadMetadataCache? = null,
): DataObjectVersionedChange<DM>? {
    val softDeleteStates = tr.readSoftDeleteStates(tableDirs, key, fromVersion, toVersion, maxVersions, currentStateCache)
    if (softDeleteStates.isEmpty()) return objectChange

    val existingChanges = objectChange?.changes.orEmpty()
    val statesByVersion = existingChanges.flatMap { versioned ->
        versioned.changes.filterIsInstance<ObjectSoftDeleteChange>().map { versioned.version to it.isDeleted }
    }.toMap().toMutableMap()
    statesByVersion.putAll(softDeleteStates)
    val selectedStates = statesByVersion.entries.sortedByDescending { it.key }
        .take(maxVersions.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt())
    val nonDeleteChanges = existingChanges.mapNotNull { versioned ->
        val remaining = versioned.changes.filterNot { it is ObjectSoftDeleteChange }
        if (remaining.isEmpty() && versioned.changes.isNotEmpty()) null else versioned.copy(changes = remaining)
    }
    val updatedChanges = selectedStates.fold(nonDeleteChanges) { changes, (version, isDeleted) ->
        addChangeVersion(changes, version, ObjectSoftDeleteChange(isDeleted))
    }
    return DataObjectVersionedChange(
        key = key,
        sortingKey = objectChange?.sortingKey ?: sortingKey?.let(::Bytes),
        changes = updatedChanges
    )
}

private fun <DM : IsRootDataModel> Transaction.readSoftDeleteStates(
    tableDirs: IsTableDirectories,
    key: Key<DM>,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    currentStateCache: HistoryReadMetadataCache?,
): List<Pair<ULong, Boolean>> {
    if (toVersion != null && fromVersion > toVersion) return emptyList()
    val qualifier = key.bytes + SOFT_DELETE_INDICATOR
    val states = mutableListOf<Pair<ULong, Boolean>>()
    if (tableDirs is HistoricTableDirectories) {
        val prefix = packKey(
            tableDirs.historicTablePrefix,
            encodeZeroFreeSuffixUsing01(qualifier, key.size),
        )
        val requestedVersion = (toVersion ?: ULong.MAX_VALUE).toReversedVersionBytes()
        if (toVersion == fromVersion) {
            val value = get(packKey(prefix, byteArrayOf(0), requestedVersion)).awaitResult()
            if (value != null) states += fromVersion to value.requireHistoricSoftDeleteFlag()
        } else {
            val iterator = getRange(Range(
                packKey(prefix, byteArrayOf(0), requestedVersion),
                packKey(prefix, byteArrayOf(1)),
            )).iterator()
            try {
                while (iterator.hasNext()) {
                    val entry = iterator.nextBlocking()
                    val versionOffset = prefix.size + 1
                    if (entry.key.size != versionOffset + VERSION_BYTE_SIZE || entry.key[prefix.size] != 0.toByte()) continue
                    val version = entry.key.readReversedVersionBytes(versionOffset)
                    if (version < fromVersion) break
                    states += version to entry.value.requireHistoricSoftDeleteFlag()
                    if (states.size.toUInt() >= maxVersions) break
                }
            } finally {
                if (iterator is CloseableAsyncIterator<KeyValue>) iterator.close() else iterator.cancel()
            }
        }
    }
    // Older stores may have a current marker without the matching historic row.
    // Its own timestamp must fit the requested snapshot; never project a later
    // delete or undelete into an earlier snapshot.
    val current = if (currentStateCache == null) readCurrentSoftDeleteMarker(tableDirs, key) else currentStateCache.currentDeletionMarker(this, key)
    if (current != null) {
        val version = current.currentSoftDeleteVersion()
        if (version >= fromVersion && (toVersion == null || version <= toVersion)) {
            val isDeleted = current.requireCurrentSoftDeleteFlag()
            val archived = states.firstOrNull { it.first == version }
            if (archived == null) states += version to isDeleted
            else if (archived.second != isDeleted) throw StorageException("Conflicting soft-delete states at revision $version")
        }
    }
    return states
}

internal fun <DM : IsRootDataModel> Transaction.softDeletionRevision(
    directories: IsTableDirectories, key: Key<DM>, fromVersion: ULong, toVersion: ULong?,
): ULong? = readSoftDeleteStates(directories, key, fromVersion, toVersion, 1u, currentStateCache = null)
    .maxByOrNull { it.first }?.takeIf { it.second }?.first

/** A pinned history query retains at most eight keys for each kind of record metadata. */
internal class HistoryReadMetadataCache(private val tableDirs: HistoricTableDirectories) {
    private val markers = mutableMapOf<Bytes, ByteArray?>()
    private val creations = mutableMapOf<Bytes, ULong?>()

    /** The creation marker is snapshot metadata; each event still checks its own visibility. */
    fun creationVersion(transaction: Transaction, key: Key<*>, eventVersion: ULong): ULong? {
        if (!creations.containsKey(key)) {
            if (creations.size == 8) creations.clear()
            creations[key] = transaction.readCreationVersion(tableDirs, key.bytes, ULong.MAX_VALUE)
        }
        return creations[key]?.takeIf { it <= eventVersion }
    }

    fun currentDeletionMarker(transaction: Transaction, key: Key<*>): ByteArray? {
        if (!markers.containsKey(key)) {
            if (markers.size == 8) markers.clear()
            markers[key] = transaction.readCurrentSoftDeleteMarker(tableDirs, key)
        }
        return markers[key]
    }
}

private fun Transaction.readCurrentSoftDeleteMarker(tableDirs: IsTableDirectories, key: Key<*>): ByteArray? =
    get(packKey(tableDirs.tablePrefix, key.bytes + SOFT_DELETE_INDICATOR)).awaitResult()

private fun addChangeVersion(
    changes: List<VersionedChanges>,
    version: ULong,
    change: ObjectSoftDeleteChange
): List<VersionedChanges> {
    val index = changes.indexOfFirst { it.version == version }
    if (index >= 0) {
        val existing = changes[index]
        if (existing.changes.any { it is ObjectSoftDeleteChange }) return changes
        val updated = existing.copy(changes = existing.changes + change)
        return changes.toMutableList().also { it[index] = updated }
    }

    val insertIndex = changes.binarySearch { it.version compareTo version }
    val mutable = changes.toMutableList()
    val position = if (insertIndex < 0) (insertIndex * -1) - 1 else insertIndex
    mutable.add(position, VersionedChanges(version, listOf(change)))
    return mutable
}
