package maryk.datastore.test

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Version
import maryk.core.properties.types.Bytes
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreRestoreResult
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupReader
import maryk.datastore.shared.SecondaryIndexMaintenance
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.backupState
import maryk.datastore.shared.restore
import maryk.datastore.shared.restoreState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private object CollectionKeyIndexRecord : RootDataModel<CollectionKeyIndexRecord>(
    indexes = { listOf(CollectionKeyIndexRecord.ref { entries.anyKey() }) },
) {
    val entries by map(1u, keyDefinition = StringDefinition(), valueDefinition = ListDefinition(valueDefinition = StringDefinition()))
}

private object CurrentIndexAuditRecord : RootDataModel<CurrentIndexAuditRecord>(
    indexes = {
        listOf(
            CurrentIndexAuditRecord.label.ref(),
            AnyOf("labels", CurrentIndexAuditRecord.label.ref(), CurrentIndexAuditRecord.alias.ref()),
        )
    },
) {
    val label by string(1u)
    val alias by string(2u)
}

suspend fun <S> assertUnexpectedCurrentIndexRepair(
    open: suspend (IsRootDataModel) -> S,
    addStaleEntry: suspend (S, ByteArray, ByteArray, ByteArray?, ByteArray, ULong) -> Unit,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    val model = CurrentIndexAuditRecord
    val store = open(model)
    try {
        fun values(label: String) = model.create { this.label with label; alias with label }
        val middle = assertIs<AddSuccess<CurrentIndexAuditRecord>>(store.execute(model.add(values("middle"))).statuses.single())
        val last = assertIs<AddSuccess<CurrentIndexAuditRecord>>(store.execute(model.add(values("zulu"))).statuses.single())
        val order = model.label.ref().ascending()
        val scan = model.scan(order = order, limit = 1u)
        assertEquals(listOf(middle.key), store.execute(scan).values.map { it.key })
        assertTrue(store.verifySecondaryIndexes(1u).isComplete, "Equal label and alias should create one physical entry in their combined index")

        val index = model.label.ref()
        val ref = index.referenceStorageByteArray.bytes
        val expected = index.toStorageByteArraysForIndex(values("zulu"), last.key.bytes).single()
        val stale = index.toStorageByteArraysForIndex(values("alpha"), last.key.bytes).single()
        for (replace in listOf(false, true)) {
            addStaleEntry(store, ref, stale, expected.takeIf { replace }, last.key.bytes, last.version)
            val report = store.verifySecondaryIndexes(1u)
            assertEquals(if (replace) 1L else 0L, report.missingCurrentEntries)
            assertEquals(1L, report.unexpectedCurrentEntries)
            assertEquals(0L, report.missingHistoricalEntries)
            assertFalse(report.isComplete, "The audit should check entries with no matching primary value")
            assertEquals(report, store.verifySecondaryIndexes(1u))
            assertEquals(report, store.repairSecondaryIndexes(1u))
            assertTrue(store.verifySecondaryIndexes(1u).isComplete)
            val page = store.execute(scan)
            assertEquals(listOf(middle.key), page.values.map { it.key })
            val next = store.execute(model.scan(order = order, cursor = requireNotNull(page.nextCursor), limit = 1u))
            assertEquals(listOf(last.key), next.values.map { it.key })
        }
    } finally {
        store.close()
    }
}

