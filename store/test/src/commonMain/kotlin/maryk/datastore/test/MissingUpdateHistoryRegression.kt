package maryk.datastore.test

import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.requests.scan
import maryk.datastore.shared.DataStoreBackupReader
import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.createHistoryCursor
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.UpdateHistoryCursor
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.StatusType
import maryk.core.query.responses.statuses.StatusType.SERVER_FAIL
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.readVerifiedUpdateHistory
import maryk.datastore.shared.backup
import maryk.datastore.shared.backupState
import maryk.datastore.shared.restore
import maryk.datastore.shared.transaction
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.UpdateHistoryIndexMaintenance
import maryk.test.models.Log
import maryk.test.models.Severity
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

enum class DamagedDeletionHistory { VerifyAndRepair, Continue, Compact, ReuseKey }

suspend fun assertFiniteHistoryRejectsDeletionOfHiddenRecord(
    store: IsDataStore,
    damage: suspend (Key<Log>, ULong, ULong) -> Unit,
) {
    val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("surviving primary data"))).statuses.single())
    val deletion = record.version + 1uL
    damage(record.key, record.version, deletion)

    assertFailsWith<StorageException> {
        store.execute(Log.getUpdateHistory(record.key, fromVersion = deletion, toVersion = deletion))
    }
    assertFailsWith<StorageException> {
        store.execute(Log.scanUpdateHistory(fromVersion = deletion, toVersion = deletion))
    }
}

suspend fun assertWindowReconciliationRejectsHiddenPrimaryData(
    store: IsDataStore,
    hide: suspend (Key<Log>) -> Unit,
) {
    val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("still present"))).statuses.single())
    val request = Log.scanUpdates(orderedKeys = listOf(record.key))
    assertEquals(listOf(record.key), assertIs<OrderedKeysUpdate<Log>>(store.execute(request).updates.first()).keys)

    hide(record.key)
    assertFailsWith<StorageException> { store.execute(request) }
}

suspend fun assertCompactionRejectsConflictingTombstone(
    store: IsDataStore,
    prepare: suspend (Key<Log>, ULong) -> Unit,
    checkPreserved: suspend (Key<Log>, ULong) -> Unit,
    verifyRepair: Boolean = true,
) {
    val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("surviving primary data"))).statuses.single())
    val version = record.version + 1uL
    prepare(record.key, version)

    val compactor = assertIs<ReplicationTombstoneCompactor>(store)
    assertFailsWith<StorageException> { compactor.compactReplicationTombstones(version) }
    if (verifyRepair) {
        val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
        assertFailsWith<StorageException> { maintenance.repairUpdateHistoryIndex(1u) }
    }
    checkPreserved(record.key, version)
}

suspend fun assertReadOnlyTransactionCannotCompactTombstones(store: IsDataStore) {
    val values = Log("replicated record", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val key = Log.key(values)
    val add = UpdateResponse(Log, AdditionUpdate(key, 20uL, 20uL, 0, false, values))
    val creation = store.processUpdate(add)
    assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(creation.result).statuses.single())
    val removal = store.processUpdate(UpdateResponse(Log, RemovalUpdate(key, 40uL, HardDelete)))
    assertIs<DeleteSuccess<Log>>(assertIs<DeleteResponse<Log>>(removal.result).statuses.single())

    val compactor = assertIs<ReplicationTombstoneCompactor>(store)
    val result = runCatching { store.transaction(readOnly = true) { compactor.compactReplicationTombstones(40uL) } }
    store.processUpdate(add)
    assertTrue(store.execute(Log.get(key)).values.isEmpty(), "Compaction inside a read-only transaction allowed an erased record to return")
    assertIs<IllegalStateException>(result.exceptionOrNull())
}

