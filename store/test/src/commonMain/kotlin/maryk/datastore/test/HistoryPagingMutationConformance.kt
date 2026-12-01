package maryk.datastore.test

import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Prefix
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.UpdateHistoryIndexMaintenance
import maryk.datastore.shared.readVerifiedUpdateHistory
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.backup
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.restore
import maryk.lib.extensions.compare.compareTo
import maryk.test.models.Log
import maryk.test.models.Severity
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

object HistoryFilterOwner : RootDataModel<HistoryFilterOwner>() {
    val name by string(1u)
    val target by reference(2u, dataModel = { LiveReferencedRecord })
}

val historyPagingMutationModels = mapOf(1u to Log, 2u to HistoryFilterOwner, 3u to LiveReferencedRecord)

/** A matching final value must not hide either change on disk or in a portable history backup. */
suspend fun assertRevertedValueHistory(open: suspend (String) -> IsDataStore) {
    suspend fun withStore(name: String, block: suspend (IsDataStore) -> Unit) {
        val store = open(name)
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    val original = Log("Alice", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val key = Log.key(original)
    val versions = mutableListOf<ULong>()
    val edits = listOf("Bob", "Alice").map { Change(Log.ref { message } with it) }

    suspend fun checkPages(store: IsDataStore, betweenPages: suspend () -> Unit = {}) {
        assertEquals(original, store.execute(Log.get(key)).values.single().values)
        val scan = Log.scanUpdateHistory(toVersion = versions.last(), limit = 1u)
        val newest = store.readVerifiedUpdateHistory(scan)
        val reverted = assertIs<ChangeUpdate<Log>>(newest.updates.single())
        assertEquals(key, reverted.key)
        assertEquals(versions[2], reverted.version)
        assertEquals(listOf(edits[1]), reverted.changes)

        betweenPages()
        val middle = store.readVerifiedUpdateHistory(scan.copy(cursor = assertNotNull(newest.nextCursor)))
        val changed = assertIs<ChangeUpdate<Log>>(middle.updates.single())
        assertEquals(key, changed.key)
        assertEquals(versions[1], changed.version)
        assertEquals(listOf(edits[0]), changed.changes)

        val oldest = store.readVerifiedUpdateHistory(scan.copy(cursor = assertNotNull(middle.nextCursor)))
        val creation = assertIs<AdditionUpdate<Log>>(oldest.updates.single())
        assertEquals(key, creation.key)
        assertEquals(versions.first(), creation.version)
        assertEquals(original, creation.values)
        assertNull(oldest.nextCursor)
    }

    withStore("source") { store ->
        versions += assertIs<AddSuccess<Log>>(store.execute(Log.add(original)).statuses.single()).version
        for (edit in edits) {
            versions += assertIs<ChangeSuccess<Log>>(store.execute(Log.change(key.change(edit))).statuses.single()).version
        }
        val unrelated = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("other", Severity.ERROR))).statuses.single())
        checkPages(store) {
            assertIs<DeleteSuccess<Log>>(store.execute(Log.delete(unrelated.key, hardDelete = true)).statuses.single())
        }
    }
    withStore("source") { reopened ->
        checkPages(reopened)
        val archive = SerializedBackup(reopened)
        reopened.backup(archive, snapshotVersion = versions.last() + 1uL)
        withStore("restored") { target ->
            assertEquals(1uL, target.restore(archive).records)
            checkPages(target)
            val scan = Log.scanUpdateHistory(toVersion = versions.last(), limit = 1u)
            val cursor = assertNotNull(target.readVerifiedUpdateHistory(scan).nextCursor)
            assertIs<DeleteSuccess<Log>>(target.execute(Log.delete(key, hardDelete = true)).statuses.single())
            assertFailsWith<StorageException> { target.readVerifiedUpdateHistory(scan.copy(cursor = cursor)) }
        }
    }
}

suspend fun assertRestoredHistoryPagingRejectsErasure(
    source: IsDataStore,
    reader: IsDataStore,
    writer: IsDataStore,
    forgetSourceLifetime: suspend (Key<Log>) -> Unit,
) {
    val key = seedHistoryForRecovery(source)
    forgetSourceLifetime(key)
    val archive = SerializedBackup(source)
    // The fixture controls all writes and knows its exclusive version boundary.
    source.backup(archive, snapshotVersion = 21uL)
    assertEquals(1uL, writer.restore(archive).records)

    assertRecoveredHistoryRejectsErasure(reader, writer, key, replayedVersions = emptyList()) {
        assertFailsWith<StorageException> { writer.restore(archive, requireEmpty = false) }
    }
}