suspend fun <S> assertOnlineSecondaryIndexRepair(
    history: Boolean,
    open: suspend (IsRootDataModel) -> S,
    removeIndexRows: suspend (S, Boolean) -> Unit,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    val model = CollectionKeyIndexRecord
    val order = model.ref { entries.anyKey() }.ascending()
    val store = open(model)
    try {
        val first = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("alpha" to listOf("one"), "omega" to listOf("two")) },
        )).statuses.single())
        val second = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("middle" to listOf("three")) },
        )).statuses.single())
        val changed = assertIs<ChangeSuccess<CollectionKeyIndexRecord>>(store.execute(model.change(first.key.change(
            Change(model.ref { entries } with mapOf("zulu" to listOf("four"))),
        ))).statuses.single())
        val deleted = assertIs<DeleteSuccess<CollectionKeyIndexRecord>>(store.execute(model.delete(second.key)).statuses.single())
        val versions = if (history) listOf(null, first.version, second.version, changed.version, deleted.version) else listOf(null)
        val snapshots = versions.associateWith { version ->
            store.execute(model.get(first.key, second.key, toVersion = version)).values
                .sortedBy { it.values { entries }!!.keys.min() }
        }
        for ((version, expected) in snapshots) {
            val indexed = store.execute(model.scan(order = order, toVersion = version))
            assertIs<FetchByIndexScan>(indexed.dataFetchType)
            assertEquals(expected, indexed.values)
        }
        assertTrue(store.verifySecondaryIndexes(1u).isComplete, "A healthy index should pass verification")

        for (historicOnly in if (history) listOf(true, false) else listOf(false)) {
            removeIndexRows(store, historicOnly)
            val report = store.verifySecondaryIndexes(1u)
            assertEquals(historicOnly, report.missingCurrentEntries == 0L)
            assertEquals(history, report.missingHistoricalEntries > 0)
            if (historicOnly) assertEquals(1L, report.missingHistoricalEntries)
            assertEquals(report, store.verifySecondaryIndexes(1u), "Verification should preserve the gap")
            if (history) assertTrue(versions.filterNotNull().any { version ->
                store.execute(model.scan(order = order, toVersion = version)).values != snapshots.getValue(version)
            })
            if (!historicOnly) assertTrue(store.execute(model.scan(order = order)).values.isEmpty())
            assertEquals(report, store.repairSecondaryIndexes(1u))
            assertTrue(store.verifySecondaryIndexes(1u).isComplete)
            assertTrue(store.repairSecondaryIndexes(1u).isComplete, "Repeated repair should be a no-op")
            for ((version, expected) in snapshots) {
                val scan = store.execute(model.scan(order = order, toVersion = version))
                assertIs<FetchByIndexScan>(scan.dataFetchType)
                assertEquals(expected, scan.values)
            }
        }
    } finally {
        store.close()
    }
}

suspend fun <S> assertHistoricalIndexRemovalRepair(
    open: suspend (IsRootDataModel) -> S,
    removeHistoricalRetirement: suspend (S) -> Unit,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    withHistoricalIndexMove(open) { store, first, second, moved ->
        val model = CollectionKeyIndexRecord
        val order = model.ref { entries.anyKey() }.ascending()
        val query = model.scan(order = order, toVersion = moved.version, limit = 1u)
        assertEquals(listOf(second.key), store.execute(query).values.map { it.key })
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)

        removeHistoricalRetirement(store)
        val report = store.verifySecondaryIndexes(1u)
        assertEquals(0L, report.missingCurrentEntries)
        assertEquals(1L, report.missingHistoricalEntries)
        assertEquals(report, store.repairSecondaryIndexes(1u))
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)
        assertEquals(listOf(second.key), store.execute(query).values.map { it.key })
        val beforeMove = store.execute(model.scan(order = order, toVersion = second.version, limit = 1u))
        assertEquals(listOf(first.key), beforeMove.values.map { it.key })
    }
}

suspend fun <S> assertIndexRepairPreservesHistoryWithMissingCurrentKey(
    open: suspend (IsRootDataModel) -> S,
    removeCurrentKey: suspend (S, ByteArray) -> Unit,
    retainedIndexEntry: Boolean = true,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    val model = CollectionKeyIndexRecord
    val store = open(model)
    try {
        val added = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("retained" to listOf("still readable")) },
        )).statuses.single())
        val query = model.scan(order = model.ref { entries.anyKey() }.ascending(), toVersion = added.version)
        removeCurrentKey(store, added.key.bytes)
        val indexedKeys = if (retainedIndexEntry) listOf(added.key) else emptyList()
        assertEquals(indexedKeys, store.execute(query).values.map { it.key })
        assertEquals(listOf(added.key), store.execute(model.get(added.key, toVersion = added.version)).values.map { it.key })

        val verification = runCatching { store.verifySecondaryIndexes(1u) }.exceptionOrNull()
        val failure = runCatching { store.repairSecondaryIndexes(1u) }.exceptionOrNull()
        assertEquals(indexedKeys, store.execute(query).values.map { it.key })
        assertIs<StorageException>(failure)
        assertIs<StorageException>(verification)
    } finally {
        store.close()
    }
}

