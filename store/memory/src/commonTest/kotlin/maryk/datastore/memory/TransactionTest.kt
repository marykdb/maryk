package maryk.datastore.memory

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.exceptions.RequestException
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import maryk.datastore.shared.TransactionCancellationException
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.IsDataStore
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.TransactionResponse
import maryk.datastore.shared.TransactionException
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.transactionWithRetry
import maryk.datastore.shared.transaction
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TransactionTest {
    private val ref = SimpleMarykModel.ref { value }
    private suspend fun withStore(block: suspend (InMemoryDataStore) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel), keepAllVersions = false)
        try { block(store) } finally { store.close() }
    }

    @Test
    fun incompletePreviewCannotBeCommitted() = runTest {
        withStore { store ->
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val result = store.executeTransaction(request)
                    return if (request.commit) result else result.copy(responses = emptyList())
                }
            }
            val tx = backend.beginTransaction()
            val values = SimpleMarykModel.create { value with "haha-missing-preview" }
            assertFailsWith<IllegalStateException> { tx.executeBatch(listOf(SimpleMarykModel.add(values))) }
            assertFailsWith<TransactionException> { tx.commit() }
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    @Test
    fun waitingBatchCommitsTheSubmittedMembers() = runTest {
        withStore { store ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    if (request.requests.isNotEmpty() && entered.complete(Unit)) release.await()
                    return store.executeTransaction(request)
                }
            }
            val tx = backend.beginTransaction()
            val blocker = async { tx.execute(SimpleMarykModel.scan(allowTableScan = true)) }
            entered.await()
            val values = SimpleMarykModel.create { value with "haha-submitted" }
            val key = SimpleMarykModel.key(values)
            val members = mutableListOf(SimpleMarykModel.add(key to values))
            val queued = async(start = CoroutineStart.UNDISPATCHED) { tx.executeBatch(members) }
            members.clear()
            release.complete(Unit)
            blocker.await()
            assertEquals(1, queued.await().responses.size)
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals("haha-submitted", store.execute(SimpleMarykModel.get(key)).values.single().values[ref])
        }
    }

    @Test
    fun readsOwnWritesAndRepeatedChangesCommitOnce() = runTest {
        withStore { store ->
            val values = SimpleMarykModel.create { value with "haha-initial" }
            val key = SimpleMarykModel.key(values)
            val tx = store.beginTransaction()
            tx.execute(SimpleMarykModel.add(key to values))
            assertTrue(store.execute(SimpleMarykModel.get(key)).values.isEmpty())
            val staged = tx.execute(SimpleMarykModel.get(key)).response.values.single()
            assertEquals("haha-initial", staged.values[ref])
            tx.execute(SimpleMarykModel.change(key.change(Change(ref with "haha-first"), lastVersion = staged.lastVersion)))
            val changed = tx.execute(SimpleMarykModel.get(key)).response.values.single()
            tx.execute(SimpleMarykModel.change(key.change(Change(ref with "haha-final"), lastVersion = changed.lastVersion)))
            assertEquals("haha-final", tx.execute(SimpleMarykModel.get(key)).response.values.single().values[ref])
            val commit = tx.commit()
            assertEquals(TransactionStatus.Committed, commit.status)
            assertEquals("haha-final", store.execute(SimpleMarykModel.get(key)).values.single().values[ref])
            assertEquals(commit, tx.commit())
        }
    }

    @Test
    fun savepointRestoresWritesAndCanBeUsedAgain() = runTest {
        withStore { store ->
            val values = SimpleMarykModel.create { value with "haha-base" }
            val key = SimpleMarykModel.key(values)
            val tx = store.beginTransaction()
            tx.execute(SimpleMarykModel.add(key to values))
            val point = tx.savepoint()
            tx.execute(SimpleMarykModel.change(key.change(Change(ref with "haha-discard"))))
            assertEquals("haha-discard", tx.execute(SimpleMarykModel.get(key)).response.values.single().values[ref])
            tx.rollbackTo(point)
            assertEquals("haha-base", tx.execute(SimpleMarykModel.get(key)).response.values.single().values[ref])
            tx.execute(SimpleMarykModel.change(key.change(Change(ref with "haha-keep"))))
            tx.rollbackTo(point)
            tx.release(point)
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals("haha-base", store.execute(SimpleMarykModel.get(key)).values.single().values[ref])
        }
    }

    @Test
    fun cancellingASavepointScopeDiscardsItsWritesEvenWhenTheJournalLockIsBusy() = runTest {
        withStore { store ->
            val staged = CompletableDeferred<Unit>()
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    if (!request.commit && request.requests.size == 3) {
                        readStarted.complete(Unit)
                        releaseRead.await()
                    }
                    return store.executeTransaction(request)
                }
            }
            val model = SimpleMarykModel
            val keeping = model.create { value with "haha keep before savepoint" }
            val discarding = model.create { value with "haha discard in savepoint" }
            val keptKey = model.key(keeping)
            val discardedKey = model.key(discarding)
            val tx = backend.beginTransaction()
            tx.execute(model.add(keptKey to keeping))
            val cancelled = launch {
                tx.savepoint {
                    it.execute(model.add(discardedKey to discarding))
                    staged.complete(Unit)
                    awaitCancellation()
                }
            }
            staged.await()
            val read = async { tx.execute(model.get(keptKey)) }
            readStarted.await()
            cancelled.cancel()
            yield()
            releaseRead.complete(Unit)
            read.await()
            cancelled.join()

            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(listOf(keptKey), store.execute(model.get(keptKey, discardedKey)).values.map { it.key })
        }
    }

    @Test
    fun rollbackAndBlockFailurePublishNothing() = runTest {
        withStore { store ->
            val tx = store.beginTransaction()
            tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-rollback" }))
            tx.rollback()
            assertFailsWith<TransactionException> { tx.commit() }
            assertFailsWith<IllegalStateException> {
                store.transaction { scoped ->
                    scoped.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-failure" }))
                    error("Stop before commit")
                }
            }
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    @Test
    fun concurrentInsertionConflictsWithAnEmptyScan() = runTest {
        withStore { store ->
            val tx = store.beginTransaction()
            assertTrue(tx.execute(SimpleMarykModel.scan(allowTableScan = true)).response.values.isEmpty())
            store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-phantom" }))
            val commit = tx.commit()
            assertEquals(TransactionStatus.Aborted, commit.status)
            assertEquals(AtomicFailureCode.Conflict, commit.failure?.code)
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun duplicateAfterEarlierWriteAbortsTheCompleteTransaction() = runTest {
        withStore { store ->
            val values = SimpleMarykModel.create { value with "haha-duplicate" }
            val key = SimpleMarykModel.key(values)
            store.execute(SimpleMarykModel.add(key to values))
            val tx = store.beginTransaction()
            tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-new" }))
            assertFailsWith<TransactionException> { tx.execute(SimpleMarykModel.add(key to values)) }
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun hardDeleteAndReinsertAreVisibleWithinTheTransaction() = runTest {
        withStore { store ->
            val values = SimpleMarykModel.create { value with "haha-existing" }
            val key = SimpleMarykModel.key(values)
            store.execute(SimpleMarykModel.add(key to values))
            val tx = store.beginTransaction()
            tx.execute(SimpleMarykModel.delete(key, hardDelete = true))
            assertTrue(tx.execute(SimpleMarykModel.get(key)).response.values.isEmpty())
            tx.execute(SimpleMarykModel.add(key to SimpleMarykModel.create { value with "haha-replaced" }))
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals("haha-replaced", store.execute(SimpleMarykModel.get(key)).values.single().values[ref])
        }
    }
    @Test
    fun readOnlyScopeRoutesStoreReadsAndRejectsWrites() = runTest {
        withStore { store ->
            val outcome = store.transaction(readOnly = true) { tx ->
                assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
                assertFailsWith<RequestException> { tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-denied" })) }
                "read-only"
            }
            assertEquals("read-only", outcome.value)
            assertEquals(TransactionStatus.Committed, outcome.commit.status)
        }
    }

    @Test
    fun scopedStoreWritesRemainPrivateAndRetryIsExplicit() = runTest {
        withStore { store ->
            val outcome = store.transaction {
                store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-ambient" }))
                assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
                "done"
            }
            assertEquals(TransactionStatus.Committed, outcome.commit.status)
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
            var attempts = 0
            val retried = store.transactionWithRetry { ++attempts }
            assertEquals(1, attempts)
            assertEquals(1, retried.value)
        }
    }

    @Test
    fun nestedStoreCommitLeavesOuterStoreWriteSubjectToRollback() = runTest {
        withStore { outer ->
            withStore { inner ->
                val model = SimpleMarykModel
                val values = model.create { value with "haha-cross-store" }
                val key = model.key(values)
                val rollback = IllegalStateException("Roll back the outer transaction")

                val failure = assertFailsWith<IllegalStateException> {
                    outer.transaction {
                        val result = inner.transaction {
                            outer.execute(model.add(key to values))
                            inner.execute(model.add(key to values))
                        }
                        assertEquals(TransactionStatus.Committed, result.commit.status)
                        throw rollback
                    }
                }

                assertEquals(rollback.message, failure.message)
                assertEquals(values[ref], inner.execute(model.get(key)).values.single().values[ref])
                assertTrue(outer.execute(model.get(key)).values.isEmpty())
            }
        }
    }

    @Test
    fun nestedStoreScopePreservesOuterReadOnlyAndSameStoreNestingChecks() = runTest {
        withStore { outer ->
            withStore { inner ->
                val model = SimpleMarykModel
                val values = model.create { value with "haha-read-only" }
                val key = model.key(values)

                val result = outer.transaction(readOnly = true) {
                    val nested = inner.transaction {
                        assertFailsWith<RequestException> { outer.execute(model.add(key to values)) }
                        assertFailsWith<IllegalStateException> { outer.beginTransaction() }
                    }
                    assertEquals(TransactionStatus.Committed, nested.commit.status)
                }

                assertEquals(TransactionStatus.Committed, result.commit.status)
                assertTrue(outer.execute(model.get(key)).values.isEmpty())
            }
        }
    }

    @Test
    fun lostCommitResponseRetainsAResolvableHandle() = runTest {
        withStore { store ->
            var loseResponse = true
            val transport = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    if (request.commit && loseResponse) {
                        loseResponse = false
                        throw CancellationException("Lost the committed response")
                    }
                    return response
                }
            }
            val failure = assertFailsWith<TransactionCancellationException> {
                transport.transaction { tx -> tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-lost" })) }
            }
            val resolved = failure.transaction.resolveCommit()
            assertEquals(TransactionStatus.Committed, resolved.status)
            assertEquals(resolved, failure.transaction.resolveCommit())
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun deadlineDiscardsStagedWrites() = runTest {
        withStore { store ->
            val bounded = object : IsDataStore by store, TransactionalDataStore by store {
                override val transactionCapabilities = TransactionCapabilities(store.atomicCapabilities, maxLifetimeMillis = 100u)
            }
            val result = bounded.transaction { tx ->
                tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-expired" }))
                delay(200)
            }
            assertEquals(TransactionStatus.Aborted, result.commit.status)
            assertEquals(AtomicFailureCode.Expired, result.commit.failure?.code)
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    @Test
    fun emptyStoresSupportEmptyReadOnlyTransactions() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = emptyMap())
        try {
            val result = store.transaction(readOnly = true) { "empty" }
            assertEquals("empty", result.value)
            assertEquals(TransactionStatus.Committed, result.commit.status)
        } finally { store.close() }
    }

}