suspend fun assertHistoryRestoreRejectsConflictingNewerLifetime(source: IsDataStore, target: IsDataStore) {
    val key = seedHistoryForRecovery(source)
    val other = Log("other archived record", severity = Severity.ERROR, timestamp = LocalDateTime(2026, 1, 1, 0, 0, 1))
    val otherKey = Log.key(other)
    source.processUpdate(UpdateResponse(Log, AdditionUpdate(otherKey, 8uL, 8uL, 0, false, other)))
    val archive = SerializedBackup(source)
    source.backup(archive, snapshotVersion = 21uL)

    val earlierLifetime = Log("earlier lifetime", Severity.DEBUG, LocalDateTime(2026, 1, 1, 0, 0, 0))
    target.processUpdate(UpdateResponse(Log, AdditionUpdate(key, 5uL, 5uL, 0, false, earlierLifetime)))
    target.processUpdate(UpdateResponse(Log, ChangeUpdate(
        key, 30uL, 0, listOf(Change(Log.ref { message } with "updated earlier lifetime")),
    )))
    val before = target.execute(Log.getUpdateHistory(key)).updates
    assertEquals(listOf(30uL, 5uL), before.map { it.version })

    assertFailsWith<RequestException> { target.restore(archive, requireEmpty = false) }
    assertEquals(before, target.execute(Log.getUpdateHistory(key)).updates)
    assertEquals(emptyList(), target.execute(Log.get(otherKey)).values)
}

/** Divergent archives can be valid on both stores while their record lifetimes overlap. */
suspend fun assertHistoryMergeRejectsOverlappingRecordLifetimes(
    source: IsDataStore,
    target: IsDataStore,
    targetCreation: ULong,
) {
    val key = seedHistoryForRecovery(source)
    val other = Log("unrelated archive record", Severity.INFO, LocalDateTime(2026, 1, 1, 0, 1))
    val otherKey = Log.key(other)
    val otherResult = source.processUpdate(UpdateResponse(Log, AdditionUpdate(otherKey, 8uL, 8uL, 0, false, other)))
    assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(otherResult.result).statuses.single())
    val overlapping = SerializedBackup(source)
    source.backup(overlapping, snapshotVersion = 21uL, batchSize = 1u)

    val newer = Log("different incarnation", Severity.DEBUG, LocalDateTime(2026, 1, 1, 0, 0))
    val created = target.processUpdate(UpdateResponse(Log, AdditionUpdate(key, targetCreation, targetCreation, 0, false, newer)))
    assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(created.result).statuses.single())
    val edited = target.processUpdate(UpdateResponse(Log, ChangeUpdate(
        key, 30uL, 0, listOf(Change(Log.ref { message } with "newer head")),
    )))
    assertIs<ChangeSuccess<Log>>(assertIs<ChangeResponse<Log>>(edited.result).statuses.single())
    val before = target.execute(Log.getUpdateHistory(key)).updates
    assertEquals(listOf(30uL, targetCreation), before.map { it.version })

    val conflict = runCatching { target.restore(overlapping, requireEmpty = false) }
    assertEquals(before, target.execute(Log.getUpdateHistory(key)).updates)
    assertEquals(emptyList(), target.execute(Log.get(otherKey)).values, "Restore must detect the lifetime conflict before writing any group")
    assertIs<RequestException>(conflict.exceptionOrNull())

    val stale = SerializedBackup(source)
    source.backup(stale, snapshotVersion = targetCreation, batchSize = 1u)
    target.restore(stale, requireEmpty = false)
    assertEquals(before, target.execute(Log.getUpdateHistory(key)).updates)
    assertEquals(other, target.execute(Log.get(otherKey)).values.single().values)
}

suspend fun seedHistoryForRecovery(store: IsDataStore): Key<Log> {
    val values = Log("before backup", Severity.DEBUG, LocalDateTime(2026, 1, 1, 0, 0, 0))
    val key = Log.key(values)
    store.processUpdate(UpdateResponse(Log, AdditionUpdate(key, 10uL, 10uL, 0, false, values)))
    store.processUpdate(UpdateResponse(Log, ChangeUpdate(
        key, 20uL, 0, listOf(Change(Log.ref { message } with "after change")),
    )))
    return key
}