suspend fun assertMutationRejectsMissingDirectory(
    store: IsDataStore,
    replicatedDelete: Boolean,
    hideRecord: suspend (Key<Log>) -> Unit,
) {
    val original = Log("original record", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(original)).statuses.single())
    hideRecord(record.key)
    assertEquals(original, store.execute(Log.get(record.key, toVersion = record.version)).values.single().values)

    val status = if (replicatedDelete) {
        val response = store.processUpdate(UpdateResponse(Log, RemovalUpdate(record.key, record.version + 1uL, HardDelete)))
        assertIs<DeleteResponse<Log>>(response.result).statuses.single()
    } else {
        val replacement = original.copy { message with "replacement record" }
        store.execute(Log.add(record.key to replacement)).statuses.single()
    }
    assertIs<ServerFail<Log>>(status)
    if (replicatedDelete) {
        assertIs<ServerFail<Log>>(store.execute(Log.delete(record.key, hardDelete = true)).statuses.single())
    }
    assertEquals(original, store.execute(Log.get(record.key, toVersion = record.version)).values.single().values)
    assertEquals(listOf(record.version), store.execute(Log.getUpdateHistory(record.key)).updates.map { it.version })
}

suspend fun assertReplicationDoesNotAcknowledgeAConflictingTombstone(
    store: IsDataStore,
    hideRecordWithTombstone: suspend (Key<Log>, ULong) -> Unit,
) {
    val original = Log("hidden primary data", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(original)).statuses.single())
    val changeVersion = record.version + 1uL
    hideRecordWithTombstone(record.key, changeVersion + 1uL)

    val change = Change(Log.ref { message } with "replacement")
    val add = store.processUpdate(UpdateResponse(Log, AdditionUpdate(record.key, record.version, record.version, 0, false, original)))
    val edit = store.processUpdate(UpdateResponse(Log, ChangeUpdate(record.key, changeVersion, 0, listOf(change))))
    val delete = store.processUpdate(UpdateResponse(Log, RemovalUpdate(record.key, changeVersion, SoftDelete)))
    val statuses = listOf(
        assertIs<AddResponse<Log>>(add.result).statuses.single().statusType,
        assertIs<ChangeResponse<Log>>(edit.result).statuses.single().statusType,
        assertIs<DeleteResponse<Log>>(delete.result).statuses.single().statusType,
        store.execute(Log.change(record.key.change(change))).statuses.single().statusType,
        store.execute(Log.delete(record.key)).statuses.single().statusType,
    )
    assertEquals(List(5) { SERVER_FAIL }, statuses)
    val retained = store.execute(Log.get(record.key, toVersion = record.version)).values.single()
    assertEquals(original, retained.values)
    assertFalse(retained.isDeleted)
}

suspend fun assertReplicationRejectsInvalidRecordHead(
    store: IsDataStore,
    damage: suspend (Key<Log>) -> Unit,
) {
    val original = Log("record with a damaged version", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val key = Log.key(original)
    val creation = store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, 20uL, 20uL, 0, false, original)))
    assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(creation.result).statuses.single())
    damage(key)

    // Neither a primary-key catch-up nor the newest-first index may advance a
    // checkpoint over a live record whose current revision cannot be trusted.
    assertFailsWith<StorageException>("current update window") { store.execute(Log.scanUpdates()) }
    assertFailsWith<StorageException>("bounded update window") { store.execute(Log.scanUpdates(fromVersion = 1uL)) }
    assertFailsWith<StorageException>("point updates") { store.execute(Log.getUpdates(key)) }

    requireStorageFailure("stale delete") {
        val staleDelete = store.processUpdate(UpdateResponse(Log, RemovalUpdate(key, 10uL, HardDelete)))
        assertIs<DeleteResponse<Log>>(staleDelete.result).statuses.single().statusType
    }
    requireStorageFailure("stale add") {
        val staleAdd = store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, 4uL, 4uL, 0, false, original)))
        assertIs<AddResponse<Log>>(staleAdd.result).statuses.single().statusType
    }
    requireStorageFailure("stale change") {
        val change = Change(Log.ref { message } with "stale change")
        val staleChange = store.processUpdate(UpdateResponse(Log, ChangeUpdate(key, 10uL, 0, listOf(change))))
        assertIs<ChangeResponse<Log>>(staleChange.result).statuses.single().statusType
    }

    val retained = store.execute(Log.get(key, toVersion = 20uL)).values.single()
    assertEquals(original, retained.values)
    assertFalse(retained.isDeleted)
}