suspend fun <S : IsDataStore> assertHistoryBackupRefusesMissingPrimaryCoverage(
    open: suspend (IsRootDataModel) -> S,
    removePrimaryEvidence: suspend (S, ByteArray, ULong) -> Unit,
    retainedHistory: Boolean,
    expectPointRead: Boolean = true,
) {
    val model = CollectionKeyIndexRecord
    val store = open(model)
    try {
        val record = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("retained" to listOf("recoverable")) },
        )).statuses.single())
        val scan = model.scan(toVersion = record.version, allowTableScan = true, filterSoftDeleted = false)
        assertEquals(listOf(record.key), store.execute(scan).values.map { it.key })
        removePrimaryEvidence(store, record.key.bytes, record.version)
        assertTrue(store.execute(scan).values.isEmpty())
        val lookup = model.get(record.key, toVersion = record.version.takeIf { retainedHistory })
        assertEquals(if (expectPointRead) listOf(record.key) else emptyList(), store.execute(lookup).values.map { it.key })

        var archived = 0
        var completed = false
        val writer = object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) { archived += chunk.records.size }
            override suspend fun complete() { completed = true }
        }
        val failure = runCatching { store.backup(writer, snapshotVersion = record.version + 1uL) }.exceptionOrNull()
        assertFalse(completed, "History backup published an archive with $archived records")
        assertIs<StorageException>(failure)
    } finally {
        store.close()
    }
}

enum class RestoreTargetEvidence { CurrentAndHistory, CurrentOnly, HistoryOnly }

