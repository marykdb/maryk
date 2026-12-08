package maryk.datastore.indexeddb.processors

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.emptyValues
import maryk.core.models.key
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.change
import maryk.datastore.indexeddb.IndexedDbByteStore
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.IndexedDbHistoryLogEvidence
import maryk.datastore.indexeddb.IndexedDbPreparedHistoryPage
import maryk.datastore.indexeddb.createObjectRowKeyPrefix
import maryk.datastore.indexeddb.decryptSelectedStorageRows
import maryk.datastore.indexeddb.decodeStorageRowsToValues
import maryk.datastore.indexeddb.firstRowOfSize
import maryk.datastore.indexeddb.getAllKeys
import maryk.datastore.indexeddb.getBatch
import maryk.datastore.indexeddb.scanInBatches
import maryk.datastore.indexeddb.decodeRecordMeta
import maryk.datastore.shared.updates.projectedMapParents
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart



internal suspend fun IndexedDbByteStore.scanObjectScopedRows(
    storeName: String,
    keyBytes: ByteArray,
): List<Pair<ByteArray, ByteArray>> {
    val rowKeyPrefix = createObjectRowKeyPrefix(keyBytes)
    return scan(
        storeName = storeName,
        startKey = rowKeyPrefix,
        endKey = keyPrefixUpperBound(rowKeyPrefix),
        includeEnd = false,
    ).filter { (rowKey, _) ->
        rowKey.matchesRangePart(0, rowKeyPrefix, sourceLength = rowKey.size, length = rowKeyPrefix.size)
    }
}

/** Keep revisions outside the requested interval out of the native cursor result. */
internal suspend fun IndexedDbByteStore.scanChangeLogRows(
    storeName: String, key: ByteArray, fromVersion: ULong, toVersion: ULong?,
): List<Pair<ByteArray, ByteArray>> {
    if (toVersion != null && fromVersion > toVersion) return emptyList()
    return scan(
        storeName,
        startKey = createChangeLogRowKey(key, fromVersion),
        endKey = createChangeLogRowKey(key, toVersion ?: ULong.MAX_VALUE),
    )
}