enum class DamagedReplicationMarkerCheck { Replay, Merge, Compaction, IndexAudit }

suspend fun assertDamagedReplicationMarkerStopsMutation(
    store: IsDataStore,
    check: DamagedReplicationMarkerCheck,
    damage: suspend (Key<Log>) -> Unit,
) {
    val original = Log("intentionally erased", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val key = Log.key(original)
    val add = AdditionUpdate(key, 20uL, 20uL, 0, false, original)
    val creation = store.processUpdate(UpdateResponse(Log, add))
    assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(creation.result).statuses.single())
    val removal = store.processUpdate(UpdateResponse(Log, RemovalUpdate(key, 40uL, HardDelete)))
    assertIs<DeleteSuccess<Log>>(assertIs<DeleteResponse<Log>>(removal.result).statuses.single())
    damage(key)

    when (check) {
        DamagedReplicationMarkerCheck.Replay -> {
            requireStorageFailure("replay of erased creation") {
                val replay = store.processUpdate(UpdateResponse(Log, add))
                assertIs<AddResponse<Log>>(replay.result).statuses.single().statusType
            }
            requireStorageFailure("replay of erased change") {
                val change = Change(Log.ref { message } with "stale change")
                val replay = store.processUpdate(UpdateResponse(Log, ChangeUpdate(key, 21uL, 0, listOf(change))))
                assertIs<ChangeResponse<Log>>(replay.result).statuses.single().statusType
            }
            requireStorageFailure("replay of older deletion") {
                val replay = store.processUpdate(UpdateResponse(Log, RemovalUpdate(key, 22uL, HardDelete)))
                assertIs<DeleteResponse<Log>>(replay.result).statuses.single().statusType
            }
        }
        DamagedReplicationMarkerCheck.Compaction -> {
            val compactor = assertIs<ReplicationTombstoneCompactor>(store)
            assertFailsWith<StorageException> { compactor.compactReplicationTombstones(ULong.MAX_VALUE) }
        }
        DamagedReplicationMarkerCheck.IndexAudit -> {
            val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
            assertFalse(maintenance.verifyUpdateHistoryIndex(1u), "Index audit ignored a damaged deletion version")
            assertFailsWith<StorageException> { maintenance.repairUpdateHistoryIndex(1u) }
        }
        DamagedReplicationMarkerCheck.Merge -> {
            val other = Log("earlier unrelated archive record", timestamp = LocalDateTime(2026, 1, 1, 0, 1))
            val otherKey = Log.key(other)
            val archive = AtomicRestoreBackup().apply {
                manifest = DataStoreBackupManifest(
                    snapshotVersion = 30uL, modelNames = listOf(Log.Meta.name),
                    modelMajorVersions = mapOf(Log.Meta.name to Log.Meta.version.major),
                )
                chunks += DataStoreBackupChunk(Log.Meta.name, listOf(
                    DataObjectVersionedChange(otherKey, changes = listOf(VersionedChanges(10uL, listOf(ObjectCreate) + other.toChanges()))),
                ))
                chunks += DataStoreBackupChunk(Log.Meta.name, listOf(
                    DataObjectVersionedChange(key, changes = listOf(VersionedChanges(20uL, listOf(ObjectCreate) + original.toChanges()))),
                ))
            }
            val result = runCatching { store.restore(archive, requireEmpty = false) }
            assertTrue(store.execute(Log.get(otherKey)).values.isEmpty(), "Restore applied an earlier group before detecting the damaged marker")
            assertIs<StorageException>(result.exceptionOrNull())
        }
    }

    assertTrue(store.execute(Log.get(key, filterSoftDeleted = false)).values.isEmpty())
}