suspend fun <S : IsDataStore> assertRestoreRefusesAnIncompleteTargetDirectory(
    history: Boolean,
    merge: Boolean = false,
    archiveContainsHiddenKey: Boolean = merge,
    canReadRetainedHistory: Boolean = history,
    open: suspend (IsRootDataModel) -> S,
    removeCurrentKey: suspend (S, ByteArray) -> Unit,
    readPrimaryEvidence: (suspend (S, ByteArray) -> List<Pair<Bytes, Bytes>>)? = null,
    restoreHistory: suspend (S, DataStoreBackupReader, Boolean) -> DataStoreRestoreResult = { store, archive, requireEmpty ->
        store.restore(archive, requireEmpty = requireEmpty)
    },
    restoreStateArchive: suspend (S, DataStoreStateBackupReader) -> DataStoreRestoreResult = { store, archive -> store.restoreState(archive) },
    checkRestoreFailure: (Throwable?) -> Unit = { assertIs<StorageException>(it) },
) {
    val model = CollectionKeyIndexRecord
    val store = open(model)
    try {
        val record = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("retained" to listOf("recoverable")) },
        )).statuses.single())
        removeCurrentKey(store, record.key.bytes)
        val evidence = readPrimaryEvidence?.invoke(store, record.key.bytes)
        if (evidence != null) assertTrue(evidence.isNotEmpty())
        assertTrue(store.execute(model.scan(allowTableScan = true, filterSoftDeleted = false)).values.isEmpty())
        val key = if (archiveContainsHiddenKey) record.key else model.key(ByteArray(model.Meta.keyByteSize) { 42 })
        val unrelatedKey = model.key(ByteArray(model.Meta.keyByteSize))
        val contents = model.create { entries with mapOf("incoming" to listOf("archive value")) }
        val majorVersions = mapOf(model.Meta.name to model.Meta.version.major)
        var openedArchive = false
        if (history) {
            suspend fun retainedValues() = store.execute(model.get(record.key, toVersion = record.version)).values.single().values
            val retained = if (canReadRetainedHistory) retainedValues() else null
            val sourceVersion = record.version + 1uL
            val change = VersionedChanges(sourceVersion, listOf(ObjectCreate) + contents.toChanges())
            val archive = object : DataStoreBackupReader {
                override val manifest = DataStoreBackupManifest(snapshotVersion = sourceVersion + 1uL,
                    modelNames = listOf(model.Meta.name), modelMajorVersions = majorVersions)
                override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
                    openedArchive = true
                    if (archiveContainsHiddenKey) {
                        val earlier = DataObjectVersionedChange(unrelatedKey, changes = listOf(change.copy(version = record.version)))
                        consumer(DataStoreBackupChunk(model.Meta.name, listOf(earlier)))
                    }
                    consumer(DataStoreBackupChunk(model.Meta.name, listOf(DataObjectVersionedChange(key, changes = listOf(change)))))
                }
            }
            val failure = runCatching { restoreHistory(store, archive, !merge) }
            assertTrue(store.execute(model.get(unrelatedKey)).values.isEmpty(), "Restore replayed an earlier archive group before rejecting the hidden record: $failure")
            checkRestoreFailure(failure.exceptionOrNull())
            if (merge) {
                val group = InitialChangesUpdate<IsRootDataModel>(sourceVersion + 1uL, listOf(
                    DataObjectVersionedChange(unrelatedKey, changes = listOf(change)),
                    DataObjectVersionedChange(key, changes = listOf(change)),
                ))
                val target = assertIs<VersionedRestoreDataStore>(store)
                assertFailsWith<StorageException> {
                    target.restoreVersion(RestoreVersionRequest(listOf(UpdateResponse(model, group))))
                }
                assertTrue(store.execute(model.get(unrelatedKey)).values.isEmpty())
            }
            if (retained != null) assertEquals(retained, retainedValues())
        } else {
            @Suppress("UNCHECKED_CAST")
            val archived = ValuesWithMetaData(key, contents, record.version, record.version, isDeleted = false) as ValuesWithMetaData<IsRootDataModel>
            val archive = object : DataStoreStateBackupReader {
                override val manifest = DataStoreStateBackupManifest(listOf(model.Meta.name), majorVersions)
                override suspend fun read(consumer: suspend (DataStoreStateBackupChunk) -> Unit) {
                    openedArchive = true
                    if (archiveContainsHiddenKey) {
                        consumer(DataStoreStateBackupChunk(model.Meta.name, listOf(archived.copy(key = unrelatedKey))))
                    }
                    consumer(DataStoreStateBackupChunk(model.Meta.name, listOf(archived)))
                }
            }
            val failure = runCatching { restoreStateArchive(store, archive) }
            assertTrue(store.execute(model.get(unrelatedKey)).values.isEmpty(), "Restore applied an earlier state batch before rejecting the hidden record: $failure")
            checkRestoreFailure(failure.exceptionOrNull())
        }
        assertEquals(merge, openedArchive)
        assertTrue(store.execute(model.scan(allowTableScan = true, filterSoftDeleted = false)).values.isEmpty())
        if (evidence != null) assertEquals(evidence, readPrimaryEvidence(store, record.key.bytes))
    } finally {
        store.close()
    }
}

suspend fun <S : IsDataStore> assertStartupIndexRebuildChecksRetainedPrimaryData(
    history: Boolean,
    open: suspend (IsRootDataModel) -> S,
    revokeCoverageAndRemoveCurrentKey: suspend (S, ByteArray) -> Unit,
    readIndexRows: suspend () -> List<Pair<Bytes, Bytes>>,
) {
    val model = CollectionKeyIndexRecord
    val added = open(model).let { store ->
        try {
            val record = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
                model.create { entries with mapOf("retained" to listOf("preserve this index")) },
            )).statuses.single())
            val historical = model.scan(order = model.ref { entries.anyKey() }.ascending(), toVersion = record.version.takeIf { history })
            assertEquals(listOf(record.key), store.execute(historical).values.map { it.key })
            revokeCoverageAndRemoveCurrentKey(store, record.key.bytes)
            if (history) assertEquals(listOf(record.key), store.execute(historical).values.map { it.key })
            val archive = SerializedStateBackup(store)
            val backupFailure = runCatching { store.backupState(archive) }.exceptionOrNull()
            assertTrue(!archive.completed, "Backup published an archive with the record missing")
            assertIs<StorageException>(backupFailure)
            record
        } finally {
            store.close()
        }
    }
    val retained = readIndexRows()
    assertTrue(retained.isNotEmpty())
    val reopened = runCatching { open(model) }
    val result = reopened.getOrNull()?.let { store ->
        try {
            val cutoff = added.version.takeIf { history }
            val point = store.execute(model.get(added.key, toVersion = cutoff)).values.size
            val indexed = store.execute(model.scan(order = model.ref { entries.anyKey() }.ascending(), toVersion = cutoff)).values.size
            "reopen succeeded with $point primary and $indexed indexed results"
        } finally {
            store.close()
        }
    }
    val error = assertIs<StorageException>(reopened.exceptionOrNull(), result.orEmpty())
    assertTrue(error.message.orEmpty().contains("creation metadata"))
    assertEquals(retained, readIndexRows())
}

