package maryk.datastore.test

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.executeTransaction
import maryk.test.models.Log
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

object RollbackUniqueDetail : DataModel<RollbackUniqueDetail>() {
    val email by string(1u, unique = true)
}

object RollbackUniqueRecord : RootDataModel<RollbackUniqueRecord>() {
    val email by string(1u, unique = true)
    val detail by embed(2u, dataModel = { RollbackUniqueDetail })
}

suspend fun assertLateUniqueConflictRollsBack(store: IsDataStore): Unit = coroutineScope {
    val model = RollbackUniqueRecord
    val firstValues = model.create {
        email with "before"
        detail with RollbackUniqueDetail.create { email with "old nested" }
    }
    val otherValues = model.create {
        email with "other top level"
        detail with RollbackUniqueDetail.create { email with "other owner" }
    }
    val (first, other) = store.execute(model.add(firstValues, otherValues)).statuses.map {
        assertIs<AddSuccess<RollbackUniqueRecord>>(it).key
    }
    val query = model.get(first, other)
    val original = store.execute(query).values
    val history = store.execute(model.getUpdateHistory(first)).updates
    val events = Channel<IsUpdateResponse<RollbackUniqueRecord>>(Channel.UNLIMITED)
    val listener = launch { store.executeFlow(query).collect { events.send(it) } }
    try {
        assertEquals(original, assertIs<InitialValuesUpdate<RollbackUniqueRecord>>(events.receive()).values)
        val rejected = assertIs<ValidationFail<RollbackUniqueRecord>>(store.execute(model.change(
            first.change(Change(
                model.email.ref() with "new and free",
                model.detail.ref() with RollbackUniqueDetail.create { email with "other owner" },
            )),
        )).statuses.single())
        assertEquals(other, assertIs<AlreadyExistsException>(rejected.exceptions.single()).key)
        assertEquals(original, store.execute(query).values)
        assertEquals(history, store.execute(model.getUpdateHistory(first)).updates)

        // A leaked acquisition would reject this add. A leaked release would admit the old claim.
        assertIs<AddSuccess<RollbackUniqueRecord>>(store.execute(model.add(model.create {
            email with "new and free"
            detail with RollbackUniqueDetail.create { email with "new nested" }
        })).statuses.single())
        val stillOwned = assertIs<ValidationFail<RollbackUniqueRecord>>(store.execute(model.add(model.create {
            email with "before"
            detail with RollbackUniqueDetail.create { email with "different nested" }
        })).statuses.single())
        assertEquals(first, assertIs<AlreadyExistsException>(stillOwned.exceptions.single()).key)

        val success = assertIs<ChangeSuccess<RollbackUniqueRecord>>(store.execute(model.change(
            first.change(Change(model.email.ref() with "accepted")),
        )).statuses.single())
        val next = assertIs<ChangeUpdate<RollbackUniqueRecord>>(events.receive())
        assertEquals(first, next.key)
        assertEquals(success.version, next.version)
    } finally {
        listener.cancelAndJoin()
        events.cancel()
    }
}

suspend fun assertExhaustedRevisionStillReplaysReceipts(open: suspend () -> IsDataStore) {
    val original = Log("transaction", timestamp = LocalDateTime(2026, 2, 2, 0, 0))
    val atomic = Log("atomic", timestamp = LocalDateTime(2026, 2, 2, 1, 0))
    val imported = Log("imported", timestamp = LocalDateTime(2026, 2, 2, 2, 0))
    val later = Log("must not commit", timestamp = LocalDateTime(2026, 2, 2, 3, 0))
    val transaction = TransactionRequest("before-exhaustion", listOf(Log.add(original)), commit = true)
    val changeSet = AtomicRequest("before-exhaustion-atomic", Log.add(atomic))
    var store = open()
    try {
        val committed = store.executeTransaction(transaction)
        val atomicReceipt = store.executeAtomic(changeSet)
        assertEquals(TransactionStatus.Committed, committed.status)
        assertEquals(AtomicStatus.Committed, atomicReceipt.status)
        val importedVersion = ULong.MAX_VALUE - 2uL
        val importedKey = Log.key(imported)
        store.processUpdate(UpdateResponse(Log, AdditionUpdate(
            importedKey, importedVersion, importedVersion, 0, false, imported,
        )))
        assertEquals(committed, store.executeTransaction(transaction))
        assertEquals(atomicReceipt, store.executeAtomic(changeSet))
        store.close()
        store = open()
        assertEquals(committed, store.executeTransaction(transaction))
        assertEquals(atomicReceipt, store.executeAtomic(changeSet))

        val rejected = store.executeTransaction(TransactionRequest("exhausted", listOf(Log.add(later)), commit = true))
        assertEquals(TransactionStatus.Aborted, rejected.status)
        assertEquals(AtomicFailureCode.InvalidState, rejected.failure?.code)
        val rejectedAtomic = store.executeAtomic(AtomicRequest("exhausted-atomic", Log.add(later)))
        assertEquals(AtomicStatus.Rejected, rejectedAtomic.status)
        assertEquals(AtomicFailureCode.InvalidState, rejectedAtomic.failure?.code)
        assertEquals(importedVersion, store.execute(Log.get(importedKey)).values.single().lastVersion)
        assertTrue(store.execute(Log.get(Log.key(later))).values.isEmpty())
    } finally {
        store.close()
    }
}