suspend fun assertHistoryMergeChecksDeletionVersionBeforeReplay(
    store: IsDataStore,
    requireEmpty: Boolean = false,
    restoreHistory: suspend (DataStoreBackupReader) -> Unit = { store.restore(it, requireEmpty = requireEmpty) },
) {
    val original = Log("erased then reused", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val other = Log("earlier archive group", timestamp = LocalDateTime(2026, 1, 1, 0, 1))
    val key = Log.key(original)
    val otherKey = Log.key(other)
    val creation = store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, 20uL, 20uL, 0, false, original)))
    assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(creation.result).statuses.single())
    val deletion = store.processUpdate(UpdateResponse(Log, RemovalUpdate(key, 40uL, HardDelete)))
    assertIs<DeleteSuccess<Log>>(assertIs<DeleteResponse<Log>>(deletion.result).statuses.single())

    fun archive(creationVersion: ULong) = AtomicRestoreBackup().apply {
        manifest = DataStoreBackupManifest(
            snapshotVersion = 60uL, modelNames = listOf(Log.Meta.name),
            modelMajorVersions = mapOf(Log.Meta.name to Log.Meta.version.major),
        )
        for ((values, recordKey, version) in listOf(Triple(other, otherKey, 10uL), Triple(original, key, creationVersion))) {
            val changes = VersionedChanges(version, listOf(ObjectCreate) + values.toChanges())
            chunks += DataStoreBackupChunk(Log.Meta.name, listOf(DataObjectVersionedChange(recordKey, changes = listOf(changes))))
        }
    }

    for (stale in listOf(20uL, 40uL)) {
        assertFails { restoreHistory(archive(stale)) }
        assertTrue(store.execute(Log.get(otherKey)).values.isEmpty(), "An earlier group was committed before the deletion conflict")
        assertTrue(store.execute(Log.get(key)).values.isEmpty())
    }

    restoreHistory(archive(50uL))
    assertEquals(50uL, store.execute(Log.get(key)).values.single().firstVersion)
    assertEquals(other, store.execute(Log.get(otherKey)).values.single().values)
}

suspend fun assertUnknownSoftDeleteFlagDoesNotMakeRecordLive(
    store: IsDataStore,
    corruptFlag: suspend (Key<Log>, ULong, Boolean) -> suspend () -> Unit,
) {
    val original = Log("retained soft deletion", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(original)).statuses.single())
    val deleted = assertIs<DeleteSuccess<Log>>(store.execute(Log.delete(added.key)).statuses.single())
    assertTrue(store.execute(Log.get(added.key)).values.isEmpty())

    val restoreCurrent = corruptFlag(added.key, deleted.version, false)
    try {
        assertFailsWith<StorageException> { store.execute(Log.get(added.key)) }
        assertFailsWith<StorageException> { store.execute(Log.scan(allowTableScan = true)) }
        val archive = SerializedStateBackup(store)
        assertFailsWith<StorageException> { store.backupState(archive) }
        assertFalse(archive.completed)
    } finally {
        restoreCurrent()
    }

    val undelete = Log.change(added.key.change(ObjectSoftDeleteChange(false)))
    assertIs<ChangeSuccess<Log>>(store.execute(undelete).statuses.single())
    val restoreHistory = corruptFlag(added.key, deleted.version, true)
    try {
        assertEquals(original, store.execute(Log.get(added.key)).values.single().values)
        assertFailsWith<StorageException> { store.execute(Log.get(added.key, toVersion = deleted.version)) }
        assertFailsWith<StorageException> { store.execute(Log.scan(allowTableScan = true, toVersion = deleted.version)) }
        assertFailsWith<StorageException> {
            store.backup(AtomicRestoreBackup(), snapshotVersion = deleted.version + 1uL)
        }
    } finally {
        restoreHistory()
    }
    assertTrue(store.execute(Log.get(added.key, toVersion = deleted.version, filterSoftDeleted = false)).values.single().isDeleted)
}