suspend fun <S> assertHistoricalIndexRepairAfterHiddenMove(
    open: suspend (IsRootDataModel) -> S,
    removeRetirement: suspend (S, ULong) -> Unit,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    val model = CollectionKeyIndexRecord
    val store = open(model)
    try {
        val first = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("alpha" to listOf("before")) },
        )).statuses.single())
        val second = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("middle" to listOf("other")) },
        )).statuses.single())
        val deleted = assertIs<DeleteSuccess<CollectionKeyIndexRecord>>(store.execute(model.delete(first.key)).statuses.single())
        val moved = assertIs<ChangeSuccess<CollectionKeyIndexRecord>>(store.execute(model.change(first.key.change(
            Change(model.ref { entries } with mapOf("zulu" to listOf("after"))),
        ))).statuses.single())
        val revived = assertIs<ChangeSuccess<CollectionKeyIndexRecord>>(store.execute(
            model.change(first.key.change(ObjectSoftDeleteChange(false))),
        ).statuses.single())
        val order = model.ref { entries.anyKey() }.ascending()
        val query = model.scan(order = order, toVersion = revived.version, limit = 1u)
        assertEquals(listOf(second.key), store.execute(query).values.map { it.key })
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)

        removeRetirement(store, moved.version)
        val report = store.verifySecondaryIndexes(1u)
        assertEquals(1L, report.missingHistoricalEntries)
        assertEquals(report, store.repairSecondaryIndexes(1u))
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)
        assertEquals(listOf(second.key), store.execute(query).values.map { it.key })
        assertEquals(listOf(first.key, second.key), store.execute(
            model.scan(order = order, toVersion = second.version),
        ).values.map { it.key })
        assertEquals(listOf(second.key), store.execute(
            model.scan(order = order, toVersion = deleted.version),
        ).values.map { it.key })
    } finally {
        store.close()
    }
}

suspend fun <S> assertUnexpectedHistoricalIndexRepair(
    open: suspend (IsRootDataModel) -> S,
    injectMarkers: suspend (S, List<ULong>, ULong) -> Unit,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    withHistoricalIndexMove(open) { store, first, second, moved ->
        val model = CollectionKeyIndexRecord
        val order = model.ref { entries.anyKey() }.ascending()
        val version = moved.version + 1uL
        val expected = listOf(second.key, first.key)
        assertEquals(expected, store.execute(model.scan(order = order, toVersion = version)).values.map { it.key })
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)
        injectMarkers(store, listOf(first.version, second.version), version)

        val report = store.verifySecondaryIndexes(1u)
        assertEquals(0L, report.missingHistoricalEntries)
        assertFalse(report.isComplete, "The audit must find live-looking extra rows between primary revisions")
        assertEquals(2L, report.unexpectedHistoricalEntries)
        assertEquals(report, store.repairSecondaryIndexes(1u))
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)
        assertEquals(expected, store.execute(model.scan(order = order, toVersion = version)).values.map { it.key })
        assertEquals(listOf(first.key, second.key), store.execute(model.scan(order = order, toVersion = second.version)).values.map { it.key })

        // Writers can retain an index marker for the indexed value of a hidden record.
        // A different value stays invalid because it could become visible after revival.
        val deleted = assertIs<DeleteSuccess<CollectionKeyIndexRecord>>(store.execute(model.delete(first.key)).statuses.single())
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)
        injectMarkers(store, listOf(first.version, second.version), deleted.version)
        val hiddenReport = store.verifySecondaryIndexes(1u)
        assertEquals(2L, hiddenReport.unexpectedHistoricalEntries)
        assertEquals(hiddenReport, store.repairSecondaryIndexes(1u))
        val revived = assertIs<ChangeSuccess<CollectionKeyIndexRecord>>(store.execute(
            model.change(first.key.change(ObjectSoftDeleteChange(false))),
        ).statuses.single())
        assertTrue(store.verifySecondaryIndexes(1u).isComplete)
        assertEquals(expected, store.execute(model.scan(order = order, toVersion = revived.version)).values.map { it.key })
    }
}