suspend fun assertRecoveredHistoryRejectsErasure(
    reader: IsDataStore,
    writer: IsDataStore,
    key: Key<Log>,
    replayedVersions: List<ULong> = listOf(20uL, 10uL),
    replay: suspend () -> Unit = { assertEquals(key, seedHistoryForRecovery(writer)) },
) {
    val scan = Log.scanUpdateHistory(toVersion = 20uL, limit = 1u)
    val get = Log.getUpdateHistory(key, toVersion = 20uL, limit = 1u)
    val scanHead = reader.readVerifiedUpdateHistory(scan)
    val getHead = reader.readVerifiedUpdateHistory(get)
    assertEquals(20uL, scanHead.updates.single().version)
    assertEquals(20uL, getHead.updates.single().version)
    val scanTail = scan.copy(cursor = assertNotNull(scanHead.nextCursor))
    val getTail = get.copy(cursor = assertNotNull(getHead.nextCursor))

    val unrelated = assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("other lifetime"))).statuses.single())
    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(unrelated.key, hardDelete = true)).statuses.single())
    for (page in listOf(reader.readVerifiedUpdateHistory(scanTail), reader.readVerifiedUpdateHistory(getTail))) {
        val creation = assertIs<AdditionUpdate<Log>>(page.updates.single())
        assertEquals(key, creation.key)
        assertEquals(10uL, creation.version)
        assertEquals("before backup", creation.values { message })
        assertNull(page.nextCursor)
    }

    suspend fun assertCursorsInvalidated() {
        val scanError = assertFailsWith<StorageException> { reader.readVerifiedUpdateHistory(scanTail) }
        val getError = assertFailsWith<StorageException> { reader.readVerifiedUpdateHistory(getTail) }
        for (error in listOf(scanError, getError)) {
            assertContains(error.message.orEmpty(), "restart the scan")
        }
    }

    val erased = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(key, hardDelete = true)).statuses.single())
    assertCursorsInvalidated()
    assertIs<ReplicationTombstoneCompactor>(writer).compactReplicationTombstones(erased.version)
    replay()
    assertEquals(replayedVersions, reader.execute(get.copy(limit = 2u)).updates.map { it.version })
    assertCursorsInvalidated()
}

suspend fun assertHistoryPagingPreservesOlderRevisionsAfterEdit(store: IsDataStore, writer: IsDataStore) {
    val added = assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("retained original"))).statuses.single())
    val changed = assertIs<ChangeSuccess<Log>>(writer.execute(
        Log.change(added.key.change(Change(Log.ref { message } with "retained changed"))),
    ).statuses.single())
    val filter = Prefix(Log.ref { message } with "retained")
    val scan = Log.scanUpdateHistory(where = filter, limit = 1u)
    val get = Log.getUpdateHistory(added.key, where = filter, limit = 1u)
    val scanHead = store.execute(scan)
    val getHead = store.execute(get)
    assertEquals(changed.version, scanHead.updates.single().version)
    assertEquals(changed.version, getHead.updates.single().version)

    val preview = writer.beginTransaction()
    try {
        assertIs<DeleteSuccess<Log>>(preview.execute(Log.delete(added.key, hardDelete = true)).response.statuses.single())
    } finally {
        preview.rollback()
    }
    val unrelated = assertIs<AddSuccess<LiveReferencedRecord>>(writer.execute(
        LiveReferencedRecord.add(LiveReferencedRecord.create { name with "unrelated" }),
    ).statuses.single())
    assertIs<DeleteSuccess<LiveReferencedRecord>>(writer.execute(
        LiveReferencedRecord.delete(unrelated.key, hardDelete = true),
    ).statuses.single())
    assertIs<ChangeSuccess<Log>>(writer.execute(
        Log.change(added.key.change(Change(Log.ref { message } with "outside filter"))),
    ).statuses.single())
    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(added.key, hardDelete = false)).statuses.single())

    val scanTail = store.execute(scan.copy(cursor = assertNotNull(scanHead.nextCursor)))
    val getTail = store.execute(get.copy(cursor = assertNotNull(getHead.nextCursor)))
    assertEquals(scanTail.updates, getTail.updates)
    val addition = assertIs<AdditionUpdate<Log>>(scanTail.updates.single())
    assertEquals(added.version, addition.version)
    assertEquals("retained original", addition.values[Log.ref { message }])
    assertNull(scanTail.nextCursor)
    assertNull(getTail.nextCursor)
}