private suspend fun requireStorageFailure(operation: String, status: suspend () -> StatusType) {
    val result = try {
        status()
    } catch (_: StorageException) {
        SERVER_FAIL
    }
    assertEquals(SERVER_FAIL, result, operation)
}

enum class MissingRetainedRevisionCheck { History, Backup, IndexAudit }

suspend fun assertIndexedRevisionRequiresPrimaryEvidence(
    store: IsDataStore,
    check: MissingRetainedRevisionCheck,
    removeRevision: suspend (Key<Log>, ULong) -> Unit,
) {
    val original = Log("initial value", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val key = assertIs<AddSuccess<Log>>(store.execute(Log.add(original)).statuses.single()).key
    val message = Log.ref { this.message }
    suspend fun write(text: String): ULong = assertIs<ChangeSuccess<Log>>(
        store.execute(Log.change(key.change(Change(message with text)))).statuses.single()
    ).version

    val intermediate = write("intermediate value")
    val newest = write("initial value")
    val exact = Log.getUpdateHistory(key, fromVersion = intermediate, toVersion = intermediate)
    assertEquals(intermediate, store.execute(exact).updates.single().version)
    if (check == MissingRetainedRevisionCheck.IndexAudit) {
        assertTrue(assertIs<UpdateHistoryIndexMaintenance>(store).verifyUpdateHistoryIndex(1u))
    }
    removeRevision(key, intermediate)
    assertEquals(original, store.execute(Log.get(key)).values.single().values)

    when (check) {
        MissingRetainedRevisionCheck.History -> assertFailsWith<StorageException> { store.execute(exact) }
        MissingRetainedRevisionCheck.Backup -> {
            var completed = false
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                override suspend fun complete() { completed = true }
            }
            store.backup(writer, snapshotVersion = intermediate)
            assertTrue(completed, "A backup before the missing revision must still complete")
            completed = false
            val failure = assertFails { store.backup(writer, snapshotVersion = newest + 1uL) }
            assertTrue(failure is RequestException || failure is StorageException, failure.toString())
            assertFalse(completed)
        }
        MissingRetainedRevisionCheck.IndexAudit -> {
            val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
            assertFalse(maintenance.verifyUpdateHistoryIndex(1u))
            assertFailsWith<StorageException> { maintenance.repairUpdateHistoryIndex(1u) }
            assertFalse(maintenance.verifyUpdateHistoryIndex(1u), "Repair must preserve the evidence of missing history")
        }
    }
}