suspend fun <S : IsDataStore> assertMalformedHistoryMarkersDoNotSettleIndexMembership(
    open: suspend (IsRootDataModel) -> S,
    injectMarkers: suspend (S, List<ULong>, List<ULong>) -> Unit,
) {
    withHistoricalIndexMove(open) { store, first, second, moved ->
        val model = CollectionKeyIndexRecord
        // More versions of each qualifier than fit in an IndexedDB read batch.
        val malformedVersions = (1uL..270uL).map { moved.version + it }
        val version = malformedVersions.last()
        injectMarkers(store, listOf(first.version, second.version), malformedVersions)
        val reference = model.ref { entries.anyKey() }
        val primary = store.execute(model.get(first.key, second.key, toVersion = version)).values
        val ascending = primary.sortedBy { it.values { entries }!!.keys.single() }.map { it.key }
        assertEquals(listOf(second.key, first.key), ascending)
        for ((order, keys) in listOf(reference.ascending() to ascending, reference.descending() to ascending.asReversed())) {
            val firstPage = store.execute(model.scan(order = order, toVersion = version, limit = 1u))
            assertEquals(keys.take(1), firstPage.values.map { it.key })
            val next = store.execute(model.scan(order = order, toVersion = version, limit = 1u, cursor = requireNotNull(firstPage.nextCursor)))
            assertEquals(keys.drop(1), next.values.map { it.key })
            val updates = store.execute(model.scanUpdates(order = order, toVersion = version, limit = 2u))
            assertEquals(keys, updates.updates.filterIsInstance<OrderedKeysUpdate<*>>().single().keys)
        }
    }
}

private suspend fun <S : IsDataStore> withHistoricalIndexMove(
    open: suspend (IsRootDataModel) -> S,
    check: suspend (
        S,
        AddSuccess<CollectionKeyIndexRecord>,
        AddSuccess<CollectionKeyIndexRecord>,
        ChangeSuccess<CollectionKeyIndexRecord>,
    ) -> Unit,
) {
    val model = CollectionKeyIndexRecord
    val store = open(model)
    try {
        val first = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("alpha" to listOf("before")) },
        )).statuses.single())
        val second = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("middle" to listOf("other")) },
        )).statuses.single())
        val moved = assertIs<ChangeSuccess<CollectionKeyIndexRecord>>(store.execute(model.change(first.key.change(
            Change(model.ref { entries } with mapOf("zulu" to listOf("after"))),
        ))).statuses.single())
        check(store, first, second, moved)
    } finally {
        store.close()
    }
}