internal suspend fun IndexedDbDataStore.shortHistoryLogWindows(
    modelId: UInt, fromVersion: ULong, keys: List<ByteArray>,
): List<IndexedDbHistoryLogEvidence?>? {
    if (keys.isEmpty()) return emptyList()
    val reader = historyLogEvidenceReader() ?: return null
    return reader.readShortHistoryLogWindows(modelId, keys,
        keys.map { createChangeLogRowKey(it, fromVersion) },
        keys.map { createChangeLogRowKey(it, ULong.MAX_VALUE) },
    )
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.readChangeLog(
    dataModel: DM,
    record: ValuesWithMetaData<DM>,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    select: RootPropRefGraph<DM>?,
    preserveCreationValues: Boolean = false,
    firstPage: IndexedDbPreparedHistoryPage? = null,
    shortLog: IndexedDbHistoryLogEvidence? = null,
): List<VersionedChanges> {
    val modelId = getDataModelId(dataModel)
    val keyBytes = record.key.bytes
    val historicTableStoreName = "ht:$modelId".takeIf { keepAllVersions }
    val creationChanges = mutableListOf<VersionedChanges>()
    val nonCreationChanges = mutableListOf<VersionedChanges>()
    var foundLastVersion = false
    fun inWindow(version: ULong) = version >= fromVersion && (toVersion == null || version <= toVersion)

    suspend fun readCreation(version: ULong): ValuesWithMetaData<DM>? {
        val snapshot = if (historicTableStoreName == null) record else readHistoricRecordDecrypted(
            byteStore, dataModel, historicTableStoreName, keyBytes, version, select, requireExactVersion = true,
        )
        return snapshot?.takeIf { it.firstVersion == version && it.lastVersion == version }
    }

    val changeStore = "c:$modelId"
    val changeRowSize = createObjectRowKeyPrefix(keyBytes).size + ULong.SIZE_BYTES
    val loggedVersions = HashSet<ULong>()

    suspend fun processRows(
        rows: List<Pair<ByteArray, ByteArray>>, indexCopies: List<ByteArray?>? = null,
    ) {
        if (keepAllVersions && keepUpdateHistoryIndex) {
            // Compare these candidates before projection can hide a conflicting change.
            val entries = rows.indices.asSequence().filter { index ->
                val row = rows[index].first
                row.size == changeRowSize && inWindow(row.readTrailingVersion())
            }
            for (batch in entries.chunked(128)) {
                val indexed = if (indexCopies != null) batch.map { indexCopies[it] } else {
                    byteStore.getBatch("uh:$modelId", batch.map { position ->
                        createUpdateHistoryRowKey(rows[position].first.readTrailingVersion(), keyBytes)
                    })
                }
                for ((index, copy) in indexed.withIndex()) {
                    val (row, payload) = rows[batch[index]]
                    val version = row.readTrailingVersion()
                    if (copy == null) {
                        // A surviving change can still be returned when the snapshot is gone.
                        // If there is a snapshot, it must agree before this change is exposed.
                        validateHistoryPayloadAgainstSnapshots(byteStore, modelId, keyBytes, version, payload, requireSnapshot = false)
                        continue
                    }
                    if (copy.isHardDeleteTombstone()) {
                        // A live revision can survive a bad deletion marker. Require
                        // its change log to reproduce the independently retained snapshot.
                        validateHistoryPayloadAgainstSnapshots(byteStore, modelId, keyBytes, version, payload)
                        continue
                    }
                    if (version == record.firstVersion &&
                        (copy.isUnserializableChangeLogMarker() || payload.isUnserializableChangeLogMarker())
                    ) continue
                    if (!sameHistoryPayload(modelId, keyBytes, version, copy, payload)) {
                        throw StorageException("IndexedDB change log conflicts with the update-history index for ${record.key} at version $version")
                    }
                }
            }
        }
        for ((rowKey, rowValue) in rows) {
            if (rowKey.size != changeRowSize) continue
            val version = rowKey.readTrailingVersion()
            if (!inWindow(version)) continue
            if (historicTableStoreName != null) loggedVersions += version
            if (version == record.lastVersion) foundLastVersion = true
            if (rowValue.isUnserializableChangeLogMarker()) {
                val reconstructableRecord = readCreation(version)
                    ?: throw RequestException(
                        "Cannot reconstruct IndexedDB change-log marker for ${dataModel.Meta.name} " +
                            "at version $version without an exact stored snapshot"
                    )
                creationChanges += reconstructableRecord.toCreationChanges(fromVersion, toVersion, select)
                continue
            }

            val payload = sensitiveFields.decryptChangeLogPayloadIfNeeded(modelId, keyBytes, version, rowValue)
            val decoded = decodeStoredVersionedChange(dataModel, payload, keyBytes, version)
            val versionedChanges = decoded.changes.single()
            if (historicTableStoreName != null) versionedChanges.checkCreationRevision(record.key, record.firstVersion)
            val filteredChanges = if (historicTableStoreName == null || select == null) {
                versionedChanges.changes.mapNotNull { if (select == null) it else it.filterWithSelect(select) }
            } else {
                versionedChanges.changes.projectHistoryChanges(select, version) { boundary, exact ->
                    readHistoricRecordDecrypted(
                        byteStore, dataModel, historicTableStoreName, keyBytes, boundary, select, exact,
                    )
                }
            }
            if (filteredChanges.isEmpty() && (select != null || versionedChanges.changes.isNotEmpty())) continue

            val filtered = versionedChanges.copy(changes = filteredChanges)
            if (ObjectCreate in filteredChanges) {
                creationChanges += filtered
            } else {
                nonCreationChanges += filtered
            }
        }
    }

    if (historicTableStoreName == null) {
        processRows(byteStore.scanChangeLogRows(changeStore, keyBytes, fromVersion, toVersion))
    } else {
        // Read the newest candidates first. One extra match tells us whether the
        // creation projection needs to omit values also present in returned changes.
        val lookahead = maxVersions + 1u
        val batchSize = if (select == null) minOf(lookahead, 128u) else maxOf(lookahead, 16u).coerceAtMost(128u)
        val start = createChangeLogRowKey(keyBytes, fromVersion)
        var end = createChangeLogRowKey(keyBytes, toVersion ?: ULong.MAX_VALUE)
        var includeEnd = true
        val evidenceReader = if (keepUpdateHistoryIndex && inWindow(fromVersion)) historyLogEvidenceReader() else null
        var prepared = firstPage?.changes ?: shortLog?.rows
        var copies = firstPage?.indexedCopies ?: shortLog?.copies
        // A short native opening page already covers the full requested range.
        // Its opening data revision is checked again before the response is published.
        val completePreparedRange = shortLog != null || firstPage != null && firstPage.changes.size.toUInt() < batchSize
        while (nonCreationChanges.size.toUInt() < lookahead) {
            val evidence = if (prepared == null && (start < end || includeEnd && start.contentEquals(end))) {
                evidenceReader?.readHistoryLogEvidence(modelId, keyBytes, start, end, includeEnd, batchSize.toInt())
            } else null
            val batch = prepared ?: evidence?.rows ?: byteStore.scan(
                changeStore, startKey = start, endKey = end, includeEnd = includeEnd, reverse = true, limit = batchSize,
            )
            processRows(batch, copies ?: evidence?.copies)
            prepared = null
            copies = null
            if (batch.size.toUInt() < batchSize) break
            end = batch.last().first
            includeEnd = false
        }

        if (!completePreparedRange && inWindow(record.firstVersion) && record.firstVersion !in loggedVersions) {
            val row = createChangeLogRowKey(keyBytes, record.firstVersion)
            byteStore.get(changeStore, row)?.let { processRows(listOf(row to it)) }
        }
        nonCreationChanges.reverse()
    }

    if (historicTableStoreName != null) {
        if (record.lastVersion != record.firstVersion && inWindow(record.lastVersion) && !foundLastVersion) {
            throw StorageException("IndexedDB change log for ${record.key} is missing revision ${record.lastVersion}")
        }
        if (inWindow(record.firstVersion) && creationChanges.isEmpty()) {
            val creation = readCreation(record.firstVersion)
                ?: throw StorageException("IndexedDB history for ${record.key} is missing its creation at revision ${record.firstVersion}")
            creationChanges += creation.toCreationChanges(fromVersion, toVersion, select)
        }
    }

    val limitedNonCreationChanges = if (maxVersions >= nonCreationChanges.size.toUInt()) {
        nonCreationChanges
    } else {
        nonCreationChanges.takeLast(maxVersions.toInt())
    }

    if (historicTableStoreName != null && maxVersions > 0u) {
        // Missing changes can affect projection and limits, so include all snapshots back
        // to the oldest returned revision, or the request bound if the page was short.
        val oldestReturned = limitedNonCreationChanges.firstOrNull()?.version
            ?.takeIf { limitedNonCreationChanges.size.toUInt() == maxVersions }
        val lower = maxOf(oldestReturned ?: fromVersion, record.firstVersion)
        val upper = minOf(record.lastVersion, toVersion ?: ULong.MAX_VALUE)
        // The head-only case was already checked against the record above.
        if (lower < upper) {
            val start = createHistoricSnapshotRowKey(keyBytes, upper)
            val end = createHistoricSnapshotRowKey(keyBytes, lower)
            val snapshots = firstPage?.completeSnapshotKeys?.filter { it >= start && it <= end }
                ?: byteStore.getAllKeys(historicTableStoreName, startKey = start, endKey = end)
            for (row in snapshots) {
                if (row.size != changeRowSize) continue
                val version = row.readTrailingInvertedVersion()
                if (version != record.firstVersion && version !in loggedVersions) {
                    throw StorageException("IndexedDB change log for ${record.key} is missing revision $version")
                }
            }
        }
    }

    if (preserveCreationValues ||
        historicTableStoreName != null && maxVersions > 1u && nonCreationChanges.size == limitedNonCreationChanges.size
    ) return creationChanges + limitedNonCreationChanges

    val laterChangedReferences = limitedNonCreationChanges.flatMapTo(mutableSetOf()) { versionedChanges ->
        versionedChanges.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs.map { pair -> pair.reference } }
    }
    val returnedCreationChanges = if (limitedNonCreationChanges.isEmpty() || laterChangedReferences.isEmpty()) {
        creationChanges
    } else {
        creationChanges.map { versionedChanges ->
            versionedChanges.copy(
                changes = versionedChanges.changes.mapNotNull { change ->
                    when (change) {
                        is Change -> change.referenceValuePairs
                            .filterNot { it.reference in laterChangedReferences }
                            .takeIf { it.isNotEmpty() }
                            ?.let { Change(*it.toTypedArray()) }
                        else -> change
                    }
                }
            )
        }.filter { it.changes.isNotEmpty() }
    }

    return returnedCreationChanges + limitedNonCreationChanges
}

