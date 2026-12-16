package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.RootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.createRequestContext
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.createHistoricSnapshotRowKey
import maryk.datastore.indexeddb.processors.encodeCurrentSnapshot
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import maryk.datastore.indexeddb.processors.decodeHistoricSnapshot
import maryk.datastore.indexeddb.processors.encodeHistoricSnapshot
import maryk.datastore.indexeddb.processors.encodeVersionedChange
import maryk.datastore.indexeddb.processors.readStorageRows
import maryk.datastore.indexeddb.processors.keyPrefixUpperBound
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.backup
import maryk.datastore.shared.backupState
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.readVerifiedUpdateHistory
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.RestoreVersionTransportCodec
import maryk.datastore.shared.RestoreTargetAbsenceVerifier
import maryk.datastore.shared.RestoreTargetKeysTransportCodec
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.restore
import maryk.datastore.shared.restoreState
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.test.SerializedStateBackup
import maryk.datastore.test.assertHistoryBackupRefusesMissingPrimaryCoverage
import maryk.datastore.test.assertRestoreRefusesAnIncompleteTargetDirectory
import maryk.datastore.test.RestoreTargetEvidence
import maryk.datastore.test.RestoreTargetEvidence.CurrentAndHistory
import maryk.datastore.test.RestoreTargetEvidence.CurrentOnly
import maryk.datastore.test.RestoreTargetEvidence.HistoryOnly
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private object FieldlessBackupRecord : RootDataModel<FieldlessBackupRecord>()

class StoredHistoryPayloadIntegrityTest {
    @Test
    fun historicReadsRejectUnaccountedSnapshotBytes() = runTest {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open("snapshot-extra-bytes-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val values = model.create { value with "haha exact snapshot" }
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(values)).statuses.single())
            val key = createHistoricSnapshotRowKey(added.key.bytes, added.version)
            val bytes = assertNotNull(store.byteStore.get("ht:1", key))
            val query = model.get(added.key, toVersion = added.version)
            assertEquals(values, store.execute(query).values.single().values)