suspend fun assertHistoryPagingIgnoresUnrelatedErasure(store: IsDataStore, writer: IsDataStore) {
    val kept = assertIs<AddSuccess<Log>>(writer.execute(Log.add(Log("kept original"))).statuses.single())
    val changed = assertIs<ChangeSuccess<Log>>(writer.execute(
        Log.change(kept.key.change(Change(Log.ref { message } with "kept changed"))),
    ).statuses.single())
    val unrelated = assertIs<AddSuccess<Log>>(writer.execute(
        Log.add(Log("exclude this record", severity = Severity.ERROR)),
    ).statuses.single())

    val where = Prefix(Log.ref { message } with "kept")
    val scan = Log.scanUpdateHistory(where = where, limit = 1u)
    val get = Log.getUpdateHistory(kept.key, limit = 1u)
    val all = Log.scanUpdateHistory(limit = 1u)
    val scanCursor = assertNotNull(store.readVerifiedUpdateHistory(scan).nextCursor)
    val getCursor = assertNotNull(store.readVerifiedUpdateHistory(get).nextCursor)
    val head = store.readVerifiedUpdateHistory(all)
    assertEquals(unrelated.version, head.updates.single().version)
    val allCursor = assertNotNull(head.nextCursor)

    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(unrelated.key, hardDelete = true)).statuses.single())

    assertEquals(listOf(kept.version), store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)).updates.map { it.version })
    assertEquals(listOf(kept.version), store.readVerifiedUpdateHistory(get.copy(cursor = getCursor)).updates.map { it.version })
    val continuation = store.readVerifiedUpdateHistory(all.copy(cursor = allCursor))
    assertEquals(listOf(changed.version), continuation.updates.map { it.version })

    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(kept.key, hardDelete = true)).statuses.single())
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(all.copy(cursor = assertNotNull(continuation.nextCursor))) }
}

suspend fun assertHistoryPagingRejectsErasedLifetime(store: IsDataStore, writer: IsDataStore, recreate: Boolean) {
    val original = Log("original")
    val added = assertIs<AddSuccess<Log>>(writer.execute(Log.add(original)).statuses.single())
    assertIs<ChangeSuccess<Log>>(writer.execute(
        Log.change(added.key.change(Change(Log.ref { message } with "newer"))),
    ).statuses.single())
    val scan = Log.scanUpdateHistory(limit = 1u)
    val get = Log.getUpdateHistory(added.key, limit = 1u)
    val scanCursor = assertNotNull(store.readVerifiedUpdateHistory(scan).nextCursor)
    val getCursor = assertNotNull(store.readVerifiedUpdateHistory(get).nextCursor)
    val ordinaryCursor = assertNotNull(store.execute(scan).nextCursor)

    val deleted = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(added.key, hardDelete = true)).statuses.single())
    val replacement = if (recreate) assertIs<AddSuccess<Log>>(
        writer.execute(Log.add(added.key to original.copy { message with "replacement" })).statuses.single(),
    ) else null
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)) }
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(get.copy(cursor = getCursor)) }
    assertFailsWith<RequestException> { store.execute(scan.copy(cursor = ordinaryCursor)) }

    val restarted = store.execute(Log.getUpdateHistory(added.key)).updates
    val deletion = assertIs<RemovalUpdate<Log>>(restarted.last())
    assertEquals(HardDelete, deletion.reason)
    assertEquals(deleted.version, deletion.version)
    if (replacement == null) assertEquals(1, restarted.size)
    else assertEquals(listOf(replacement.version, deleted.version), restarted.map { it.version })
}

enum class HistoryPagingErasure { Unrelated, Needed, NeededAndReplayed }

suspend fun assertHistoryPagingAfterManyHardDeletes(
    store: IsDataStore,
    writer: IsDataStore,
    erasure: HistoryPagingErasure,
    forgetInitialLifetime: suspend (Key<Log>) -> Unit = {},
) {
    val values = Log("keep original", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 0))
    val key = Log.key(values)
    suspend fun replay() {
        writer.processUpdate(UpdateResponse(Log, AdditionUpdate(key, 10uL, 10uL, 0, false, values)))
        writer.processUpdate(UpdateResponse(Log, ChangeUpdate(
            key, 20uL, 0, listOf(Change(Log.ref { message } with "keep changed")),
        )))
    }

    replay()
    forgetInitialLifetime(key)
    val unrelated = Array(65) { i ->
        Log("irrelevant $i", severity = Severity.ERROR, timestamp = LocalDateTime(2026, 1, 1, 0, 0, 0, i * 1_000_000))
    }
    val keys = writer.execute(Log.add(*unrelated)).statuses.map { assertIs<AddSuccess<Log>>(it).key }
    val scan = Log.scanUpdateHistory(where = Prefix(Log.ref { message } with "keep"), limit = 1u)
    val get = Log.getUpdateHistory(key, limit = 1u)
    val scanHead = store.readVerifiedUpdateHistory(scan)
    val getHead = store.readVerifiedUpdateHistory(get)
    assertEquals(20uL, scanHead.updates.single().version)
    assertEquals(20uL, getHead.updates.single().version)

    if (erasure != HistoryPagingErasure.Unrelated) {
        val erased = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(key, hardDelete = true)).statuses.single())
        if (erasure == HistoryPagingErasure.NeededAndReplayed) {
            assertIs<ReplicationTombstoneCompactor>(writer).compactReplicationTombstones(erased.version)
            // Reinstall exactly the same values and revision identities.
            replay()
            assertEquals(listOf(20uL, 10uL), store.execute(Log.getUpdateHistory(key, toVersion = 20uL)).updates.map { it.version })
        }
    }

    writer.execute(Log.delete(*keys.toTypedArray(), hardDelete = true)).statuses.forEach { assertIs<DeleteSuccess<Log>>(it) }

    val scanTail = scan.copy(cursor = assertNotNull(scanHead.nextCursor))
    val getTail = get.copy(cursor = assertNotNull(getHead.nextCursor))
    if (erasure != HistoryPagingErasure.Unrelated) {
        assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(scanTail) }
        assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(getTail) }
    } else {
        for (page in listOf(store.readVerifiedUpdateHistory(scanTail), store.readVerifiedUpdateHistory(getTail))) {
            val original = assertIs<AdditionUpdate<Log>>(page.updates.single())
            assertEquals(10uL, original.version)
            assertEquals(values, original.values)
            assertNull(page.nextCursor)
        }
    }
}