/** Preserve map presence when a hidden entry creates or recreates a container at this revision. */
internal suspend fun <DM : IsRootDataModel> List<IsChange>.projectHistoryChanges(
    select: RootPropRefGraph<DM>,
    version: ULong,
    readSnapshot: suspend (boundary: ULong, exact: Boolean) -> ValuesWithMetaData<DM>?,
): List<IsChange> {
    val filtered = mapNotNull { it.filterWithSelect(select) }
    val parents = projectedMapParents(select).distinct().toList()
    if (parents.isEmpty()) return filtered
    val after = readSnapshot(version, true)
        ?: throw StorageException("IndexedDB projected change is missing its snapshot at version $version")
    val assignedReferences: Set<AnyPropertyReference> = filtered.asSequence().filterIsInstance<Change>()
        .flatMap { it.referenceValuePairs.asSequence() }.map { it.reference }.toSet()
    val assignedParents = parents.filterTo(mutableSetOf()) { parent ->
        assignedReferences.isNotEmpty() && parent.unwrap().any { it in assignedReferences }
    }
    val before = if (version > after.firstVersion && assignedParents.size < parents.size) {
        readSnapshot(version - 1uL, false)?.takeIf { it.firstVersion == after.firstVersion }
    } else null
    val restored = parents.mapNotNull { parent ->
        @Suppress("UNCHECKED_CAST")
        val map = parent as IsPropertyReference<Map<Any, Any>, IsMapDefinition<Any, Any, *>, *>
        val selectedMap = after.values[map] ?: return@mapNotNull null
        // The retained assignments can clear a map that existed before the revision.
        if (parent in assignedParents || before?.values?.get(map) == null) map with selectedMap else null
    }
    return if (restored.isEmpty()) filtered else filtered + Change(*restored.toTypedArray())
}

