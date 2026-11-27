package maryk.datastore.test

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.withVerifiedRecordInventory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertIs

/** A replacement can have the same archived revisions as the record it replaces. */
suspend fun assertCurrentInventoryRejectsSameRevisionReplacement(store: IsDataStore) {
    val model = LaggedSnapshotRecord
    val key = model.key(ByteArray(model.Meta.keyByteSize) { 7 })
    val restore = assertIs<StateBackupDataStore>(store)
    val compactor = assertIs<ReplicationTombstoneCompactor>(store)
    suspend fun importState(item: String) {
        val record = ValuesWithMetaData(
            key = key, firstVersion = 8uL, lastVersion = 10uL, isDeleted = false,
            values = model.create {
                enabled with "yes"
                rank with "one"
                items with listOf(item)
            },
        )
        @Suppress("UNCHECKED_CAST")
        restore.restoreStateVersion(model, listOf(record as ValuesWithMetaData<IsRootDataModel>), emptyMap())
    }
    importState("before export")
    assertFailsWith<RequestException> {
        store.withVerifiedRecordInventory {
            scan(model, toVersion = null, batchSize = 1u, filterSoftDeleted = false) { rows ->
                val old = rows.single()
                assertEquals(listOf("before export"), old.values { model.items })
                val deleted = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
                    store.execute(model.delete(key, hardDelete = true)).statuses.single(),
                )
                compactor.compactReplicationTombstones(deleted.version)
                importState("replacement")
                val replacement = store.execute(model.get(key)).values.single()
                assertEquals(old.key, replacement.key)
                assertEquals(old.firstVersion, replacement.firstVersion)
                assertEquals(old.lastVersion, replacement.lastVersion)
                assertEquals(listOf("replacement"), replacement.values { items })
            }
        }
    }
}

/** A fixed-cutoff backup must detect changed intermediate history even when its head still agrees. */
suspend fun assertHistoryBackupVerifiesTheExportedRevisions(store: IsDataStore, replace: Boolean) {
    val model = LaggedSnapshotRecord
    val key = model.key(ByteArray(model.Meta.keyByteSize) { 6 })
    val compactor = assertIs<ReplicationTombstoneCompactor>(store)
    val items = model.ref { items }
    suspend fun install(intermediate: String) {
        val revisions = listOf(
            VersionedChanges(8uL, listOf(ObjectCreate, Change(model.ref { enabled } with "yes",
                model.ref { rank } with "one", items with listOf("start")))),
            VersionedChanges(9uL, listOf(Change(items with listOf(intermediate)))),
            VersionedChanges(10uL, listOf(Change(items with listOf("same head")))),
        )
        store.processUpdate(UpdateResponse(model, InitialChangesUpdate(11uL,
            listOf(DataObjectVersionedChange(key, changes = revisions)))))
        assertEquals(listOf(intermediate), store.execute(model.get(key, toVersion = 9uL)).values.single().values[items])
    }
    install("original intermediate")
    val archive = AtomicRestoreBackup()
    var completed = false
    val writer = object : DataStoreBackupWriter by archive {
        override suspend fun write(chunk: DataStoreBackupChunk) {
            archive.write(chunk)
            if (replace) {
                val removed = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
                    store.execute(model.delete(key, hardDelete = true)).statuses.single(),
                )
                compactor.compactReplicationTombstones(removed.version)
                install("replacement intermediate")
            } else {
                assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(
                    model.change(key.change(Change(items with listOf("after cutoff")))),
                ).statuses.single())
            }
            val head = store.execute(model.get(key, toVersion = 10uL)).values.single()
            assertEquals(8uL, head.firstVersion)
            assertEquals(10uL, head.lastVersion)
            assertEquals(listOf("same head"), head.values[items])
        }

        override suspend fun complete() {
            completed = true
            archive.complete()
        }
    }
    if (replace) {
        assertFailsWith<RequestException> { store.backup(writer, snapshotVersion = 11uL, batchSize = 1u) }
        assertFalse(completed)
    } else {
        store.backup(writer, snapshotVersion = 11uL, batchSize = 1u)
        assertTrue(completed)
        assertEquals(listOf(8uL, 9uL, 10uL), archive.chunks.single().records.single().changes.map { it.version })
    }
}