/** A replayed revision above the cursor position would otherwise be skipped by every subsequent page. */
suspend fun assertHistoryPagingRestartsAfterReplay(store: IsDataStore, writer: IsDataStore) {
    suspend fun publish(version: ULong, keySuffix: Int) {
        val values = Log("revision $version", timestamp = LocalDateTime(2026, 1, 1, 0, keySuffix))
        val key = Log.key(values)
        writer.processUpdate(UpdateResponse(Log, AdditionUpdate(key, version, version, 0, false, values)))
    }
    publish(10uL, 1)
    publish(30uL, 2)
    publish(50uL, 3)
    val query = Log.scanUpdateHistory(limit = 2u)
    val ordinary = store.execute(query)
    val verified = if (store is UpdateHistoryIndexMaintenance) store.readVerifiedUpdateHistory(query) else null
    assertEquals(listOf(50uL, 30uL), ordinary.updates.map { it.version })
    if (verified != null) assertEquals(ordinary.updates, verified.updates)

    publish(40uL, 4)

    val staleCursor = assertNotNull(ordinary.nextCursor)
    val stale = assertFailsWith<Exception> { store.execute(query.copy(cursor = staleCursor)) }
    assertContains(stale.message.orEmpty(), "restart the scan")
    if (verified != null) {
        assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(query.copy(cursor = assertNotNull(verified.nextCursor))) }
    }
    assertEquals(listOf(50uL, 40uL, 30uL, 10uL), store.execute(query.copy(limit = 10u)).updates.map { it.version })
}

suspend fun assertHistoryPagingPreservesEarlierHardDelete(store: IsDataStore, writer: IsDataStore) {
    val original = Log("original")
    val added = assertIs<AddSuccess<Log>>(writer.execute(Log.add(original)).statuses.single())
    val erased = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(added.key, hardDelete = true)).statuses.single())
    val recreated = assertIs<AddSuccess<Log>>(writer.execute(
        Log.add(added.key to original.copy { message with "replacement" }),
    ).statuses.single())
    val get = Log.getUpdateHistory(added.key, limit = 1u)
    val scan = Log.scanUpdateHistory(limit = 1u)
    val head = store.readVerifiedUpdateHistory(scan)
    assertEquals(recreated.version, head.updates.single().version)
    val getHead = store.readVerifiedUpdateHistory(get)

    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(added.key, hardDelete = true)).statuses.single())

    // The unread event is a deletion of the previous lifetime, which the second deletion preserves.
    val tail = store.readVerifiedUpdateHistory(scan.copy(cursor = assertNotNull(head.nextCursor)))
    assertEquals(tail.updates, store.readVerifiedUpdateHistory(get.copy(cursor = assertNotNull(getHead.nextCursor))).updates)
    val removal = assertIs<RemovalUpdate<Log>>(tail.updates.single())
    assertEquals(erased.version, removal.version)
    assertEquals(HardDelete, removal.reason)
    assertNull(tail.nextCursor)
}

