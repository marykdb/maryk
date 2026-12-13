package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.transaction
import maryk.test.models.SimpleMarykModel

class TrackedTransactionIntegrityTest {
    @Test
    fun trackedWritesFollowMutationOrderAcrossInterleavedReads() = runTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val first = model.create { value with "haha-first" }
            val second = model.create { value with "haha-second" }
            val firstKey = model.key(first)
            val secondKey = model.key(second)
            val result = store.transaction { tx ->
                val firstWrite = tx.stageTracked(model.add(firstKey to first))
                assertEquals(firstKey, tx.execute(model.get(firstKey)).response.values.single().key)
                val secondWrite = tx.stageTracked(model.add(secondKey to second))
                firstWrite to secondWrite
            }
            assertEquals(TransactionStatus.Committed, result.commit.status)
            val (firstWrite, secondWrite) = requireNotNull(result.value)
            assertEquals(firstKey, assertIs<AddSuccess<SimpleMarykModel>>(result.transaction.committed(firstWrite).statuses.single()).key)
            assertEquals(secondKey, assertIs<AddSuccess<SimpleMarykModel>>(result.transaction.committed(secondWrite).statuses.single()).key)
            assertEquals(2, store.execute(model.get(firstKey, secondKey)).values.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun rolledBackHandleCannotResolveAReplacementAtTheSamePosition() = runTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val first = model.create { value with "haha-first" }
            val discarded = model.create { value with "haha-discarded" }
            val replacement = model.create { value with "haha-replacement" }
            val tx = store.beginTransaction()
            val firstWrite = tx.stageTracked(model.add(first))
            val point = tx.savepoint()
            val discardedWrite = tx.stageTracked(model.add(discarded))
            tx.rollbackTo(point)
            val replacementWrite = tx.stageTracked(model.add(replacement))
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertIs<AddSuccess<SimpleMarykModel>>(tx.committed(firstWrite).statuses.single())
            assertIs<AddSuccess<SimpleMarykModel>>(tx.committed(replacementWrite).statuses.single())
            assertFailsWith<IllegalArgumentException> { tx.committed(discardedWrite) }
            assertEquals(0, store.execute(model.get(model.key(discarded))).values.size)
        } finally {
            store.close()
        }
    }
}