/** The target is part of the scoped cleanup key. Never follow a separate value as a pointer. */
internal suspend fun IndexedDbByteStore.historicCleanupRowsForKey(
    storeName: String,
    keyBytes: ByteArray,
): List<Pair<ByteArray, ByteArray>> {
    val scopeSize = createObjectRowKeyPrefix(keyBytes).size
    return scanObjectScopedRows(storeName, keyBytes).map { (rowKey, _) ->
        rowKey to rowKey.copyOfRange(scopeSize, rowKey.size)
    }
}

internal suspend fun <DM : IsRootDataModel> IndexedDbByteStore.readHistoricRecord(
    dataModel: DM,
    storeName: String,
    keyBytes: ByteArray,
    toVersion: ULong,
    select: RootPropRefGraph<DM>?,
    requireExactVersion: Boolean = false,
    decryptValue: suspend (ByteArray, ByteArray) -> ByteArray = { _, value -> value },
): ValuesWithMetaData<DM>? {
    val snapshot = if (requireExactVersion) {
        val rowKey = createHistoricSnapshotRowKey(keyBytes, toVersion)
        get(storeName, rowKey)?.also { checkSnapshotRevision(rowKey, it) }
    } else readHistoricSnapshotBytes(storeName, keyBytes, toVersion)
    return snapshot?.let { decodeHistoricRecord(dataModel, keyBytes, it, select, decryptValue) }
}

internal suspend fun <DM : IsRootDataModel> decodeHistoricRecord(
    dataModel: DM,
    keyBytes: ByteArray,
    value: ByteArray,
    select: RootPropRefGraph<DM>?,
    decryptValue: suspend (ByteArray, ByteArray) -> ByteArray,
): ValuesWithMetaData<DM> {
    val (meta, storageRows) = decodeSelectedSnapshot(dataModel, value, select)
    val values = decodeStorageRowsToValues(
        dataModel,
        decryptSelectedStorageRows(dataModel, storageRows, null, decryptValue),
        select,
    )
        ?: dataModel.emptyValues()

    return ValuesWithMetaData(
        key = dataModel.key(keyBytes),
        values = values,
        firstVersion = meta.firstVersion,
        lastVersion = meta.lastVersion,
        isDeleted = meta.isDeleted,
    )
}

internal fun checkSnapshotRevision(rowKey: ByteArray, value: ByteArray) {
    if (value.size < 17) throw StorageException("Invalid IndexedDB historic snapshot metadata")
    val meta = decodeRecordMeta(value)
    if (meta.lastVersion != rowKey.readTrailingInvertedVersion() || meta.firstVersion > meta.lastVersion) {
        throw StorageException("IndexedDB historic snapshot metadata does not match its stored revision")
    }
}