suspend fun assertHistoryPagingRejectsReplayedErasedRevisions(store: IsDataStore, writer: IsDataStore) {
    val original = Log("original")
    val key = Log.key(original)
    suspend fun replay(name: String) {
        writer.processUpdate(UpdateResponse(Log, AdditionUpdate(
            key, 10uL, 10uL, 0, false, original.copy { message with name },
        )))
        writer.processUpdate(UpdateResponse(Log, ChangeUpdate(
            key, 20uL, 0, listOf(Change(Log.ref { message } with "change for $name")),
        )))
    }

    replay("original")
    val scan = Log.scanUpdateHistory(limit = 1u)
    val cursor = assertNotNull(store.readVerifiedUpdateHistory(scan).nextCursor)
    val deleted = assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(key, hardDelete = true)).statuses.single())
    assertIs<ReplicationTombstoneCompactor>(writer).compactReplicationTombstones(deleted.version)
    // Replaying these revisions is safe only after crossing the application's
    // replay horizon. The identical index identities must not validate the old cursor.
    replay("replacement")
    val newHistory = store.execute(Log.getUpdateHistory(key, toVersion = 20uL)).updates
    assertEquals("replacement", assertIs<AdditionUpdate<Log>>(newHistory.last()).values[Log.ref { message }])
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(scan.copy(cursor = cursor)) }
}

suspend fun assertReferencedHistoryPagingKeepsUnchangedMatches(store: IsDataStore, writer: IsDataStore) {
    val target = LiveReferencedRecord
    val owner = HistoryFilterOwner
    val targetKey = target.key(ByteArray(target.Meta.keyByteSize) { 1 })
    val unrelatedKey = target.key(ByteArray(target.Meta.keyByteSize) { 3 })
    val ownerKey = owner.key(ByteArray(owner.Meta.keyByteSize) { 2 })
    val filter = Prefix(owner.ref { this.target { name } } with "matches")

    for (key in listOf(targetKey, unrelatedKey)) {
        writer.processUpdate(UpdateResponse(target, AdditionUpdate(
            key, 10uL, 10uL, 0, false, target.create { name with "matches" },
        )))
    }
    writer.processUpdate(UpdateResponse(owner, AdditionUpdate(
        ownerKey, 30uL, 30uL, 0, false, owner.create {
            name with "older owner"
            this.target with targetKey
        },
    )))
    writer.processUpdate(UpdateResponse(owner, ChangeUpdate(
        ownerKey, 40uL, 0, listOf(Change(owner.ref { name } with "newer owner")),
    )))

    val scan = owner.scanUpdateHistory(where = filter, limit = 1u)
    val get = owner.getUpdateHistory(ownerKey, where = filter, limit = 1u)
    val scanCursor = assertNotNull(store.readVerifiedUpdateHistory(scan).nextCursor)
    val getCursor = assertNotNull(store.readVerifiedUpdateHistory(get).nextCursor)
    val expected = store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)).updates
    assertEquals(listOf(30uL), expected.map { it.version })

    suspend fun checkContinuation() {
        assertEquals(expected, store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)).updates)
        assertEquals(expected, store.readVerifiedUpdateHistory(get.copy(cursor = getCursor)).updates)
    }

    // A backdated write to another key in the very same referenced model.
    writer.processUpdate(UpdateResponse(target, ChangeUpdate(
        unrelatedKey, 20uL, 0, listOf(Change(target.ref { name } with "unrelated change")),
    )))
    checkContinuation()

    // This backdated edit affects the target's historical values but preserves filter membership.
    writer.processUpdate(UpdateResponse(target, ChangeUpdate(
        targetKey, 20uL, 0, listOf(Change(target.ref { name } with "matches a new value")),
    )))
    checkContinuation()

    // A change to the actual target, but after all events in the cursor's window.
    writer.processUpdate(UpdateResponse(target, ChangeUpdate(
        targetKey, 50uL, 0, listOf(Change(target.ref { name } with "current no longer matches")),
    )))
    checkContinuation()

    assertIs<DeleteSuccess<LiveReferencedRecord>>(writer.execute(target.delete(unrelatedKey, hardDelete = true)).statuses.single())
    checkContinuation()

    // Erasing the actual target removes the historical state used by the filter.
    assertIs<DeleteSuccess<LiveReferencedRecord>>(writer.execute(target.delete(targetKey, hardDelete = true)).statuses.single())
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)) }
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(get.copy(cursor = getCursor)) }
}