suspend fun assertDamagedDeletionHistoryIsHandled(
    reader: IsDataStore,
    writer: IsDataStore,
    action: DamagedDeletionHistory,
    damage: suspend (Key<Log>, ULong) -> Unit,
) {
    val oldest = assertIs<AddSuccess<Log>>(writer.execute(
        Log.add(Log("oldest survivor", timestamp = LocalDateTime(2025, 1, 1, 0, 0))),
    ).statuses.single())
    val older = assertIs<AddSuccess<Log>>(writer.execute(
        Log.add(Log("older survivor", timestamp = LocalDateTime(2025, 1, 2, 0, 0))),
    ).statuses.single())
    val erasedValues = Log("erased record", timestamp = LocalDateTime(2025, 1, 3, 0, 0))
    val added = assertIs<AddSuccess<Log>>(writer.execute(Log.add(erasedValues)).statuses.single())
    val deletion = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(added.key, hardDelete = true)).statuses.single())
    val newer = assertIs<AddSuccess<Log>>(writer.execute(
        Log.add(Log("unrelated", severity = Severity.ERROR, timestamp = LocalDateTime(2025, 1, 4, 0, 0))),
    ).statuses.single())
    val scan = Log.scanUpdateHistory(limit = 1u)
    val first = reader.readVerifiedUpdateHistory(scan)
    assertEquals(newer.version, first.updates.single().version)
    val cursor = assertNotNull(first.nextCursor)

    damage(added.key, deletion.version)
    val ordinary = Log.scanUpdateHistory(limit = 2u, toVersion = newer.version)
    val ordinaryCursor = if (action == DamagedDeletionHistory.Compact || action == DamagedDeletionHistory.ReuseKey) {
        val beforeRepair = reader.execute(ordinary)
        assertEquals(listOf(newer.version, older.version), beforeRepair.updates.map { it.version })
        assertNotNull(beforeRepair.nextCursor)
    } else null

    val maintenance = assertIs<UpdateHistoryIndexMaintenance>(writer)
    when (action) {
        DamagedDeletionHistory.VerifyAndRepair -> {
            assertFalse(maintenance.verifyUpdateHistoryIndex(1u), "A deletion marker must contain a valid event")
            assertFailsWith<StorageException> { reader.readVerifiedUpdateHistory(scan) }
            maintenance.repairUpdateHistoryIndex(1u)
            assertTrue(maintenance.verifyUpdateHistoryIndex(1u))
        }
        DamagedDeletionHistory.Continue -> {
            assertFails { reader.readVerifiedUpdateHistory(scan.copy(cursor = cursor)) }
            return
        }
        DamagedDeletionHistory.Compact -> {
            assertIs<ReplicationTombstoneCompactor>(writer).compactReplicationTombstones(deletion.version)
            assertTrue(maintenance.verifyUpdateHistoryIndex(1u))
        }
        DamagedDeletionHistory.ReuseKey -> {
            val replacement = erasedValues.copy { message with "replacement record" }
            assertIs<AddSuccess<Log>>(writer.execute(Log.add(added.key to replacement)).statuses.single())
            assertTrue(maintenance.verifyUpdateHistoryIndex(1u))
        }
    }

    if (ordinaryCursor != null) {
        assertFailsWith<RequestException> { reader.execute(ordinary.copy(cursor = ordinaryCursor)) }
        val restarted = reader.execute(ordinary)
        assertEquals(listOf(newer.version, deletion.version), restarted.updates.map { it.version })
        assertEquals(listOf(older.version, oldest.version),
            reader.execute(ordinary.copy(cursor = assertNotNull(restarted.nextCursor))).updates.map { it.version })
    }

    val history = reader.execute(Log.getUpdateHistory(added.key, fromVersion = deletion.version, toVersion = deletion.version))
    val removed = assertIs<RemovalUpdate<Log>>(history.updates.single())
    assertEquals(added.key, removed.key)
    assertEquals(deletion.version, removed.version)
    assertEquals(HardDelete, removed.reason)
    val catchUp = reader.execute(Log.getUpdates(added.key, fromVersion = deletion.version, toVersion = deletion.version))
    assertEquals(listOf(removed), catchUp.updates.filterIsInstance<RemovalUpdate<*>>())
}

suspend fun assertHistoryRejectsMissingRevisionWithOtherRetainedEvidence(
    store: IsDataStore,
    remove: suspend (Key<Log>, ULong) -> Unit,
) {
    val record = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("retained history"))).statuses.single())
    val other = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("other record", severity = Severity.ERROR))).statuses.single())
    val exactScan = Log.scanUpdateHistory(fromVersion = record.version, toVersion = record.version)
    val exactGet = Log.getUpdateHistory(record.key, fromVersion = record.version, toVersion = record.version)
    assertEquals(record.key, assertIs<AdditionUpdate<Log>>(store.readVerifiedUpdateHistory(exactScan).updates.single()).key)
    assertEquals(record.version, store.readVerifiedUpdateHistory(exactGet).updates.single().version)

    remove(record.key, record.version)

    assertEquals(other.version, store.execute(Log.getUpdateHistory(other.key)).updates.single().version)
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(exactGet) }
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(exactScan) }
}

