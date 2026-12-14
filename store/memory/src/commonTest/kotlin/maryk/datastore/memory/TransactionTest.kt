package maryk.datastore.memory

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.DefNotFoundException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.protobuf.WriteCache
import maryk.core.query.createRequestContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.exceptions.RequestException
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.ValuesResponse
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
import maryk.test.models.ReferencesModel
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
    fun deferredWritesAreFrozenWithoutSubmittingPrefixes() = runTest {
        withStore { store ->
            val sent = mutableListOf<Int>()
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    sent += request.requests.size
                    return store.executeTransaction(request)
                }
            }
            val tx = backend.beginTransaction()
            val model = SimpleMarykModel
            val values = model.create { value with "haha-first" }
            val key = model.key(values)
            tx.stage(model.add(key to values))
            val changes = Change(ref with "haha-updated")
            tx.stage(model.change(key.change(changes)))
            (changes.referenceValuePairs as MutableList).clear()
            repeat(98) { index -> tx.stage(model.add(model.create { value with "haha-$index" })) }
            assertFailsWith<RequestException> { tx.stage(model.get(key)) }
            assertEquals(100, tx.operationCount)
            assertEquals(listOf(0), sent)
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(listOf(0, 100), sent)
            assertEquals("haha-updated", store.execute(model.get(key)).values.single().values[ref])
            assertEquals(99, store.execute(model.scan(limit = 100u, allowTableScan = true)).values.size)
            assertFailsWith<TransactionException> { tx.stage(model.add(values)) }
            val read = backend.beginTransaction(readOnly = true)
            assertFailsWith<RequestException> { read.stage(model.add(values)) }
            read.rollback()
        }
    }

    @Test
    fun stagingResolvesOnlyJournalModelsAndPreservesCrossModelReferences() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(3u to SimpleMarykModel, 91u to ReferencesModel))
        try {
            var enumerations = 0
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override val dataModelsById = object : Map<UInt, IsRootDataModel> by store.dataModelsById {
                    override val entries get() = store.dataModelsById.entries.also { enumerations++ }
                    override val values get() = store.dataModelsById.values.also { enumerations++ }
                }
            }
            val row = SimpleMarykModel.create { value with "haha-referenced" }
            val key = SimpleMarykModel.key(row)
            val link = ReferencesModel.create { references with listOf(key) }
            val linkKey = ReferencesModel.key(link)
            val tx = backend.beginTransaction()
            tx.stage(ReferencesModel.add(linkKey to link))
            tx.stage(SimpleMarykModel.add(key to row))
            assertEquals(0, enumerations)
            assertEquals(link, tx.execute(ReferencesModel.get(linkKey)).response.values.single().values)
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(row, store.execute(SimpleMarykModel.get(key)).values.single().values)
        } finally { store.close() }
    }

    @Test
    fun anUnregisteredMemberCannotAddItsOwnDefinitionToTheJournal() = runTest {
        withStore { store ->
            val tx = store.beginTransaction()
            val row = ReferencesModel.create { references with emptyList() }
            assertFailsWith<DefNotFoundException> { tx.stage(ReferencesModel.add(row)) }
            assertEquals(0, tx.operationCount)
            tx.rollback()
        }
    }

    @Test
    fun deferredWritesMeasureTheExactCommitAndRestoreLimitsOnRollback() = runTest {
        withStore { store ->
            val model = SimpleMarykModel
            val members = List(3) { i -> model.add(model.create { value with "ha$i-" + "é".repeat(90) }) }
            var opening: TransactionResponse? = null
            val limits = store.transactionCapabilities
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override val transactionCapabilities = limits.copy(storage = limits.storage.copy(maxRequestBytes = 600u))
                override suspend fun executeTransaction(request: TransactionRequest) =
                    store.executeTransaction(request).also { if (request.requests.isEmpty()) opening = it }
            }
            val tx = backend.beginTransaction()
            tx.execute(members.first())
            val mark = tx.savepoint()
            tx.stage(members[1])
            val tooLarge = assertFailsWith<TransactionException> { tx.stage(members.last()) }
            assertEquals("requestBytes", tooLarge.response.failure?.limit)
            val submitted = TransactionRequest(tx.id, members, requireNotNull(opening).revision, tx.stagingVersion, commit = true)
            val actual = TransactionRequest.Serializer.calculateObjectProtoBufLength(submitted, WriteCache(), model.createRequestContext())
            assertEquals(actual.toULong(), tooLarge.response.failure?.actual)
            assertEquals(2, tx.operationCount)
            tx.rollbackTo(mark)
            tx.stage(members.last())
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(2, store.execute(model.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun cancellationAndLimitsCannotEnqueueAnUnacknowledgedWrite() = runTest {
        withStore { store ->
            val limits = store.transactionCapabilities
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override val transactionCapabilities = limits.copy(storage = limits.storage.copy(maxMutations = 1u))
            }
            val tx = backend.beginTransaction()
            val model = SimpleMarykModel
            val add = model.add(model.create { value with "haha-only" })
            launch {
                currentCoroutineContext().cancel()
                tx.stage(add)
            }.join()
            assertEquals(0, tx.operationCount)
            val mark = tx.savepoint()
            tx.stage(add)
            val failure = assertFailsWith<TransactionException> { tx.stage(add) }
            assertEquals("mutations", failure.response.failure?.limit)
            tx.rollbackTo(mark)
            tx.stage(add)
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(1, store.execute(model.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun incompleteStatusesReorderedKeysAndRevisionDriftPreventCommit() = runTest {
        withStore { store ->
            val model = SimpleMarykModel
            val first = model.create { value with "haha-first" }
            val second = model.create { value with "haha-second" }
            for (fault in listOf("missing", "reordered", "revision")) {
                val backend = object : IsDataStore by store, TransactionalDataStore by store {
                    override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                        val response = store.executeTransaction(request)
                        if (request.requests.isEmpty() || request.commit) return response
                        @Suppress("UNCHECKED_CAST")
                        val add = response.responses.single() as AddResponse<SimpleMarykModel>
                        return when (fault) {
                            "missing" -> response.copy(responses = listOf(add.copy(statuses = emptyList())))
                            "reordered" -> response.copy(responses = listOf(add.copy(statuses = add.statuses.reversed())))
                            else -> response.copy(revision = Bytes(byteArrayOf(91)))
                        }
                    }
                }
                val tx = backend.beginTransaction()
                val failure = assertFailsWith<TransactionException>(fault) { tx.execute(model.add(first, second)) }
                assertEquals(AtomicFailureCode.InvalidState, failure.response.failure?.code)
                assertFailsWith<TransactionException> { tx.commit() }
            }
            assertTrue(store.execute(model.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    @Test
    fun readRepliesCannotSubstituteUnrequestedOrRepeatedKeys() = runTest {
        withStore { store ->
            val model = SimpleMarykModel
            store.execute(model.add(model.create { value with "haha-first" }, model.create { value with "haha-second" }))
            val rows = store.execute(model.scan(allowTableScan = true)).values
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    if (request.requests.isEmpty()) return response
                    val repeated = List((response.responses.single() as ValuesResponse<*>).values.size) { rows.last() }
                    return response.copy(responses = listOf(ValuesResponse(model, repeated)))
                }
            }
            val first = rows.first().key
            val last = rows.last().key
            for (query in listOf(model.get(first), model.get(first, last))) {
                val tx = backend.beginTransaction(readOnly = true)
                assertFailsWith<TransactionException> { tx.executeCommittedRead(query) }
                tx.rollback()
            }
            val tx = backend.beginTransaction(readOnly = true)
            assertEquals(2, tx.executeCommittedRead(model.get(last, last)).values.size)
            tx.rollback()
        }
    }

    @Test
    fun malformedCommitAcknowledgementKeepsTheOriginalReceiptResolvable() = runTest {
        withStore { store ->
            var submissions = 0
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    return if (request.commit && ++submissions == 1) response.copy(responses = emptyList()) else response
                }
            }
            val tx = backend.beginTransaction()
            tx.stage(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-once" }))
            assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
            assertFailsWith<IllegalStateException> { tx.rollback() }
            val resolved = tx.resolveCommit()
            assertEquals(TransactionStatus.Committed, resolved.status)
            assertEquals(1, resolved.responses.size)
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        }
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
    fun cancellationWithoutAnotherSuspensionCannotReleaseASavepoint() = runTest {
        withStore { store ->
            val tx = store.beginTransaction()
            val kept = SimpleMarykModel.create { value with "haha-keep" }
            val discarded = SimpleMarykModel.create { value with "haha-discard" }
            tx.execute(SimpleMarykModel.add(kept))
            launch {
                tx.savepoint {
                    it.execute(SimpleMarykModel.add(discarded))
                    currentCoroutineContext().cancel()
                }
            }.join()
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(listOf(kept), store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.map { it.values })
        }
    }

    @Test
    fun cancelledPreviewCannotLeaveAnUnacknowledgedWriteInTheJournal() = runTest {
        withStore { store ->
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    if (!request.commit && request.requests.size == 2) currentCoroutineContext().cancel()
                    return response
                }
            }
            val tx = backend.beginTransaction()
            val kept = SimpleMarykModel.create { value with "haha-keep" }
            tx.execute(SimpleMarykModel.add(kept))
            launch {
                tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-cancel" }))
            }.join()
            assertEquals(1, tx.operationCount)
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(listOf(kept), store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.map { it.values })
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
    fun retryRequiresAnAbortedConflictAndCannotRepeatAnExplicitCommit() = runTest {
        val conflict = TransactionResponse(TransactionStatus.Aborted, failure = AtomicFailure(AtomicFailureCode.Conflict))
        withStore { store ->
            var commits = 0
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    if (request.commit && ++commits == 1) return conflict
                    return store.executeTransaction(request)
                }
            }
            val result = backend.transactionWithRetry { it.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-retry" })) }
            assertEquals(TransactionStatus.Committed, result.commit.status)
            assertEquals(2, commits)
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        }

        for (loseReply in listOf(false, true)) withStore { store ->
            var attempts = 0
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    return if (request.commit && loseReply) TransactionResponse(TransactionStatus.OutcomeUnknown) else response
                }
            }
            val failure = assertFailsWith<TransactionException> {
                backend.transactionWithRetry { tx ->
                    attempts++
                    tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-published-$attempts" }))
                    tx.commit()
                    // A second operation failed after this store published its changes.
                    throw TransactionException(conflict)
                }
            }
            assertEquals(conflict, failure.response)
            assertEquals(1, attempts)
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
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
    fun cancelledCallbackDoesNotSubmitACommitEvenIfItReturnsNormally() = runTest {
        withStore { store ->
            var commits = 0
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    if (request.commit) commits++
                    return store.executeTransaction(request)
                }
            }
            assertFailsWith<CancellationException> {
                backend.transaction { tx ->
                    tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-cancel" }))
                    currentCoroutineContext().cancel()
                }
            }
            assertEquals(0, commits)
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    @Test
    fun aFailingChildOfTheCallbackCannotFailAfterPublication() = runTest {
        withStore { store ->
            val failure = assertFailsWith<IllegalStateException> {
                store.transaction { tx ->
                    tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-child" }))
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        yield()
                        error("child failed")
                    }
                }
            }
            assertEquals("child failed", failure.message)
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    @Test
    fun confirmedCommitAtTheDeadlineKeepsItsReceiptAndCallbackValue() = runTest {
        withStore { store ->
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override val transactionCapabilities = TransactionCapabilities(store.atomicCapabilities, maxLifetimeMillis = 500u)
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    if (request.commit) {
                        // Model an uninterruptible commit whose reply arrives as the deadline fires.
                        try { delay(2_000) } catch (_: CancellationException) { }
                    }
                    return response
                }
            }
            val result = backend.transaction { tx ->
                tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-late" }))
                "confirmed"
            }
            assertEquals(TransactionStatus.Committed, result.commit.status)
            assertEquals("confirmed", result.value)
            assertEquals(result.commit, result.transaction.resolveCommit())
            assertEquals(1, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun cancellationWhileReturningAKnownCommitRetainsTheReceipt() = runTest {
        withStore { store ->
            var commits = 0
            val backend = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    val response = store.executeTransaction(request)
                    if (request.commit) {
                        commits++
                        currentCoroutineContext().cancel()
                    }
                    return response
                }
            }
            val failure = assertFailsWith<TransactionCancellationException> {
                backend.transaction { tx -> tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-known" })) }
            }
            assertEquals(TransactionStatus.Committed, failure.transaction.resolveCommit().status)
            assertEquals(1, commits)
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
