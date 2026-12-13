package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.changeIfCurrent
import maryk.core.query.requests.deleteIfCurrent
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.datastore.shared.TransactionException
import maryk.datastore.shared.committed
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.getOrNull
import maryk.datastore.shared.transactionWithRetry
import maryk.datastore.test.AnonymousCollectionChild
import maryk.datastore.test.AnonymousCollectionRecord
import maryk.test.models.SimpleMarykModel

class GuardedMutationsTest {
    @Test
    fun keyLookupDistinguishesTheSameEmbeddedFieldUnderDifferentParents() {
        val model = AnonymousCollectionRecord
        val left = AnonymousCollectionChild.ref(model.ref { embeddedEntries at "left" }) { allocated }
        val right = AnonymousCollectionChild.ref(model.ref { embeddedEntries at "right" }) { allocated }
        val result = ChangeSuccess<AnonymousCollectionRecord>(1uL, listOf(IncMapAddition(
            IncMapKeyAdditions(left, listOf(5u)), IncMapKeyAdditions(right, listOf(9u)),
        )))
        assertEquals(5u, result.singleAddedKey(left))
        assertEquals(9u, result.singleAddedKey(right))
        assertEquals(emptyList(), result.addedKeys(model.ref { optionalChild { allocated } }))
    }

    @Test
    fun versionFailuresRemainTypedAcrossWriteBoundariesAndDoNotTriggerRetries() = runTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val add = store.execute(model.add(model.create { value with "haha-initial" }))
            val key = assertIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).key
            val row = requireNotNull(store.getOrNull(model, key))
            val future = row.copy(lastVersion = row.lastVersion + 1uL)
            val mismatch = VersionMismatch(future.lastVersion, row.lastVersion)
            val change = future.changeIfCurrent(Change(model.ref { value } with "haha-replaced"))
            val atomic = store.executeAtomic(AtomicRequest("stale", change))
            assertEquals(AtomicStatus.Rejected, atomic.status)
            val failed = assertIs<ChangeResponse<*>>(atomic.responses.single())
            assertEquals(mismatch, assertIs<ValidationFail<*>>(failed.statuses.single()).versionMismatch)
            var attempts = 0
            val result = store.transactionWithRetry { tx ->
                attempts++
                tx.stageTracked(future.deleteIfCurrent())
            }
            assertEquals(1, attempts)
            assertEquals(TransactionStatus.Aborted, result.commit.status)
            assertEquals(AtomicFailureCode.ValidationFailed, result.commit.failure?.code)
            val deletion = assertIs<DeleteResponse<*>>(result.commit.responses.single())
            assertEquals(mismatch, assertIs<ValidationFail<*>>(deletion.statuses.single()).versionMismatch)
            assertFailsWith<TransactionException> { result.committed() }
            assertEquals(row, store.getOrNull(model, key))
            store.execute(row.deleteIfCurrent(hardDelete = true))
            assertIs<DoesNotExist<*>>(store.execute(change).statuses.single())
        } finally {
            store.close()
        }
    }
}