suspend fun assertPagedRevisionVerification(
    store: IsDataStore,
    verify: suspend (Int) -> Boolean,
    remove: suspend (Key<Log>, ULong) -> Unit,
) {
    val records = listOf("first", "second", "third").mapIndexed { position, label ->
        val values = Log(label, timestamp = LocalDateTime(2026, 1, 1, 0, position))
        val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(values)).statuses.single())
        val revisions = List(9) { index ->
            val change = Log.change(added.key.change(Change(Log.ref { message } with "$label-$index")))
            assertIs<ChangeSuccess<Log>>(store.execute(change).statuses.single()).version
        }
        added.key to revisions
    }
    val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
    for (size in listOf(1, 2, 4)) assertTrue(verify(size))
    for ((key, revisions) in records) {
        remove(key, revisions.first())
        assertFalse(verify(2))
        maintenance.repairUpdateHistoryIndex(1u)
        assertTrue(verify(2))
    }
}

suspend fun assertMissingUpdateHistoryRepair(
    store: IsDataStore,
    remove: suspend (Key<Log>, ULong) -> Unit,
) {
    val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("original"))).statuses.single())
    val changed = assertIs<ChangeSuccess<Log>>(store.execute(
        Log.change(added.key.change(Change(Log.ref { message } with "changed"))),
    ).statuses.single())
    val watermark = changed.version + 1uL
    store.processUpdate(UpdateResponse(Log, ChangeUpdate(added.key, watermark, 0, emptyList())))
    val erased = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("erased", severity = Severity.ERROR))).statuses.single())
    val deletion = assertIs<DeleteSuccess<Log>>(store.execute(Log.delete(erased.key, hardDelete = true)).statuses.single())
    val expected = store.execute(Log.scanUpdateHistory()).updates
    assertEquals(listOf(deletion.version, watermark, changed.version, added.version), expected.map { it.version })
    val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
    assertTrue(maintenance.verifyUpdateHistoryIndex(1u))

    remove(added.key, added.version)
    remove(added.key, changed.version)
    remove(added.key, watermark)
    remove(erased.key, deletion.version)
    val recordChanges = store.execute(Log.getChanges(added.key, maxVersions = 10u)).changes.single().changes
    assertTrue(recordChanges.map { it.version }.containsAll(listOf(added.version, changed.version)))
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(Log.scanUpdateHistory()) }
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(Log.getUpdateHistory(added.key)) }
    assertFalse(maintenance.verifyUpdateHistoryIndex(1u), "A scan must leave repair to the caller")

    repeat(2) {
        maintenance.repairUpdateHistoryIndex(1u)
        assertTrue(maintenance.verifyUpdateHistoryIndex(1u))
        assertEquals(expected, store.execute(Log.scanUpdateHistory()).updates)
    }

    assertEquals(listOf(watermark, changed.version, added.version),
        store.execute(Log.getUpdateHistory(added.key)).updates.map { it.version })
    val paged = buildList {
        var cursor: UpdateHistoryCursor? = null
        repeat(expected.size) {
            val page = store.execute(Log.scanUpdateHistory(limit = 1u, cursor = cursor))
            add(page.updates.single().version)
            cursor = page.nextCursor
        }
        assertEquals(null, cursor)
    }
    assertEquals(expected.map { it.version }, paged)
}


