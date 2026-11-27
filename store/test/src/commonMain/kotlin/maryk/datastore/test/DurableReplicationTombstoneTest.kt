package maryk.datastore.test

import kotlin.test.assertNull
import maryk.core.exceptions.StorageException
import kotlinx.datetime.LocalDateTime
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.test.models.Log
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DurableReplicationTombstoneTest {
    private val timestamp = LocalDateTime(2022, 2, 4, 0, 0)
    private val values = Log("durable replication tombstone", timestamp = timestamp)
    private val key = Log.key(values)

    suspend fun writeHardDelete(dataStore: IsDataStore) {
        dataStore.processUpdate(
            UpdateResponse(
                dataModel = Log,
                update = AdditionUpdate(key, 10uL, 10uL, 1, false, values),
            )
        )
        dataStore.processUpdate(
            UpdateResponse(
                dataModel = Log,
                update = RemovalUpdate(key, 20uL, HardDelete),
            )
        )
    }

    suspend fun replayStaleAdd(dataStore: IsDataStore) {
        dataStore.processUpdate(
            UpdateResponse(
                dataModel = Log,
                update = AdditionUpdate(key, 10uL, 10uL, 1, false, values),
            )
        )
        assertTrue(dataStore.execute(Log.get(key)).values.isEmpty())
    }

    suspend fun scanReconcilesRetainedDeletion(dataStore: IsDataStore, fromVersion: ULong = 11uL) {
        val updates = dataStore.execute(Log.scanUpdates(fromVersion = fromVersion, orderedKeys = listOf(key))).updates
        assertEquals(RemovalUpdate(key, 20uL, HardDelete), updates.filterIsInstance<RemovalUpdate<*>>().singleOrNull())
    }

    suspend fun getReturnsRetainedDeletion(dataStore: IsDataStore) {
        val updates = dataStore.execute(Log.getUpdates(key, fromVersion = 11uL)).updates
        assertEquals(RemovalUpdate(key, 20uL, HardDelete), updates.filterIsInstance<RemovalUpdate<*>>().singleOrNull())
    }

    suspend fun scanDoesNotInventADeletionOutsideTheWindow(dataStore: IsDataStore) {
        val updates = dataStore.execute(Log.scanUpdates(fromVersion = 21uL, orderedKeys = listOf(key))).updates
        assertEquals(NotInRange, updates.filterIsInstance<RemovalUpdate<*>>().single().reason)
    }
}

suspend fun <S : IsDataStore> assertBackfillRejectsHiddenRecord(
    open: suspend () -> S,
    removeDirectoryAndPrepareBackfill: suspend (S, Key<Log>, ULong) -> ByteArray,
    restoreDirectoryAndReadTombstone: suspend (Key<Log>, ByteArray) -> ByteArray?,
) {
    val values = Log("surviving primary data", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val store = open()
    val (key, directory) = try {
        val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(values)).statuses.single())
        added.key to removeDirectoryAndPrepareBackfill(store, added.key, added.version + 1uL)
    } finally {
        store.close()
    }
    val attempt = runCatching { open().close() }
    assertNull(restoreDirectoryAndReadTombstone(key, directory), "Reopening must not write a false replication tombstone")
    assertIs<StorageException>(attempt.exceptionOrNull())
    val recovered = open()
    try {
        assertEquals(values, recovered.execute(Log.get(key)).values.single().values)
    } finally {
        recovered.close()
    }
}

suspend fun <S : IsDataStore> assertTombstoneBackfillPreservesLiveReplication(
    open: suspend () -> S,
    prepare: suspend (S, Key<Log>, ULong, RemovalUpdate<Log>) -> Unit,
    hasTombstone: suspend (S, Key<Log>) -> Boolean,
) {
    val live = Log("live", timestamp = LocalDateTime(2026, 2, 4, 0, 0))
    val deleted = Log("deleted", timestamp = LocalDateTime(2026, 2, 4, 1, 0))
    val (current, erased) = open().let { store ->
        try {
            val records = store.execute(Log.add(live, deleted)).statuses.map { assertIs<AddSuccess<Log>>(it) }
            val erased = assertIs<DeleteSuccess<Log>>(store.execute(Log.delete(records.last().key, hardDelete = true)).statuses.single())
            prepare(store, records.first().key, records.first().version + 100uL, RemovalUpdate(records.last().key, erased.version, HardDelete))
            records.first() to records.last()
        } finally {
            store.close()
        }
    }
    val rebuilt = open()
    try {
        replayChangeAndSoftDelete(rebuilt, current)
        assertFalse(hasTombstone(rebuilt, current.key))
        assertTrue(hasTombstone(rebuilt, erased.key))
        rebuilt.processUpdate(UpdateResponse(Log, AdditionUpdate(erased.key, erased.version, erased.version, 0, false, deleted)))
        assertTrue(rebuilt.execute(Log.get(erased.key)).values.isEmpty())
    } finally {
        rebuilt.close()
    }
}

suspend fun assertLiveReplicationUsesTheRecordRevision(
    store: IsDataStore,
    writeTombstone: suspend (Key<Log>, ULong) -> Unit,
) {
    val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("live"))).statuses.single())
    writeTombstone(added.key, added.version + 100uL)
    replayChangeAndSoftDelete(store, added)
}

private suspend fun replayChangeAndSoftDelete(store: IsDataStore, added: AddSuccess<Log>) {
    val next = added.version + 1uL
    store.processUpdate(UpdateResponse(Log, ChangeUpdate(
        added.key, next, 0, listOf(Change(Log.message.ref() with "replicated edit")),
    )))
    val changed = store.execute(Log.get(added.key)).values.single()
    assertEquals("replicated edit", changed.values { message })
    assertEquals(next, changed.lastVersion)
    store.processUpdate(UpdateResponse(Log, RemovalUpdate(added.key, next + 1uL, SoftDelete)))
    val deleted = store.execute(Log.get(added.key, filterSoftDeleted = false)).values.single()
    assertTrue(deleted.isDeleted)
    assertEquals(next + 1uL, deleted.lastVersion)
}