            store.byteStore.put("ht:1", key, bytes + byteArrayOf(1, 0, 1, 0))
            val failure = assertFailsWith<IllegalArgumentException> { store.execute(query) }
            assertTrue(failure.message.orEmpty().contains("snapshot"))
        } finally { store.close() }
    }

    @Test
    fun remoteMergeRejectsHiddenRecordBeforeReplayingAnyGroup() = checkRemoteRestoreDirectory(history = true, merge = true)

    @Test
    fun remoteHistoryRestoreRejectsApparentlyEmptyTargetBeforeReplay() = checkRemoteRestoreDirectory(history = true)

    @Test
    fun remoteStateRestoreRejectsApparentlyEmptyTargetBeforeReplay() = checkRemoteRestoreDirectory(history = false)

    private fun checkRemoteRestoreDirectory(history: Boolean, merge: Boolean = false) = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        assertRestoreRefusesAnIncompleteTargetDirectory(
            history = history,
            merge = merge,
            archiveContainsHiddenKey = true,
            open = { model ->
                IndexedDbDataStore.open("remote-restore-hidden-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = history)
            },
            removeCurrentKey = { store, key -> store.byteStore.delete("k:1", key) },
            restoreHistory = { store, archive, requireEmpty ->
                remoteRestoreTarget(store).restore(archive, requireEmpty = requireEmpty)
            },
            restoreStateArchive = { store, archive -> remoteRestoreTarget(store).restoreState(archive) },
        )
    }

    // The HTTP module targets JVM and Native. Exercise proxy restore against real IndexedDB.
    private fun remoteRestoreTarget(store: IndexedDbDataStore): IsDataStore =
        object : IsDataStore by store, StateBackupDataStore by store, VersionedRestoreDataStore, RestoreTargetAbsenceVerifier {
            override val restoreCapabilities get() = store.restoreCapabilities
            override val restoreTargetAbsenceVerifier get() = this

            override suspend fun verifyRestoreTargetAbsence(model: IsRootDataModel, keys: List<Key<IsRootDataModel>>) {
                val maxBytes = 1_048_576
                val payload = RestoreTargetKeysTransportCodec.encode(model, keys, maxBytes)
                store.verifyRestoreTargetAbsence(model, RestoreTargetKeysTransportCodec.decode(model, payload, maxBytes))
            }

            override suspend fun restoreVersion(request: RestoreVersionRequest) {
                val maxBytes = 1_048_576
                val payload = RestoreVersionTransportCodec.encode(request, request.dataModel.createRequestContext(), maxBytes)
                val decoded = RestoreVersionTransportCodec.decode(payload, request.dataModel.createRequestContext(), maxBytes)
                store.restoreVersion(decoded)
            }
        }

    @Test
    fun changeReadsRecoverMissingCreationFromItsExactSnapshot() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("history-recover-creation-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(
                model.create { value with "haha original" },
            )).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with "haha changed"))),
            ).statuses.single()).version
            store.byteStore.delete("c:1", createChangeLogRowKey(added.key.bytes, added.version))
            val point = store.execute(model.getChanges(added.key, maxVersions = 5u)).changes.single().changes
            val scan = store.execute(model.scanChanges(maxVersions = 5u)).changes.single().changes
            for (changes in listOf(point, scan)) {
                assertEquals(listOf(added.version, changed), changes.map { it.version })
                assertTrue(ObjectCreate in changes.first().changes)
                assertEquals("haha original", changes.first().changes.filterIsInstance<Change>().single().referenceValuePairs.single().value)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun changeReadsRejectASnapshotWhoseLatestChangeIsMissing() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("history-missing-latest-change-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(
                model.create { value with "haha original" },
            )).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with "haha changed"))),
            ).statuses.single()).version
            store.byteStore.delete("c:1", createChangeLogRowKey(added.key.bytes, changed))
            assertEquals(changed, store.execute(model.get(added.key)).values.single().lastVersion)
            assertFailsWith<StorageException> { store.execute(model.getChanges(added.key, maxVersions = 5u)) }
            assertFailsWith<StorageException> { store.execute(model.scanChanges(maxVersions = 5u)) }
        } finally {
            store.close()
        }
    }

    @Test
    fun historyRestoreRejectsAnApparentlyEmptyTargetWithRetainedRecords() = checkRestoreTargetDirectory(history = true)

    @Test
    fun stateRestoreRejectsAnApparentlyEmptyTargetWithRetainedRecords() = checkRestoreTargetDirectory(history = false)

    @Test
    fun historyMergeRejectsReplacingARecordHiddenFromTheDirectory() = checkRestoreTargetDirectory(history = true, merge = true)

    @Test
    fun historyMergeRejectsHiddenCurrentRowsBeforeReplay() = checkRestoreTargetDirectory(true, true, CurrentOnly)

    @Test
    fun historyMergeRejectsHiddenRetainedRowsBeforeReplay() = checkRestoreTargetDirectory(true, true, HistoryOnly)

    private fun checkRestoreTargetDirectory(history: Boolean, merge: Boolean = false, evidence: RestoreTargetEvidence = CurrentAndHistory) = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        assertRestoreRefusesAnIncompleteTargetDirectory(
            history = history,
            merge = merge,
            canReadRetainedHistory = history && evidence != CurrentOnly,
            open = { model -> IndexedDbDataStore.open("restore-hidden-record-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = history) },
            removeCurrentKey = { store, key ->
                store.byteStore.delete("k:1", key)
                val tablesToClear = when (evidence) {
                    CurrentAndHistory -> emptyList()
                    CurrentOnly -> listOf("c:1", "ht:1")
                    HistoryOnly -> listOf("t:1", "c:1")
                }
                val prefix = createObjectRowKeyPrefix(key)
                for (table in tablesToClear) {
                    val rows = store.byteStore.scan(table, startKey = prefix, endKey = keyPrefixUpperBound(prefix), includeEnd = false)
                    store.byteStore.writeBatch(rows.map { (row, _) -> IndexedDbWriteOperation.Delete(table, row) })
                }
            },
            readPrimaryEvidence = { store, key ->
                val prefix = createObjectRowKeyPrefix(key)
                val tables = if (history) listOf("t:1", "ht:1", "c:1") else listOf("t:1")
                tables.flatMap { table ->
                    store.byteStore.scan(table, startKey = prefix, endKey = keyPrefixUpperBound(prefix), includeEnd = false)
                        .map { (row, value) -> Bytes(row) to Bytes(value) }
                }
            },
        )
    }

    @Test
    fun updateHistoryRejectsAChangeWhoseExactSnapshotIsMissing() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("history-filter-snapshot-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(
                model.create { value with "haha original" },
            )).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with "haha changed"))),
            ).statuses.single()).version
            val requests = listOf(
                model.scanUpdateHistory(fromVersion = changed, toVersion = changed),
                model.scanUpdateHistory(where = Equals(ref with "haha changed"), fromVersion = changed, toVersion = changed),
            )
            for (request in requests) assertIs<ChangeUpdate<SimpleMarykModel>>(store.execute(request).updates.single())
            store.byteStore.delete("ht:1", createHistoricSnapshotRowKey(added.key.bytes, changed))
            assertEquals("haha original", store.execute(model.get(added.key, toVersion = changed)).values.single().values[ref])
            for (request in requests) assertFailsWith<StorageException> { store.execute(request) }
        } finally {
            store.close()
        }
    }

    @Test
    fun deletionMarkerCannotHideARecordThatStillHasCreationEvidence() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open("history-false-removal-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(
                model.create { value with "haha retained" },
            )).statuses.single())
            assertNotNull(store.byteStore.get("c:1", createChangeLogRowKey(added.key.bytes, added.version)))
            store.byteStore.delete("ht:1", createHistoricSnapshotRowKey(added.key.bytes, added.version))
            store.byteStore.put("uh:1", createUpdateHistoryRowKey(added.version, added.key.bytes), byteArrayOf(1))
            assertEquals(added.key, store.execute(model.get(added.key)).values.single().key)
            assertFailsWith<StorageException> {
                store.execute(model.getUpdateHistory(added.key, fromVersion = added.version, toVersion = added.version))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun backupRefusesAFieldlessRecordMissingFromTheDirectory() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = FieldlessBackupRecord
        for (history in listOf(false, true)) {
            val store = IndexedDbDataStore.open(
                "fieldless-backup-directory-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = history,
            )
            try {
                val record = assertIs<AddSuccess<FieldlessBackupRecord>>(store.execute(model.add(model.create {})).statuses.single())
                assertTrue(store.byteStore.scan("t:1", limit = 1u).isEmpty())
                assertNotNull(store.byteStore.get("c:1", createChangeLogRowKey(record.key.bytes, record.version)))
                store.byteStore.delete("k:1", record.key.bytes)
                val state = SerializedStateBackup(store)
                val stateFailure = runCatching { store.backupState(state) }.exceptionOrNull()
                assertFalse(state.completed, "State backup omitted a known fieldless record")
                assertIs<StorageException>(stateFailure)
                if (history) {
                    assertEquals(record.key, store.execute(model.get(record.key, toVersion = record.version)).values.single().key)
                    var completed = false
                    val writer = object : DataStoreBackupWriter {
                        override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                        override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                        override suspend fun complete() { completed = true }
                    }
                    val failure = runCatching { store.backup(writer, snapshotVersion = record.version + 1uL) }.exceptionOrNull()
                    assertFalse(completed, "History backup omitted a known fieldless record")
                    assertIs<StorageException>(failure)
                }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun historyBackupRefusesARecordMissingFromRetainedSnapshots() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        assertHistoryBackupRefusesMissingPrimaryCoverage(
            open = { model ->
                IndexedDbDataStore.open("backup-missing-snapshot-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
            },
            removePrimaryEvidence = { store, key, version ->
                store.byteStore.delete("ht:1", createHistoricSnapshotRowKey(key, version))
            },
            retainedHistory = false,
        )
    }

    @Test
    fun historyBackupChecksUnmatchedIndexKeysForHardDeleteMarkers() = runTest {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open(
            "backup-index-keys-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            suspend fun addRecord(label: String) = assertIs<AddSuccess<SimpleMarykModel>>(
                store.execute(model.add(model.create { value with label })).statuses.single(),
            )
            val retained = addRecord("haha retained")
            val removed = addRecord("haha removed")
            val deleted = assertIs<DeleteSuccess<SimpleMarykModel>>(
                store.execute(model.delete(removed.key, hardDelete = true)).statuses.single(),
            )
            store.backup(MemoryBackup(), snapshotVersion = deleted.version + 1uL)
            val unmatched = createUpdateHistoryRowKey(deleted.version, retained.key.bytes)
            store.byteStore.put("uh:1", unmatched, byteArrayOf(0))
            val failure = assertFailsWith<StorageException> {
                store.backup(MemoryBackup(), snapshotVersion = deleted.version + 1uL)
            }
            assertTrue(failure.message.orEmpty().contains("no retained snapshot"))
        } finally {
            store.close()
        }
    }

    @Test
    fun historyBackupRefusesAChangeLogThatDisagreesWithTheSnapshot() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open(
            "backup-history-content-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true,
        )
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                model.add(model.create { value with "haha before" }),
            ).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(model.change(
                added.key.change(Change(model.ref { value } with "haha after")),
            )).statuses.single()).version
            val incomplete = DataObjectVersionedChange(added.key, changes = listOf(VersionedChanges(changed, emptyList())))
            store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Put(
                "c:1", createChangeLogRowKey(added.key.bytes, changed), encodeVersionedChange(model, incomplete),
            )))
            val retained = store.execute(model.get(added.key, toVersion = changed)).values.single()
            assertEquals("haha after", retained.values[model.ref { value }])
            assertEquals(changed, retained.lastVersion)

            var completed = false
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                override suspend fun complete() { completed = true }
            }
            assertFailsWith<RequestException> { store.backup(writer, snapshotVersion = changed + 1uL) }
            assertFalse(completed)
        } finally {
            store.close()
        }
    }

    @Test
    fun historyBackupRefusesAMissingIntermediateRevision() = runTest(timeout = 3.minutes) {
        checkIntermediateHistory(changeRowPresent = false)
    }

    @Test
    fun historyBackupRefusesAnIncorrectIntermediateRevision() = runTest(timeout = 3.minutes) {
        checkIntermediateHistory(changeRowPresent = true)
    }

    @Test
    fun historyBackupRefusesAnIntermediateChangeWithoutItsSnapshot() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("backup-intermediate-snapshot-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(
                model.create { value with "haha original" },
            )).statuses.single())
            suspend fun change(text: String): ULong = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with text))),
            ).statuses.single()).version
            val intermediate = change("haha intermediate")
            val newest = change("haha latest")
            store.byteStore.delete("ht:1", createHistoricSnapshotRowKey(added.key.bytes, intermediate))
            assertEquals("haha original", store.execute(model.get(added.key, toVersion = intermediate)).values.single().values[ref])
            assertEquals("haha latest", store.execute(model.get(added.key, toVersion = newest)).values.single().values[ref])
            val changes = store.execute(model.getChanges(added.key, maxVersions = 10u)).changes.single().changes
            assertTrue(changes.any { it.version == intermediate })

            var completed = false
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                override suspend fun complete() { completed = true }
            }
            assertFailsWith<StorageException> { store.backup(writer, snapshotVersion = newest + 1uL) }
            assertFalse(completed)
        } finally {
            store.close()
        }
    }

    private suspend fun checkIntermediateHistory(changeRowPresent: Boolean) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("backup-intermediate-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(
                model.create { value with "haha original" },
            )).statuses.single())
            suspend fun change(text: String): ULong = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with text))),
            ).statuses.single()).version
            val intermediate = change("haha intermediate")
            val newest = change("haha latest")
            val rowKey = createChangeLogRowKey(added.key.bytes, intermediate)
            if (changeRowPresent) {
                val wrong = DataObjectVersionedChange(added.key, changes = listOf(
                    VersionedChanges(intermediate, listOf(Change(ref with "haha incorrect"))),
                ))
                store.byteStore.put("c:1", rowKey, encodeVersionedChange(model, wrong))
            } else store.byteStore.delete("c:1", rowKey)
            assertEquals("haha intermediate", store.execute(model.get(added.key, toVersion = intermediate)).values.single().values[ref])
            assertEquals("haha latest", store.execute(model.get(added.key, toVersion = newest)).values.single().values[ref])

            var completed = false
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                override suspend fun complete() { completed = true }
            }
            assertFailsWith<RequestException> { store.backup(writer, snapshotVersion = newest + 1uL) }
            assertFalse(completed)
        } finally {
            store.close()
        }
    }

    @Test
    fun hardDeleteErasesBothCopiesOfEachChange() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("erase-history-${Random.nextInt()}",
            mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })
            ).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(SimpleMarykModel.change(
                added.key.change(Change(SimpleMarykModel.ref { value } with "haha2"))
            )).statuses.single())
            val key = added.key.bytes
            val versions = listOf(added.version, changed.version)
            for (version in versions) {
                assertNotNull(store.byteStore.get("uh:1", createUpdateHistoryRowKey(version, key)))
            }
            val deleted = assertIs<DeleteSuccess<SimpleMarykModel>>(store.execute(
                SimpleMarykModel.delete(added.key, hardDelete = true)
            ).statuses.single())
            for (version in versions) {
                assertNull(store.byteStore.get("c:1", createChangeLogRowKey(key, version)))
                assertNull(store.byteStore.get("uh:1", createUpdateHistoryRowKey(version, key)))
            }
            assertContentEquals(byteArrayOf(1), store.byteStore.get("uh:1", createUpdateHistoryRowKey(deleted.version, key)))
        } finally {
            store.close()
        }
    }

    @Test
    fun historyRejectsFuturePayloadVersionUnderOlderRowKey() = runTest(timeout = 3.minutes) {
        verifyCorruptPayload { key, version ->
            DataObjectVersionedChange(key = key, changes = listOf(VersionedChanges(version + 1uL, listOf(Change(SimpleMarykModel.ref { value } with "future")))))
        }
    }

    @Test
    fun historyRejectsPayloadForAnotherRecord() = runTest(timeout = 3.minutes) {
        verifyCorruptPayload { _, version ->
            DataObjectVersionedChange(key = SimpleMarykModel.key(SimpleMarykModel.create { value with "other" }),
                changes = listOf(VersionedChanges(version, listOf(Change(SimpleMarykModel.ref { value } with "other")))))
        }
    }

    @Test
    fun historyRejectsMultipleRevisionsUnderOneRowKey() = runTest(timeout = 3.minutes) {
        verifyCorruptPayload { key, version ->
            DataObjectVersionedChange(key = key, changes = listOf(
                VersionedChanges(version, listOf(Change(SimpleMarykModel.ref { value } with "first"))),
                VersionedChanges(version + 1uL, listOf(Change(SimpleMarykModel.ref { value } with "second"))),
            ))
        }
    }

    @Test
    fun historyRejectsAChangeDisguisedAsTheCreationRevision() = runTest(timeout = 3.minutes) {
        verifyCorruptPayload(validJournalPayload = true) { key, version ->
            DataObjectVersionedChange(key, changes = listOf(
                VersionedChanges(version, listOf(Change(SimpleMarykModel.ref { value } with "wrong creation"))),
            ))
        }
    }

    @Test
    fun historyRejectsAConflictingIndexPayloadAndRepairsItFromTheChangeLog() = checkConflictingPayload(corruptIndex = true)

    @Test
    fun repairDoesNotCopyAConflictingChangeLogOverTheHistoryIndex() = checkConflictingPayload(corruptIndex = false)

    @Test
    fun repairDoesNotRebuildAMissingIndexEntryFromADamagedChangeLog() = checkConflictingPayload(corruptIndex = false, missingIndex = true)

    @Test
    fun verificationRejectsMatchingCopiesThatDoNotReproduceTheSnapshot() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val reference = model.ref { value }
        val store = IndexedDbDataStore.open(
            "matching-invalid-history-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(model.create { value with "haha before" })).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(model.change(
                added.key.change(Change(reference with "haha after")),
            )).statuses.single()).version
            val changeRow = createChangeLogRowKey(added.key.bytes, changed)
            val indexRow = createUpdateHistoryRowKey(changed, added.key.bytes)
            val corrupt = encodeVersionedChange(model, DataObjectVersionedChange(added.key, changes = listOf(
                VersionedChanges(changed, listOf(Change(reference with "haha wrong"))),
            )))
            store.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Put("c:1", changeRow, corrupt),
                IndexedDbWriteOperation.Put("uh:1", indexRow, corrupt),
            ))

            assertFalse(store.verifyUpdateHistoryIndex(1u))
            assertFailsWith<StorageException> { store.repairUpdateHistoryIndex(1u) }
            assertContentEquals(corrupt, store.byteStore.get("uh:1", indexRow))
            assertContentEquals(corrupt, store.byteStore.get("c:1", changeRow))
            assertEquals("haha after", store.execute(model.get(added.key, toVersion = changed)).values.single().values[reference])
        } finally {
            store.close()
        }
    }

    @Test
    fun historyValidatesASurvivingIndexPayloadAgainstSnapshots() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val reference = model.ref { value }
        val store = IndexedDbDataStore.open(
            "surviving-history-payload-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(model.create { value with "haha before" })).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(model.change(
                added.key.change(Change(reference with "haha after")),
            )).statuses.single()).version
            val changeRow = createChangeLogRowKey(added.key.bytes, changed)
            val indexRow = createUpdateHistoryRowKey(changed, added.key.bytes)
            val history = model.getUpdateHistory(added.key, fromVersion = changed, toVersion = changed)
            val scan = model.scanUpdateHistory(fromVersion = changed, toVersion = changed)
            store.byteStore.delete("c:1", changeRow)
            for (response in listOf(store.execute(history), store.execute(scan))) {
                val update = assertIs<ChangeUpdate<SimpleMarykModel>>(response.updates.single())
                assertEquals(listOf(Change(reference with "haha after")), update.changes)
            }
            assertTrue(store.verifyUpdateHistoryIndex(1u))
            store.byteStore.put("c:1", changeRow, byteArrayOf())
            assertFailsWith<StorageException> { store.execute(scan) }
            val excluded = model.scanUpdateHistory(where = Equals(reference with "haha before"), fromVersion = changed, toVersion = changed)
            assertTrue(store.execute(excluded).updates.isEmpty())
            store.byteStore.delete("c:1", changeRow)

            val wrong = DataObjectVersionedChange(added.key, changes = listOf(
                VersionedChanges(changed, listOf(Change(reference with "haha wrong"))),
            ))
            val corrupt = encodeVersionedChange(model, wrong)
            store.byteStore.put("uh:1", indexRow, corrupt)
            assertFailsWith<StorageException> { store.execute(history) }
            assertFalse(store.verifyUpdateHistoryIndex(1u))
            assertFailsWith<StorageException> { store.repairUpdateHistoryIndex(1u) }
            assertContentEquals(corrupt, store.byteStore.get("uh:1", indexRow))

            store.byteStore.put("c:1", changeRow, corrupt)
            store.byteStore.put("uh:1", indexRow, byteArrayOf(1))
            assertFailsWith<StorageException> { store.execute(history) }
        } finally {
            store.close()
        }
    }

    private fun checkConflictingPayload(corruptIndex: Boolean, missingIndex: Boolean = false) = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val store = IndexedDbDataStore.open(
            "conflicting-history-payload-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(model.create { value with "haha before" })).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(model.change(
                added.key.change(Change(model.ref { value } with "haha after")),
            )).statuses.single()).version
            val changeRow = createChangeLogRowKey(added.key.bytes, changed)
            val indexRow = createUpdateHistoryRowKey(changed, added.key.bytes)
            val original = assertNotNull(store.byteStore.get("uh:1", indexRow))
            val wrongChange = DataObjectVersionedChange(added.key, changes = listOf(
                VersionedChanges(changed, listOf(Change(model.ref { value } with "haha wrong"))),
            ))
            val wrongPayload = encodeVersionedChange(model, wrongChange)
            if (corruptIndex) store.byteStore.put("uh:1", indexRow, wrongPayload)
            else store.byteStore.put("c:1", changeRow, wrongPayload)
            if (missingIndex) store.byteStore.delete("uh:1", indexRow)

            val history = model.getUpdateHistory(added.key, fromVersion = changed, toVersion = changed)
            if (missingIndex) {
                assertTrue(store.execute(history).updates.isEmpty())
                assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(history) }
            } else {
                assertFailsWith<StorageException> { store.execute(history) }
            }
            assertFalse(store.verifyUpdateHistoryIndex(1u))

            assertEquals(listOf(added.version), store.execute(
                model.getChanges(added.key, toVersion = added.version),
            ).changes.single().changes.map { it.version })
            assertFailsWith<StorageException> { store.execute(model.getChanges(added.key, fromVersion = changed)) }
            assertFailsWith<StorageException> { store.execute(model.scanChanges(fromVersion = changed)) }
            assertFailsWith<StorageException> { store.execute(model.getUpdates(added.key, fromVersion = changed)) }
            assertFailsWith<StorageException> { store.execute(model.scanUpdates(fromVersion = changed)) }

            if (corruptIndex) {
                store.repairUpdateHistoryIndex(1u)
                assertTrue(store.verifyUpdateHistoryIndex(1u))
                val event = assertIs<ChangeUpdate<SimpleMarykModel>>(store.execute(history).updates.single())
                assertEquals(listOf(Change(model.ref { value } with "haha after")), event.changes)
            } else {
                assertFailsWith<StorageException> { store.repairUpdateHistoryIndex(1u) }
            }
            assertContentEquals(original.takeUnless { missingIndex }, store.byteStore.get("uh:1", indexRow))
            if (missingIndex) {
                store.byteStore.put("c:1", changeRow, original)
                suspend fun readSurvivingChange() = store.execute(
                    model.getChanges(added.key, fromVersion = changed)
                ).changes.single().changes.single()

                val expected = VersionedChanges(changed, listOf(Change(model.ref { value } with "haha after")))
                assertEquals(expected, readSurvivingChange())
                store.byteStore.delete("ht:1", createHistoricSnapshotRowKey(added.key.bytes, changed))
                assertEquals(expected, readSurvivingChange())
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun changeAndUpdateReadsRejectMissingRevisionWithinRequestedHistory() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("missing-middle-change-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(model.add(model.create { value with "haha first" })).statuses.single())
            suspend fun change(text: String): ULong = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with text))),
            ).statuses.single()).version
            val missing = change("haha middle")
            val latest = change("haha newest")
            store.byteStore.delete("c:1", createChangeLogRowKey(added.key.bytes, missing))

            assertEquals(listOf(latest), store.execute(model.getChanges(added.key, fromVersion = latest)).changes.single().changes.map { it.version })
            assertFailsWith<StorageException> { store.execute(model.getChanges(added.key, maxVersions = 2u)) }
            assertFailsWith<StorageException> { store.execute(model.scanChanges(maxVersions = 2u)) }
            assertFailsWith<StorageException> { store.execute(model.getUpdates(added.key, maxVersions = 2u)) }
            assertFailsWith<StorageException> { store.execute(model.scanUpdates(maxVersions = 2u)) }
        } finally {
            store.close()
        }
    }

    @Test
    fun boundedChangeQueriesDoNotDecodeExcludedPayloads() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("excluded-history-payload-${Random.nextInt()}",
            mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })
            ).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(SimpleMarykModel.change(
                added.key.change(Change(SimpleMarykModel.ref { value } with "haha2"))
            )).statuses.single()).version
            for ((excluded, included) in listOf(added.version to changed, changed to added.version)) {
                val rowKey = createChangeLogRowKey(added.key.bytes, excluded)
                val original = assertNotNull(store.byteStore.get("c:1", rowKey))
                val corrupt = byteArrayOf(0xff.toByte())
                store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Put("c:1", rowKey, corrupt)))
                for (response in listOf(
                    store.execute(SimpleMarykModel.getChanges(added.key, fromVersion = included, toVersion = included)),
                    store.execute(SimpleMarykModel.scanChanges(fromVersion = included, toVersion = included)),
                )) assertEquals(listOf(included), response.changes.single().changes.map { it.version })
                for (response in listOf(
                    store.execute(SimpleMarykModel.getUpdates(added.key, fromVersion = included, toVersion = included)),
                    store.execute(SimpleMarykModel.scanUpdates(fromVersion = included, toVersion = included)),
                )) assertEquals(listOf(included), response.updates.filterNot { it is OrderedKeysUpdate }.map { it.version })
                assertContentEquals(corrupt, store.byteStore.get("c:1", rowKey))
                store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Put("c:1", rowKey, original)))
            }
        } finally { store.close() }
    }

    @Test
    fun latestChangesLeaveOlderPayloadConflictsToTheRequestedWindowOrAudit() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val model = SimpleMarykModel
        val ref = model.ref { value }
        val store = IndexedDbDataStore.open("bounded-latest-changes-${Random.nextInt()}",
            mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                model.add(model.create { value with "haha original" })
            ).statuses.single())
            suspend fun change(text: String) = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(
                model.change(added.key.change(Change(ref with text)))
            ).statuses.single()).version
            val old = change("haha older")
            val recent = (1..20).map { change("haha newer $it") }
            val original = createChangeLogRowKey(added.key.bytes, old)
            val conflicting = encodeVersionedChange(model, DataObjectVersionedChange(added.key, changes = listOf(
                VersionedChanges(old, listOf(Change(ref with "haha conflicting"))),
            )))
            store.byteStore.put("c:1", original, conflicting)

            val result = store.execute(model.getChanges(added.key, maxVersions = 1u)).changes.single().changes
            assertEquals(listOf(added.version, recent.last()), result.map { it.version })
            assertEquals(listOf(Change(ref with "haha newer 20")), result.last().changes)
            val projected = store.execute(model.getChanges(added.key, maxVersions = 1u, select = model.graph { listOf(value) }))
            assertEquals(recent.last(), projected.changes.single().changes.last().version)
            assertFailsWith<StorageException> {
                store.execute(model.getChanges(added.key, fromVersion = old, toVersion = old))
            }
            assertFalse(store.verifyUpdateHistoryIndex(1u))
        } finally {
            store.close()
        }
    }

    @Test
    fun historicReadsSkipMalformedSnapshotIdentitiesBeforeTheirLimit() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("malformed-snapshot-identity-${Random.nextInt()}",
            mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })
            ).statuses.single())
            val changed = assertIs<ChangeSuccess<SimpleMarykModel>>(store.execute(SimpleMarykModel.change(
                added.key.change(Change(SimpleMarykModel.ref { value } with "haha2"))
            )).statuses.single()).version
            val oldPayload = assertNotNull(store.byteStore.get("ht:1", createHistoricSnapshotRowKey(added.key.bytes, added.version)))
            val upper = changed + 1uL
            val malformed = createHistoricSnapshotRowKey(added.key.bytes, upper) + byteArrayOf(0)
            val malformedKeys = (0..259).map { malformed + byteArrayOf((it shr 8).toByte(), it.toByte()) } +
                listOf(malformed, createHistoricSnapshotRowKey(added.key.bytes, changed).dropLast(1).toByteArray())
            store.byteStore.writeBatch(malformedKeys.map { IndexedDbWriteOperation.Put("ht:1", it, oldPayload) })
            for (response in listOf(
                store.execute(SimpleMarykModel.get(added.key, toVersion = upper)),
                store.execute(SimpleMarykModel.scan(toVersion = upper, limit = 1u, allowTableScan = true)),
            )) {
                val visible = response.values.single()
                assertEquals("haha2", visible.values[SimpleMarykModel.ref { value }])
                assertEquals(changed, visible.lastVersion)
            }
            val referencedRows = assertNotNull(store.readStorageRows(SimpleMarykModel, added.key.bytes, upper))
            assertEquals("haha2", decodeStorageRowsToValues(SimpleMarykModel, referencedRows, null)
                ?.get(SimpleMarykModel.ref { value }))
            val changes = store.execute(SimpleMarykModel.getChanges(added.key, toVersion = upper, maxVersions = 2u))
            assertEquals(listOf(added.version, changed), changes.changes.single().changes.map { it.version })
            for (rowKey in malformedKeys) assertContentEquals(oldPayload, store.byteStore.get("ht:1", rowKey))
            assertEquals("haha", store.execute(SimpleMarykModel.get(added.key, toVersion = added.version))
                .values.single().values[SimpleMarykModel.ref { value }])
            assertEquals(0, store.execute(SimpleMarykModel.get(added.key, toVersion = added.version - 1uL)).values.size)
            assertEquals("haha2", store.execute(SimpleMarykModel.get(added.key))
                .values.single().values[SimpleMarykModel.ref { value }])
        } finally { store.close() }
    }

    @Test
    fun historicSnapshotsRejectMetadataOutsideTheirStoredRevision() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("snapshot-metadata-integrity-${Random.nextInt()}",
            mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })
            ).statuses.single())
            val rowKey = createHistoricSnapshotRowKey(added.key.bytes, added.version)
            val original = assertNotNull(store.byteStore.get("ht:1", rowKey))
            val rows = decodeHistoricSnapshot(original).second
            for (meta in listOf(
                IndexedDbRecordMeta(added.version, added.version + 1uL, false),
                IndexedDbRecordMeta(added.version + 1uL, added.version, false),
                IndexedDbRecordMeta(added.version, added.version - 1uL, false),
            )) {
                val corrupt = encodeHistoricSnapshot(meta, rows)
                store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Put("ht:1", rowKey, corrupt)))
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.get(added.key, toVersion = added.version)) }
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.scan(toVersion = added.version, allowTableScan = true)) }
                assertFailsWith<StorageException> { store.readStorageRows(SimpleMarykModel, added.key.bytes, added.version) }
                assertContentEquals(corrupt, store.byteStore.get("ht:1", rowKey))
                assertEquals(added.version, store.execute(SimpleMarykModel.get(added.key)).values.single().lastVersion)
            }
            store.byteStore.writeBatch(listOf(IndexedDbWriteOperation.Put("ht:1", rowKey, original)))
            assertEquals(added.version, store.execute(SimpleMarykModel.get(added.key, toVersion = added.version)).values.single().lastVersion)
        } finally { store.close() }
    }

    @Test
    fun commitJournalRejectsMalformedIdentityAndFutureEvent() = runTest(timeout = 3.minutes) {
        val key = SimpleMarykModel.key(SimpleMarykModel.create { value with "haha" })
        val version = 123uL
        val fields = IndexedDbSensitiveFieldSupport(mapOf(1u to SimpleMarykModel), null)
        val update = Update.Deletion(SimpleMarykModel, key, version, false)
        val encoded = encodeCommitJournalEntry(1u, update, null)
        val canonical = createCommitJournalKey(version, 0u)
        for (validKey in listOf(canonical, createCommitJournalKey(version + 1uL, 0u))) {
            val decoded = assertIs<Update.Deletion<SimpleMarykModel>>(
                decodeCommitJournalEntry(mapOf(1u to SimpleMarykModel), fields, validKey, encoded)
            )
            assertEquals(key, decoded.key)
            assertEquals(version, decoded.version)
            assertEquals(false, decoded.isHardDelete)
        }
        for (rowKey in listOf(
            createCommitJournalKey(version - 1uL, 0u),
            canonical.copyOf(ULong.SIZE_BYTES),
            canonical + byteArrayOf(0),
        )) {
            assertFailsWith<StorageException> {
                decodeCommitJournalEntry(mapOf(1u to SimpleMarykModel), fields, rowKey, encoded)
            }
        }
        assertFailsWith<StorageException> {
            decodeCommitJournalEntry(mapOf(1u to SimpleMarykModel), fields, canonical, encoded.dropLast(1).toByteArray())
        }
    }

    @Test
    fun commitJournalRejectsMismatchedSnapshotsAndExtraPayloadBytes() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val key = Key<SimpleMarykModel>(ByteArray(SimpleMarykModel.Meta.keyByteSize))
        val fields = IndexedDbSensitiveFieldSupport(models, null)
        val version = 20uL
        val journalKey = createCommitJournalKey(30uL, 0u)
        val values = SimpleMarykModel.create { value with "journal" }
        val addition = Update.Addition(SimpleMarykModel, key, version, values)
        val earlierCreation = encodeCurrentSnapshot(IndexedDbRecordMeta(19uL, version, false), emptyList())
        assertFailsWith<StorageException> { encodeCommitJournalEntry(1u, addition, earlierCreation) }
        val replicated = Update.Addition(SimpleMarykModel, key, version, values, false, 19uL)
        val replicatedEntry = encodeCommitJournalEntry(1u, replicated, earlierCreation)
        val restored = assertIs<Update.Addition<*>>(decodeCommitJournalEntry(models, fields, journalKey, replicatedEntry))
        assertEquals(19uL, restored.firstVersion)
        val snapshot = encodeCurrentSnapshot(IndexedDbRecordMeta(version, version, false), emptyList())
        val canonicalEntry = encodeCommitJournalEntry(1u, addition, snapshot)
        val header = canonicalEntry.copyOf(canonicalEntry.size - snapshot.size)
        for ((first, last) in listOf(20uL to 21uL, 21uL to 21uL)) {
            val damaged = header + encodeCurrentSnapshot(IndexedDbRecordMeta(first, last, false), emptyList())
            assertFailsWith<StorageException> { decodeCommitJournalEntry(models, fields, journalKey, damaged) }
        }
        val wrongDeletionState = encodeCurrentSnapshot(IndexedDbRecordMeta(version, version, true), emptyList())
        assertFailsWith<StorageException> { encodeCommitJournalEntry(1u, addition, wrongDeletionState) }
        val deletion = Update.Deletion(SimpleMarykModel, key, version, false)
        val deletionWithPayload = encodeCommitJournalEntry(1u, deletion, byteArrayOf(0))
        assertFailsWith<StorageException> { decodeCommitJournalEntry(models, fields, journalKey, deletionWithPayload) }

        val change = Update.Change(SimpleMarykModel, key, version, emptyList())
        val payload = encodeChangeJournalPayload(SimpleMarykModel, 1u, fields, key.bytes, version, null, emptyList())
        assertIs<Update.Change<*>>(decodeCommitJournalEntry(models, fields, journalKey, encodeCommitJournalEntry(1u, change, payload)))
        val damagedPayloads = listOf(
            payload + byteArrayOf(0),
            payload.copyOf().also { it[0] = 2 },
            payload.copyOf().also { it.fill((-1).toByte(), 1, 5) },
        )
        for (damaged in damagedPayloads) {
            val entry = encodeCommitJournalEntry(1u, change, damaged)
            assertFailsWith<StorageException> { decodeCommitJournalEntry(models, fields, journalKey, entry) }
        }
    }

    private suspend fun verifyCorruptPayload(
        validJournalPayload: Boolean = false,
        payload: (Key<SimpleMarykModel>, ULong) -> DataObjectVersionedChange<SimpleMarykModel>,
    ) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("stored-history-integrity-${Random.nextInt()}",
            mapOf(1u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<SimpleMarykModel>>(store.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })
            ).statuses.single())
            val historyKey = createUpdateHistoryRowKey(added.version, added.key.bytes)
            val changeKey = createChangeLogRowKey(added.key.bytes, added.version)
            val originalHistory = assertNotNull(store.byteStore.get("uh:1", historyKey))
            val originalChange = assertNotNull(store.byteStore.get("c:1", changeKey))
            val corrupt = encodeVersionedChange(SimpleMarykModel, payload(added.key, added.version))
            if (!validJournalPayload) {
                val fields = IndexedDbSensitiveFieldSupport(mapOf(1u to SimpleMarykModel), null)
                val journalPayload = encodeChangeJournalPayload(SimpleMarykModel, 1u, fields,
                    added.key.bytes, added.version, corrupt, emptyList())
                val journalEntry = encodeCommitJournalEntry(1u,
                    Update.Change(SimpleMarykModel, added.key, added.version, emptyList()), journalPayload)
                assertFailsWith<StorageException> {
                    decodeCommitJournalEntry(mapOf(1u to SimpleMarykModel), fields,
                        createCommitJournalKey(added.version, 0u), journalEntry)
                }
            }
            store.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Put("uh:1", historyKey, corrupt),
                IndexedDbWriteOperation.Put("c:1", changeKey, corrupt),
            ))
            for (upper in listOf(null, added.version)) {
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.getUpdateHistory(added.key, toVersion = upper)) }
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.scanUpdateHistory(toVersion = upper)) }
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.getChanges(added.key, toVersion = upper)) }
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.scanChanges(toVersion = upper)) }
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.getUpdates(added.key, toVersion = upper)) }
                assertFailsWith<StorageException> { store.execute(SimpleMarykModel.scanUpdates(toVersion = upper)) }
            }
            assertContentEquals(corrupt, store.byteStore.get("uh:1", historyKey))
            assertContentEquals(corrupt, store.byteStore.get("c:1", changeKey))
            store.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Put("uh:1", historyKey, originalHistory),
                IndexedDbWriteOperation.Put("c:1", changeKey, originalChange),
            ))
            assertEquals(listOf(added.version), store.execute(SimpleMarykModel.getUpdateHistory(added.key)).updates.map { it.version })
        } finally { store.close() }
    }
}
