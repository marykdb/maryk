package maryk

import maryk.core.models.ObjectDataModel
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.Serializable
import maryk.database.Commit
import maryk.database.Cursor
import maryk.database.Key
import maryk.database.MemoryDocument
import maryk.database.Record
import maryk.database.RequestId
import maryk.database.Revision
import maryk.database.Write
import maryk.service.AccessDenied
import maryk.service.CommandService
import maryk.service.ReadService
import maryk.sync.DeviceCodec
import maryk.sync.Outcome
import maryk.sync.Replica
import maryk.sync.followSnapshots

private data class Grant(val actor: String, val scope: String)

@Serializable
private data class DraftNote(val body: String) {
    object Storage : ObjectDataModel<DraftNote, Storage>(mappedLayout("DraftNote")) {
        val body by string(index = 1u, getter = DraftNote::body)
    }
}

class GrantBoundaryTest {
    private fun runImmediate(block: suspend () -> Unit) {
        var completion: Result<Unit>? = null
        block.startCoroutine(object : Continuation<Unit> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Unit>) { completion = result }
        })
        checkNotNull(completion).getOrThrow()
    }

    @Test
    fun deniedRecheckOwnsTheOnlyResponse() = runImmediate {
        var granted = true
        var denied = 0
        val read = ReadService.direct<Unit, Grant, String>(
            access = {
                if (granted) Grant("a", "care") else {
                    denied++
                    null
                }
            },
            load = {
                granted = false
                "private"
            },
        )
        read.execute(Unit) { fail("Published after access was denied") }
        assertEquals(1, denied)
    }

    @Test
    fun directReadChecksTheFreshScopeBeforeAuditAndResponse() {
        var current = Grant("one", "profile")
        val service = ReadService.direct<Unit, Grant, String>(
            access = { current },
            load = { current = Grant("one", "different"); "private" },
            sameGrant = { before, after -> before.scope == after.scope }
        )
        assertFailsWith<AccessDenied> {
            runImmediate {
                service.execute(Unit, { _, _ -> fail("Audited after scope change") }) {
                    fail("Sent after scope change")
                }
            }
        }
    }

    @Test
    fun invalidInputAndScopeChangeCannotReachTheCommandHandler() {
        var scope = "one"
        var checks = 0
        val command = CommandService<Unit, Grant> {
            checks++
            Grant("a", scope)
        }
        runImmediate {
            command.execute<String>(Unit, { null }) { _, _ -> fail("Invalid body") }
        }
        assertEquals(1, checks)
        assertFailsWith<AccessDenied> {
            runImmediate {
                command.execute(Unit, {
                    scope = "two"
                    "valid"
                }) { _, _ -> fail("Stale scope") }
            }
        }
        var commits = 0
        runImmediate {
            command.execute(Unit, { "valid" }) { grant, _ ->
                assertEquals("two", grant.scope)
                commits++
            }
        }
        assertEquals(1, commits)
    }

    @Test
    fun aPartialChangeUsesAnAuthorizedBaseAndTheRecheckedGrant() {
        var current: Grant? = Grant("one", "profile")
        var commits = 0
        val command = CommandService<Unit, Grant> { current }
        runImmediate {
            command.executeWithGrant(Unit, { base ->
                assertEquals(current, base)
                current = base.copy()
                base.scope
            }) { fresh, change ->
                assertTrue(fresh === current)
                assertEquals("profile", change)
                commits++
            }
            command.executeWithGrant(Unit, { base ->
                current = null
                base.scope
            }) { _, _ -> fail("Revoked during decode") }
            command.executeWithGrant(Unit, { fail("Unauthorized decode") }) { _, _ -> fail("Unauthorized write") }
        }
        assertEquals(1, commits)
    }

    @Test
    fun guardedWriteUsesTheFreshGrantAndStopsBeforeARevokedWrite() = runImmediate {
        val first = Grant("one", "profile")
        var current: Grant? = first.copy()
        val guard = CommandService<Unit, Grant> { current }.guard(Unit, first)
        assertTrue(guard.grant === first)
        assertEquals("saved", guard.commit { fresh ->
            assertTrue(fresh === current)
            "saved"
        })
        current = null
        assertNull(guard.commit<Unit> { fail("A revoked grant cannot write") })
        current = first.copy(scope = "different")
        assertFailsWith<AccessDenied> { guard.commit<Unit> { fail("Wrong dossier") } }
    }

    @Test
    fun roleConfirmationCannotSubstituteAnotherChoiceOrOverrideTheOwner() = runImmediate {
        val first = Grant("one", "profile")
        var current: Grant? = first
        var role: String? = "doctor"
        var confirmations = 0
        val guard = CommandService<Unit, Grant> { current }.guard(Unit, first, "doctor") { fresh, selected ->
            confirmations++
            assertTrue(fresh === current)
            assertEquals("doctor", selected)
            role
        }
        assertEquals("doctor", guard.commit { it })
        role = "nurse"
        assertFailsWith<AccessDenied> { guard.commit<Unit> { fail("Replaced role") } }
        role = null
        assertNull(guard.commit<Unit> { fail("Withdrawn role") })
        current = first.copy(actor = "two")
        assertFailsWith<AccessDenied> { guard.commit<Unit> { fail("Wrong actor") } }
        current = null
        assertNull(guard.commit<Unit> { fail("Denied by the owner check") })
        assertEquals(3, confirmations)
    }

    @Test
    fun providerCompletionChecksScopeWithoutRepeatingPreparation() {
        val start = Grant("one", "profile")
        var current: Grant? = start
        var calls = 0
        val command = CommandService<Unit, Grant> { current }
        runImmediate {
            command.execute(Unit, { "submitted" }) { grant, _ ->
                calls++
                current = start.copy()
                assertTrue(command.recheck(Unit, grant) === current)
                current = null
                assertNull(command.recheck(Unit, grant))
            }
        }
        current = start.copy(actor = "other")
        assertFailsWith<AccessDenied> { runImmediate { command.recheck(Unit, start) } }
        assertEquals(1, calls)
    }

    @Test
    fun revocationAfterSubmissionPreservesExactRetryAcrossRestart() {
        val document = MemoryDocument()
        var history = true
        fun open() = Replica(DeviceCodec(DraftNote.Storage), document, { history }, { true })
        val first = open()
        val draft = Write(RequestId("request"), Key<DraftNote>("key"), Revision.New, DraftNote("note"))
        first.enqueue(draft)
        assertFailsWith<AccessDenied> {
            runImmediate {
                first.synchronize({
                    assertEquals(draft, it)
                    history = false
                    Outcome.Processed(Commit.Accepted(Revision(1)))
                }, { fail("Read after revocation") })
            }
        }
        val reopened = open()
        assertTrue(reopened.locked)
        history = true
        assertFailsWith<AccessDenied> { reopened.pending }
        runImmediate {
            reopened.synchronize({
                assertEquals(draft, it)
                Outcome.Processed(Commit.Accepted(Revision(1), replay = true))
            }, { cursor ->
                assertEquals(Cursor.Start, cursor)
                listOf(Record(draft.key, Revision(1), draft.value))
            })
        }
        assertFalse(reopened.locked)
        assertEquals(0, reopened.pendingCount)
        assertEquals(draft.value, reopened.confirmed(draft.key)?.value)
    }

    @Test
    fun deniedSubscriptionNeverReconnectsOrPublishesAgain() {
        var published = 0
        assertFailsWith<AccessDenied> {
            runImmediate {
                followSnapshots(
                    current = { true },
                    load = { "revision" },
                    publish = {
                        published++
                        it
                    },
                    awaitChange = { throw AccessDenied() },
                    reconnect = { fail("Denied subscriptions are terminal") }
                )
            }
        }
        assertEquals(1, published)
    }
}