suspend fun <S : IsDataStore> assertCollectionKeyIndexCoverageUpgrade(
    open: suspend (IsRootDataModel) -> S,
    seedOldCoverage: suspend (S) -> Unit,
) {
    val model = CollectionKeyIndexRecord
    val order = model.ref { entries.anyKey() }.ascending()
    val store = open(model)
    val snapshots = try {
        val addition = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("alpha" to listOf("one", "two"), "zulu" to listOf("three")) },
        )).statuses.single())
        val another = assertIs<AddSuccess<CollectionKeyIndexRecord>>(store.execute(model.add(
            model.create { entries with mapOf("middle" to listOf("four")) },
        )).statuses.single())
        val changed = assertIs<ChangeSuccess<CollectionKeyIndexRecord>>(store.execute(model.change(addition.key.change(
            Change(model.ref { entries } with mapOf("omega" to listOf("five"))),
        ))).statuses.single())
        val deleted = assertIs<DeleteSuccess<CollectionKeyIndexRecord>>(store.execute(model.delete(another.key)).statuses.single())
        val versions = listOf(null, addition.version, another.version, changed.version, deleted.version)
        val expectedKeys = listOf(
            listOf(addition.key), listOf(addition.key), listOf(addition.key, another.key),
            listOf(another.key, addition.key), listOf(addition.key),
        )
        val snapshots = versions.zip(expectedKeys).associate { (version, keys) ->
            val indexed = store.execute(model.scan(order = order, toVersion = version))
            assertIs<FetchByIndexScan>(indexed.dataFetchType)
            assertEquals(keys, indexed.values.map { it.key })
            version to indexed.values
        }
        seedOldCoverage(store)
        for ((version, expected) in snapshots) {
            assertTrue(store.execute(model.scan(order = order, toVersion = version)).values.isEmpty())
            assertEquals(expected, store.execute(model.get(*expected.map { it.key }.toTypedArray(), toVersion = version)).values)
        }
        snapshots
    } finally {
        store.close()
    }
    val rebuilt = open(model)
    try {
        for ((version, expected) in snapshots) {
            val result = rebuilt.execute(model.scan(order = order, toVersion = version))
            assertIs<FetchByIndexScan>(result.dataFetchType)
            assertEquals(expected, result.values)
            assertEquals(expected, rebuilt.execute(model.get(*expected.map { it.key }.toTypedArray(), toVersion = version)).values)
            val first = rebuilt.execute(model.scan(order = order, toVersion = version, limit = 1u))
            assertEquals(expected.take(1), first.values)
            if (expected.size > 1) {
                val cursor = requireNotNull(first.nextCursor)
                val next = rebuilt.execute(model.scan(order = order, toVersion = version, limit = 1u, cursor = cursor))
                assertEquals(expected.drop(1), next.values)
            }
        }
    } finally {
        rebuilt.close()
    }
}

private object IndexedRecord : RootDataModel<IndexedRecord>(
    name = "SecondaryIndexMigrationRecord",
    indexes = { listOf(IndexedRecord.label.ref()) },
) {
    val label by string(1u)
    val alternate by string(2u, required = false)
}

private object UnindexedRecord : RootDataModel<UnindexedRecord>(
    name = "SecondaryIndexMigrationRecord",
    version = Version(1, 1),
) {
    val label by string(1u)
    val alternate by string(2u, required = false)
}

private object AdditionalIndexRecord : RootDataModel<AdditionalIndexRecord>(
    name = "SecondaryIndexMigrationRecord",
    version = Version(1, 1),
    indexes = { listOf(AdditionalIndexRecord.label.ref(), AdditionalIndexRecord.alternate.ref()) },
) {
    val label by string(1u)
    val alternate by string(2u, required = false)
}

suspend fun <S : IsDataStore> assertSecondaryIndexMigration(
    open: suspend (IsRootDataModel) -> S,
    emulateReleasedMetadata: (suspend (S, IsRootDataModel) -> Unit)? = null,
) {
    val original = open(IndexedRecord)
    val added = try {
        assertIs<AddSuccess<IndexedRecord>>(original.execute(
            IndexedRecord.add(IndexedRecord.create { label with "alpha" }),
        ).statuses.single())
    } finally {
        original.close()
    }

    val withoutIndex = open(UnindexedRecord)
    val latestVersion = try {
        val key = UnindexedRecord.key(added.key.bytes)
        assertIs<ChangeSuccess<UnindexedRecord>>(withoutIndex.execute(
            UnindexedRecord.change(key.change(Change(UnindexedRecord.label.ref() with "zulu"))),
        ).statuses.single())
        assertIs<AddSuccess<UnindexedRecord>>(withoutIndex.execute(
            UnindexedRecord.add(UnindexedRecord.create { label with "middle" }),
        ).statuses.single()).version.also {
            emulateReleasedMetadata?.invoke(withoutIndex, IndexedRecord)
        }
    } finally {
        withoutIndex.close()
    }

    repeat(2) {
        val rebuilt = open(IndexedRecord)
        try {
            val order = IndexedRecord.label.ref().ascending()
            val current = rebuilt.execute(IndexedRecord.scan(order = order))
            assertIs<FetchByIndexScan>(current.dataFetchType)
            assertEquals(listOf("middle", "zulu"), current.values.map { it.values { label } })
            val historic = rebuilt.execute(IndexedRecord.scan(order = order, toVersion = latestVersion))
            assertEquals(listOf("middle", "zulu"), historic.values.map { it.values { label } })
            val originalSnapshot = rebuilt.execute(IndexedRecord.scan(order = order, toVersion = added.version))
            assertEquals(listOf("alpha"), originalSnapshot.values.map { it.values { label } })
        } finally {
            rebuilt.close()
        }
    }
}