suspend fun assertReferencedHistoryPagingIgnoresErasureBehindCursor(store: IsDataStore, writer: IsDataStore) {
    val target = LiveReferencedRecord
    val owner = HistoryFilterOwner
    val olderTarget = target.key(ByteArray(target.Meta.keyByteSize) { 1 })
    val newerTarget = target.key(ByteArray(target.Meta.keyByteSize) { 2 })
    val ownerKey = owner.key(ByteArray(owner.Meta.keyByteSize) { 3 })
    for (key in listOf(olderTarget, newerTarget)) {
        writer.processUpdate(UpdateResponse(target, AdditionUpdate(
            key, 10uL, 10uL, 0, false, target.create { name with "matches" },
        )))
    }
    writer.processUpdate(UpdateResponse(owner, AdditionUpdate(
        ownerKey, 30uL, 30uL, 0, false, owner.create {
            name with "older"
            this.target with olderTarget
        },
    )))
    writer.processUpdate(UpdateResponse(owner, ChangeUpdate(
        ownerKey, 40uL, 0, listOf(Change(owner.ref { this.target } with newerTarget)),
    )))
    val filter = Equals(owner.ref { this.target { name } } with "matches")
    val scan = owner.scanUpdateHistory(where = filter, limit = 1u)
    val get = owner.getUpdateHistory(ownerKey, where = filter, limit = 1u)
    val first = store.readVerifiedUpdateHistory(scan)
    val getFirst = store.readVerifiedUpdateHistory(get)
    assertEquals(40uL, first.updates.single().version)

    assertIs<DeleteSuccess<LiveReferencedRecord>>(writer.execute(target.delete(newerTarget, hardDelete = true)).statuses.single())

    // This removes the match already delivered in the cursor's range. The unread match survives.
    assertEquals(listOf(30uL), store.readVerifiedUpdateHistory(scan.copy(cursor = assertNotNull(first.nextCursor))).updates.map { it.version })
    assertEquals(listOf(30uL), store.readVerifiedUpdateHistory(get.copy(cursor = assertNotNull(getFirst.nextCursor))).updates.map { it.version })
}

suspend fun assertReferencedHistoryPagingRejectsRetroactiveEdit(store: IsDataStore, writer: IsDataStore) {
    val target = LiveReferencedRecord
    val owner = HistoryFilterOwner
    val targetKey = target.key(ByteArray(target.Meta.keyByteSize) { 1 })
    val ownerKey = owner.key(ByteArray(owner.Meta.keyByteSize) { 2 })
    writer.processUpdate(UpdateResponse(target, AdditionUpdate(
        targetKey, 10uL, 10uL, 0, false, target.create { name with "matches" },
    )))
    writer.processUpdate(UpdateResponse(owner, AdditionUpdate(
        ownerKey, 30uL, 30uL, 0, false, owner.create {
            name with "original"
            this.target with targetKey
        },
    )))
    writer.processUpdate(UpdateResponse(owner, ChangeUpdate(
        ownerKey, 40uL, 0, listOf(Change(owner.ref { name } with "changed")),
    )))
    val filter = Equals(owner.ref { this.target { name } } with "matches")
    val scan = owner.scanUpdateHistory(where = filter, limit = 1u)
    val get = owner.getUpdateHistory(ownerKey, where = filter, limit = 1u)
    val scanCursor = assertNotNull(store.readVerifiedUpdateHistory(scan).nextCursor)
    val getCursor = assertNotNull(store.readVerifiedUpdateHistory(get).nextCursor)

    assertEquals(30uL, store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)).updates.single().version)
    assertEquals(30uL, store.readVerifiedUpdateHistory(get.copy(cursor = getCursor)).updates.single().version)

    // The target accepts this older revision because it is newer than the
    // target's own head. It changes the original filter result without changing the owner's index.
    writer.processUpdate(UpdateResponse(target, ChangeUpdate(
        targetKey, 20uL, 0, listOf(Change(target.ref { name } with "no longer matches")),
    )))
    assertEquals(emptyList(), store.readVerifiedUpdateHistory(scan).updates)
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor)) }
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(get.copy(cursor = getCursor)) }
}