suspend fun assertHistoryContinuationDetectsMissingRow(
    store: IsDataStore,
    remove: suspend (Key<Log>, ULong) -> Unit,
) {
    val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("original"))).statuses.single())
    val versions = (1..4).map { index ->
        assertIs<ChangeSuccess<Log>>(store.execute(
            Log.change(added.key.change(Change(Log.ref { message } with "change $index"))),
        ).statuses.single()).version
    }
    val request = Log.scanUpdateHistory(limit = 1u)
    val first = store.readVerifiedUpdateHistory(request)
    assertEquals(versions.last(), first.updates.single().version)
    val cursor = assertNotNull(first.nextCursor)
    assertFailsWith<RequestException> { store.execute(request.copy(cursor = cursor)) }

    // Remove an older entry which was beyond the first page's matching lookahead.
    remove(added.key, versions.first())
    assertEquals(5, store.execute(Log.getChanges(added.key, maxVersions = 10u)).changes.single().changes.size)
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(request.copy(cursor = cursor, limit = 10u)) }

    // A healthy first page is readable without auditing the damaged older range.
    val fastPage = store.execute(request)
    assertEquals(first.updates, fastPage.updates)
    val fastCursor = assertNotNull(fastPage.nextCursor)
    val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
    assertFalse(maintenance.verifyUpdateHistoryIndex(1u))
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(request) }
    maintenance.repairUpdateHistoryIndex(1u)
    assertFailsWith<RequestException> { store.execute(request.copy(cursor = fastCursor)) }
    assertFailsWith<RequestException> { store.readVerifiedUpdateHistory(request.copy(cursor = fastCursor)) }
    val additions = Array(140) { i ->
        Log("batch $i", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 0, i * 1_000_000))
    }
    val statuses = store.execute(Log.add(*additions)).statuses.map { assertIs<AddSuccess<Log>>(it) }
    val bounded = Log.scanUpdateHistory(fromVersion = statuses.minOf { it.version }, limit = 129u)
    val head = store.readVerifiedUpdateHistory(bounded)
    val tailCursor = assertNotNull(head.nextCursor)
    val last = assertIs<AdditionUpdate<Log>>(head.updates.last())
    // Old cursor tokens still work after one verification of the retained revisions.
    val legacy = bounded.createHistoryCursor(statuses.maxOf { it.version }, last.version, last.key)
    val continuation = bounded.copy(cursor = tailCursor)
    val expectedTail = store.readVerifiedUpdateHistory(bounded.copy(cursor = legacy)).updates
    assertEquals(11, expectedTail.size)
    val alreadyReturned = assertIs<AdditionUpdate<Log>>(head.updates.first())
    remove(alreadyReturned.key, alreadyReturned.version)
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(bounded) }
    // A continuation checks just its remaining index ranges. A full audit here
    // would fail on the missing entry in the first, already-served range.
    assertEquals(expectedTail, store.readVerifiedUpdateHistory(continuation).updates)
}

suspend fun assertMissingCurrentUpdateIndexRepair(
    store: IsDataStore,
    usesIndexForLiveRecords: Boolean = true,
    remove: suspend (Key<Log>, ULong, Boolean) -> Unit,
) {
    val live = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("live"))).statuses.single())
    val erased = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("erased", severity = Severity.ERROR))).statuses.single())
    val deletion = assertIs<DeleteSuccess<Log>>(store.execute(Log.delete(erased.key, hardDelete = true)).statuses.single())

    suspend fun currentKeys() = assertIs<OrderedKeysUpdate<Log>>(store.execute(Log.scanUpdates()).updates.first()).keys
    suspend fun deletions() = store.execute(Log.scanUpdates(fromVersion = deletion.version)).updates.filterIsInstance<RemovalUpdate<Log>>()
    assertEquals(listOf(live.key), currentKeys())
    val expectedDeletions = deletions()
    assertEquals(erased.key, expectedDeletions.single().key)

    remove(live.key, live.version, false)
    remove(erased.key, deletion.version, true)
    assertEquals(live.version, store.execute(Log.get(live.key)).values.single().lastVersion)
    assertEquals(if (usesIndexForLiveRecords) emptyList() else listOf(live.key), currentKeys())
    assertTrue(deletions().isEmpty())

    val maintenance = assertIs<UpdateHistoryIndexMaintenance>(store)
    assertFalse(maintenance.verifyUpdateHistoryIndex(1u))
    maintenance.repairUpdateHistoryIndex(1u)
    assertTrue(maintenance.verifyUpdateHistoryIndex(1u))
    assertEquals(listOf(live.key), currentKeys())
    assertEquals(expectedDeletions, deletions())
}