suspend fun <S : IsDataStore> assertInterruptedIndexRemoval(
    open: suspend (IsRootDataModel, (suspend (S) -> Unit)?) -> S,
) {
    val original = open(IndexedRecord, null)
    val key = try {
        assertIs<AddSuccess<IndexedRecord>>(original.execute(
            IndexedRecord.add(IndexedRecord.create { label with "alpha" }),
        ).statuses.single()).key
    } finally {
        original.close()
    }
    val unindexedKey = UnindexedRecord.key(key.bytes)
    var committed = false
    assertFails {
        open(UnindexedRecord) { store ->
            assertIs<ChangeSuccess<UnindexedRecord>>(store.execute(
                UnindexedRecord.change(unindexedKey.change(Change(UnindexedRecord.label.ref() with "zulu"))),
            ).statuses.single())
            committed = true
            error("Interrupted after the callback committed a change")
        }.close()
    }
    assertTrue(committed)
    assertFails {
        val premature = open(IndexedRecord, null)
        try {
            premature.execute(IndexedRecord.scan(order = IndexedRecord.label.ref().ascending()))
        } finally {
            premature.close()
        }
    }
    open(UnindexedRecord, null).close()
    val rebuilt = open(IndexedRecord, null)
    try {
        val result = rebuilt.execute(IndexedRecord.scan(order = IndexedRecord.label.ref().ascending()))
        assertEquals(listOf("zulu"), result.values.map { it.values { label } })
    } finally {
        rebuilt.close()
    }
}

suspend fun <S : IsDataStore> assertSecondaryIndexAddedWithoutHistoryMode(
    open: suspend (IsRootDataModel, Boolean) -> S,
) {
    val original = open(IndexedRecord, true)
    val added = try {
        assertIs<AddSuccess<IndexedRecord>>(original.execute(
            IndexedRecord.add(IndexedRecord.create { label with "first"; alternate with "second" }),
        ).statuses.single())
    } finally {
        original.close()
    }
    open(AdditionalIndexRecord, false).close()
    val reopened = open(AdditionalIndexRecord, true)
    try {
        val result = reopened.execute(AdditionalIndexRecord.scan(
            order = AdditionalIndexRecord.alternate.ref().ascending(), toVersion = added.version,
        ))
        assertIs<FetchByIndexScan>(result.dataFetchType)
        assertEquals(listOf("second"), result.values.map { it.values { alternate } })
    } finally {
        reopened.close()
    }
}

suspend fun <S : IsDataStore> assertRetiredIndexRowsAreRemoved(
    open: suspend (IsRootDataModel) -> S,
    readIndexRows: suspend (S) -> List<Boolean>,
) {
    val source = open(IndexedRecord)
    try {
        assertIs<AddSuccess<IndexedRecord>>(source.execute(
            IndexedRecord.add(IndexedRecord.create { label with "retired value" }),
        ).statuses.single())
        assertTrue(readIndexRows(source).all { it })
    } finally {
        source.close()
    }
    repeat(2) {
        val target = open(UnindexedRecord)
        try {
            val rows = readIndexRows(target)
            assertTrue(rows.none { it }, "Retired index still contains rows in namespaces $rows")
        } finally {
            target.close()
        }
    }
}