suspend fun assertReferencedHistoryPagingChecksLaterRanges(store: IsDataStore, writer: IsDataStore) {
    val target = LiveReferencedRecord
    val owner = HistoryFilterOwner
    val matchingKey = target.key(ByteArray(target.Meta.keyByteSize) { 1 })
    val unmatchedKey = target.key(ByteArray(target.Meta.keyByteSize) { 2 })
    val ownerKey = owner.key(ByteArray(owner.Meta.keyByteSize) { 3 })
    for ((key, value) in listOf(matchingKey to "matches", unmatchedKey to "does not match")) {
        writer.processUpdate(UpdateResponse(target, AdditionUpdate(
            key, 10uL, 10uL, 0, false, target.create { name with value },
        )))
    }
    writer.processUpdate(UpdateResponse(owner, AdditionUpdate(
        ownerKey, 30uL, 30uL, 0, false, owner.create {
            name with "originally excluded"
            this.target with unmatchedKey
        },
    )))
    writer.processUpdate(UpdateResponse(owner, ChangeUpdate(
        ownerKey, 31uL, 0, listOf(Change(owner.ref { this.target } with matchingKey)),
    )))
    // Enough matching revisions to put the initially excluded creation in a separate verified range.
    for (version in 32uL..160uL) {
        writer.processUpdate(UpdateResponse(owner, ChangeUpdate(
            ownerKey, version, 0, listOf(Change(owner.ref { name } with "change $version")),
        )))
    }

    val filter = Equals(owner.ref { this.target { name } } with "matches")
    val get = owner.getUpdateHistory(ownerKey, where = filter, limit = 1u)
    val scan = owner.scanUpdateHistory(where = filter, limit = 1u)
    val getCursor = assertNotNull(store.readVerifiedUpdateHistory(get).nextCursor)
    val scanCursor = assertNotNull(store.readVerifiedUpdateHistory(scan).nextCursor)

    writer.processUpdate(UpdateResponse(target, ChangeUpdate(
        unmatchedKey, 20uL, 0, listOf(Change(target.ref { name } with "matches")),
    )))

    val getSecond = store.readVerifiedUpdateHistory(get.copy(cursor = getCursor))
    val scanSecond = store.readVerifiedUpdateHistory(scan.copy(cursor = scanCursor))
    assertEquals(listOf(159uL), scanSecond.updates.map { it.version })
    assertEquals(scanSecond.updates, getSecond.updates)

    // A previously checked range cannot approve the newly matching creation in a later range.
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(scan.copy(cursor = assertNotNull(scanSecond.nextCursor), limit = 200u)) }
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(get.copy(cursor = assertNotNull(getSecond.nextCursor), limit = 200u)) }
    assertEquals(listOf(30uL), store.execute(owner.scanUpdateHistory(where = filter, toVersion = 30uL)).updates.map { it.version })
}


/** The first unseen event shares the boundary revision but occupies the next physical range. */
suspend fun assertHistoryPagingErasureAtTiedRangeBoundary(store: IsDataStore, writer: IsDataStore) {
    val first = Log("first", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
    val second = Log("second", timestamp = LocalDateTime(2026, 1, 1, 0, 1))
    val seen = Log("newest", timestamp = LocalDateTime(2026, 1, 1, 0, 2))
    val (beforeTie, afterTie) = if (Log.key(first).bytes < Log.key(second).bytes) first to second else second to first
    val mainKey = Log.key(beforeTie)
    val unreadKey = Log.key(afterTie)
    val seenKey = Log.key(seen)
    writer.processUpdate(UpdateResponse(Log, AdditionUpdate(mainKey, 1uL, 1uL, 0, false, beforeTie)))
    writer.processUpdate(UpdateResponse(Log, AdditionUpdate(unreadKey, 10uL, 10uL, 0, false, afterTie)))
    for (version in 10uL..136uL) {
        writer.processUpdate(UpdateResponse(Log, ChangeUpdate(
            mainKey, version, 0, listOf(Change(Log.ref { message } with "change $version")),
        )))
    }
    writer.processUpdate(UpdateResponse(Log, AdditionUpdate(seenKey, 1000uL, 1000uL, 0, false, seen)))

    val request = Log.scanUpdateHistory(toVersion = 1000uL, limit = 128u)
    val reference = store.readVerifiedUpdateHistory(request.copy(limit = 200u)).updates
    assertEquals(130, reference.size)
    val firstPage = store.readVerifiedUpdateHistory(request)
    assertEquals(reference.take(128), firstPage.updates)
    assertEquals(mainKey, assertIs<ChangeUpdate<Log>>(firstPage.updates.last()).key)
    assertEquals(10uL, firstPage.updates.last().version)
    assertEquals(unreadKey, assertIs<AdditionUpdate<Log>>(reference[128]).key)
    assertEquals(10uL, reference[128].version)
    val continuation = request.copy(cursor = assertNotNull(firstPage.nextCursor), limit = 10u)

    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(seenKey, hardDelete = true)).statuses.single())
    val lastPage = store.readVerifiedUpdateHistory(continuation)
    val expectedTail = reference.drop(128).mapIndexed { index, event ->
        assertIs<AdditionUpdate<Log>>(event).copy(insertionIndex = index)
    }
    assertEquals(expectedTail, lastPage.updates)
    assertNull(lastPage.nextCursor)

    assertIs<DeleteSuccess<Log>>(writer.execute(Log.delete(unreadKey, hardDelete = true)).statuses.single())
    assertFailsWith<StorageException> { store.readVerifiedUpdateHistory(continuation) }
}
