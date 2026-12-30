package maryk

import maryk.refs.View
import maryk.core.models.ObjectDataModel
import kotlin.coroutines.*
import kotlinx.serialization.Serializable
import kotlin.test.*
import maryk.client.ClientWorkspace
import maryk.contract.*
import maryk.database.*
import maryk.sync.DeviceCodec
import maryk.sync.Endpoint
import maryk.sync.Outcome
import maryk.sync.Replica
import maryk.service.*

private fun immediate(block: suspend () -> Unit) {
    var completed: Result<Unit>? = null
    block.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) { completed = result }
    })
    checkNotNull(completed).getOrThrow()
}

@Serializable
private data class AuthNote(val body: String) {
    object Storage : ObjectDataModel<AuthNote, Storage>(mappedLayout("AuthNote")) {
        val body by string(index = 1u, getter = AuthNote::body)
    }
}

class AuthorizationTest {
    @Test
    fun revokedHistoryLocksPreviouslyObtainedReplicasAndLateResponses() {
        var history = true
        var register = true
        var posts = 0
        val data = AuthNote.Storage.dataset(1u, "notes", View { it })
        val workspace = object : ClientWorkspace(Transport { _, _ ->
            posts++
            history = false
            "[]"
        }, { MemoryDocument() }, { _, permission ->
            if (permission == Access.History) history else register
        }) { val notes = channel(data) }
        val channel = workspace.notes
        val held = channel.local
        register = false
        assertFalse(channel.canRegister)
        assertFailsWith<AccessDenied> { channel.stage(AuthNote("blocked")) }
        assertFailsWith<AccessDenied> { immediate { workspace.sync() } }
        assertTrue(held.locked)
        assertFailsWith<AccessDenied> { held.records() }
        assertEquals(1, posts)
    }

    @Test
    fun queuedWritesAreNotSentAfterDowngrade() {
        var register = true
        val data = AuthNote.Storage.dataset(1u, "notes", View { it })
        val requests = mutableListOf<String>()
        val workspace = object : ClientWorkspace(Transport { path, _ ->
            requests += path
            check(path == "notes/changes")
            "[]"
        }, { MemoryDocument() }, { _, permission -> permission != Access.Register || register }) {
            val notes = channel(data)
        }
        workspace.notes.stage(AuthNote("draft"))
        val held = workspace.notes.local
        val draft = held.pending.single()
        register = false
        immediate { workspace.sync() }
        assertEquals(listOf("notes/changes"), requests)
        assertFalse(held.locked)
        assertTrue(workspace.notes.results.isEmpty())
        assertFailsWith<AccessDenied> { workspace.notes.stage(AuthNote("another")) }
        assertFailsWith<AccessDenied> { held.discard(draft.requestId) }
        assertEquals(draft, held.pending.single())
    }

    @Test
    fun readOnlyRefreshSurvivesRestartAndKeepsTheOriginalRevisionForConflictDetection() {
        val document = MemoryDocument()
        var register = true
        fun open() = Replica(DeviceCodec(AuthNote.Storage), document, { true }, { register })
        val key = Key<AuthNote>("one")
        val initial = Record(key, Revision(1), AuthNote("confirmed"))
        val edited = Record(key, Revision(2), AuthNote("edited elsewhere"))
        val draft = Write(RequestId("local"), key, initial.revision, AuthNote("local correction"))
        val replica = open()
        immediate {
            replica.synchronize({ fail("No drafts") }, { listOf(initial) })
        }
        replica.enqueue(draft)
        register = false
        immediate {
            val results = replica.synchronize({ fail("Read-only") }, { after ->
                assertEquals(Cursor(1), after)
                listOf(edited)
            })
            assertTrue(results.isEmpty())
        }
        val reopened = open()
        assertEquals(edited, reopened.confirmed(key))
        assertEquals(draft, reopened.pending.single())
        register = true
        val conflict = Outcome.Processed(Commit.Conflict(edited.revision))
        immediate {
            val results = reopened.synchronize({
                assertEquals(draft, it)
                conflict
            }, { after ->
                assertEquals(Cursor(2), after)
                emptyList()
            })
            assertEquals(conflict, results[draft.requestId])
        }
        assertEquals(edited, reopened.confirmed(key))
        assertEquals(draft, reopened.pending.single())
    }

    @Test
    fun downgradeBetweenWritesStopsTheBatchAndPullsAcknowledgedChanges() {
        var register = true
        val replica = Replica(DeviceCodec(AuthNote.Storage), MemoryDocument(), { true }, { register })
        fun newDraft(id: String) = Write(RequestId(id), Key<AuthNote>(id), Revision.New, AuthNote(id))
        val first = newDraft("first")
        val second = newDraft("second")
        replica.enqueue(first)
        replica.enqueue(second)
        val accepted = Outcome.Processed(Commit.Accepted(Revision(1)))
        val results = replica.sync(object : Endpoint<AuthNote> {
            override fun submit(write: Write<AuthNote>): Outcome {
                assertEquals(first, write)
                register = false
                return accepted
            }

            override fun changes(after: Cursor) = listOf(Record(first.key, Revision(1), first.value))
        })
        assertEquals(mapOf(first.requestId to accepted), results)
        assertEquals(first.value, replica.confirmed(first.key)?.value)
        assertEquals(second, replica.pending.single())
    }

    @Test
    fun aLateReadCannotUnlockARevokedReplica() {
        var history = true
        val document = MemoryDocument()
        fun open() = Replica(DeviceCodec(AuthNote.Storage), document, { history }, { false })
        val replica = open()
        assertFailsWith<AccessDenied> {
            immediate {
                replica.synchronize({ fail("Read-only") }, {
                    history = false
                    assertFailsWith<AccessDenied> { replica.records() }
                    history = true
                    listOf(Record(Key("one"), Revision(1), AuthNote("late")))
                })
            }
        }
        val reopened = open()
        assertTrue(reopened.locked)
        assertFailsWith<AccessDenied> { reopened.records() }
        immediate {
            reopened.synchronize({ fail("Read-only") }, {
                assertEquals(Cursor.Start, it)
                emptyList()
            })
        }
        assertTrue(reopened.records().isEmpty())
    }

    @Test
    fun remoteDenialStillLocksTheDraftWhenLocalPermissionsAreStale() {
        val document = MemoryDocument()
        val replica = Replica(DeviceCodec(AuthNote.Storage), document)
        replica.enqueue(Write(RequestId("one"), Key("one"), Revision.New, AuthNote("private")))
        assertFailsWith<AccessDenied> {
            immediate {
                replica.synchronize({ throw AccessDenied() }, { fail("Unexpected read") })
            }
        }
        assertTrue(replica.locked)
        assertFailsWith<AccessDenied> { replica.pending }
    }

    @Test
    fun changedActorAndWithdrawnGrantStopPublicationOrWrite() {
        var grant: String? = "first"
        val read = ReadService<Unit, String, String, String>({ grant }, { grant = "second"; "data" }, View { it })
        assertFailsWith<AccessDenied> { immediate { read.execute(Unit) { fail("published") } } }
        val command = CommandService<Unit, String> { grant }
        immediate { command.execute(Unit, { grant = null; "input" }) { _, _ -> fail("committed") } }
    }
}
