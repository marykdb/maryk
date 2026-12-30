package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.serialization.Serializable
import maryk.database.Commit
import maryk.database.Cursor
import maryk.database.Document
import maryk.database.Key
import maryk.database.MemoryDocument
import maryk.database.Record
import maryk.database.RequestId
import maryk.database.Revision
import maryk.database.Write
import maryk.service.AccessDenied
import maryk.sync.DeviceCodec
import maryk.sync.Endpoint
import maryk.sync.Outcome
import maryk.sync.Replica
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class RefreshNote(val body: String) {
    object Storage : ObjectDataModel<RefreshNote, Storage>(mappedLayout("RefreshNote")) {
        val body by string(index = 1u, getter = RefreshNote::body)
    }
}

class ReplicaRefreshTest {
    private val key = Key<RefreshNote>("one")
    private val row = Record(key, Revision(1), RefreshNote("first"))
    private val codec = DeviceCodec(RefreshNote.Storage)

    @Test
    fun emptyPollPreservesDraftAndRequiresFreshPermissionBeforeUnlocking() {
        val storage = MemoryDocument()
        var writes = 0
        val document = object : Document by storage {
            override fun compareAndSet(expected: String?, next: String): Boolean {
                writes++
                return storage.compareAndSet(expected, next)
            }
        }
        var allowWrites = true
        var allowRead = true
        var revoke = false
        val replica = Replica(codec, document, { allowRead }, { allowWrites })
        val endpoint = object : Endpoint<RefreshNote> {
            override fun submit(write: Write<RefreshNote>): Outcome = error("Draft is read-only")
            override fun changes(after: Cursor): List<Record<RefreshNote>> {
                if (revoke) allowRead = false
                return if (after == Cursor.Start) listOf(row) else emptyList()
            }
        }
        replica.sync(endpoint)
        val draft = Write(RequestId("edit"), key, row.revision, RefreshNote("second"))
        replica.enqueue(draft)
        allowWrites = false
        val before = writes
        repeat(5) { assertTrue(replica.sync(endpoint).isEmpty()) }
        assertEquals(before, writes)
        revoke = true
        assertFailsWith<AccessDenied> { replica.sync(endpoint) }
        assertTrue(replica.locked)
        assertFailsWith<AccessDenied> { replica.records() }
        revoke = false
        allowRead = true
        replica.sync(endpoint)
        assertFalse(replica.locked)
        assertEquals(listOf(draft), replica.pending)
        assertEquals(row, replica.confirmed(key))
        assertEquals(Cursor(1), replica.cursor)
        assertEquals(before + 2, writes)
    }

    @Test
    fun replayWithoutNewRowsCanStillConfirmAnExistingDraft() {
        val replica = Replica(codec, MemoryDocument())
        val write = Write(RequestId("replay"), key, Revision.New, row.value)
        val endpoint = object : Endpoint<RefreshNote> {
            override fun submit(write: Write<RefreshNote>) = Outcome.Processed(Commit.Accepted(Revision(1), replay = true))
            override fun changes(after: Cursor) = if (after == Cursor.Start) listOf(row) else emptyList()
        }
        replica.sync(endpoint)
        replica.enqueue(write)
        assertEquals(setOf(write.requestId), replica.sync(endpoint).keys)
        assertEquals(0, replica.pendingCount)
        assertEquals(row, replica.confirmed(key))
    }
}