/** Resolve a canonical snapshot before any logical read or filter limit. */
internal suspend fun IndexedDbByteStore.readHistoricSnapshotBytes(
    storeName: String,
    keyBytes: ByteArray,
    toVersion: ULong,
): ByteArray? {
    val rowKeyPrefix = createObjectRowKeyPrefix(keyBytes)
    val (rowKey, snapshot) = firstRowOfSize(
        storeName, rowKeyPrefix.size + ULong.SIZE_BYTES,
        createHistoricSnapshotRowKey(keyBytes, toVersion), keyPrefixUpperBound(rowKeyPrefix),
    ) ?: return null
    checkSnapshotRevision(rowKey, snapshot)
    return snapshot
}

internal suspend fun IndexedDbByteStore.readHistoricUniqueKey(
    storeName: String,
    uniqueKey: ByteArray,
    toVersion: ULong,
    ownerKeySize: Int,
): ByteArray? {
    return firstRowOfSize(
        storeName, uniqueKey.size + ULong.SIZE_BYTES,
        createHistoricVersionedRowKey(uniqueKey, toVersion), keyPrefixUpperBound(uniqueKey),
        acceptValue = { it.isEmpty() || it.size == ownerKeySize },
    )?.second?.takeUnless { it.isEmpty() }
}

internal suspend fun IndexedDbByteStore.readHistoricIndexRows(
    storeName: String,
    startKey: ByteArray,
    endKey: ByteArray,
    includeEnd: Boolean,
    toVersion: ULong,
    reverse: Boolean,
): List<Pair<ByteArray, ByteArray>> {
    val latestByBaseKey = mutableMapOf<Bytes, Pair<ULong, ByteArray>>()

    scanInBatches(
        storeName = storeName,
        startKey = startKey,
        endKey = endKey,
        includeEnd = includeEnd,
        targetLimit = UInt.MAX_VALUE,
    ) { rowKey, rowValue ->
        if (rowKey.size < ULong.SIZE_BYTES) return@scanInBatches true
        if (!rowValue.isHistoricIndexMarker()) return@scanInBatches true
        val baseKey = rowKey.copyOfRange(0, rowKey.size - ULong.SIZE_BYTES)
        val version = rowKey.readTrailingInvertedVersion()
        if (version > toVersion) return@scanInBatches true

        val mapKey = Bytes(baseKey)
        val current = latestByBaseKey[mapKey]
        if (current == null || version > current.first) {
            latestByBaseKey[mapKey] = version to rowValue
        }
        true
    }

    val activeRows = mutableListOf<Pair<ByteArray, ByteArray>>()
    for ((key, visible) in latestByBaseKey) {
        if (visible.second[0] == 1.toByte()) activeRows += key.bytes to visible.second
    }
    activeRows.sortWith { first, second -> first.first compareTo second.first }

    return if (reverse) activeRows.asReversed() else activeRows
}

/** Equal-width qualifiers are contiguous, with each qualifier's newest revision first. */
internal suspend fun IndexedDbByteStore.forEachHistoricIndexRowOfSize(
    storeName: String,
    startKey: ByteArray,
    endKey: ByteArray,
    baseKeySize: Int,
    toVersion: ULong,
    firstBatchSize: UInt,
    process: suspend (ByteArray) -> Boolean,
) {
    var settledKey: ByteArray? = null
    scanInBatches(
        storeName = storeName,
        startKey = startKey,
        endKey = endKey,
        includeEnd = false,
        targetLimit = UInt.MAX_VALUE,
        firstBatchSize = firstBatchSize,
    ) { rowKey, marker ->
        if (rowKey.size != baseKeySize + ULong.SIZE_BYTES || !marker.isHistoricIndexMarker()) return@scanInBatches true
        if (settledKey?.let { rowKey.matchesRangePart(0, it) } == true) return@scanInBatches true
        if (rowKey.readTrailingInvertedVersion() > toVersion) return@scanInBatches true
        val baseKey = rowKey.copyOfRange(0, baseKeySize)
        settledKey = baseKey
        marker[0] != 1.toByte() || process(baseKey)
    }
}

internal fun ByteArray.isHistoricIndexMarker(): Boolean =
    size == 1 && (this[0] == 0.toByte() || this[0] == 1.toByte())
