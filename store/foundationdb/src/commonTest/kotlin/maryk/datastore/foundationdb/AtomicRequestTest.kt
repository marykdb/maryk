package maryk.datastore.foundationdb

import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancelAndJoin
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.models.key
import maryk.core.query.createRequestContext
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.change
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.beginTransaction
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.requests.add
import maryk.core.query.pairs.with
import maryk.core.query.responses.AtomicStatus
import maryk.test.models.SimpleMarykModel
import maryk.test.models.Log
import maryk.datastore.test.assertExhaustedRevisionStillReplaysReceipts
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.runTransactionDataStoreTests
import maryk.datastore.test.runAtomicDataStoreTests
import maryk.datastore.test.createAtomicReceiptForReopen
import maryk.datastore.test.assertConcurrentReceiptStoreIdentity
import maryk.datastore.test.createTransactionReceiptForReopen
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.TransactionAbort
import maryk.core.query.responses.TransactionResponse
import maryk.datastore.shared.rejectAtomicLimit
import maryk.datastore.shared.executeAtomic
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import maryk.datastore.test.testTransactionCompetingStores
import maryk.datastore.test.assertParallelTransactionPublication
import maryk.datastore.test.assertTransactionHistories
import maryk.datastore.test.testAtomicCompetingStores
import maryk.datastore.shared.supportsAtomicRequests
import maryk.datastore.shared.updates.UpdateStreamGapException
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class AtomicRequestTest {
    @Test
    fun atomicDeletesValidateEveryTargetBeforePublicationAndReplayAfterKeyReuse() = runTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "atomic-delete", Random.nextInt().toString()),
            dataModelsById = dataModelsForTests,
        )
        try {
            val model = SimpleMarykModel
            val row = model.create { value with "ha-delete" }
            val first = model.key(row)
            val second = model.key(row)
            val missing = model.key(row)
            store.execute(model.add(first to row, second to row))
            val initial = store.execute(model.get(first, second)).values.associate { it.key to it.lastVersion }
            val deleteFirst = model.delete(first, lastVersion = initial.getValue(first))
            val secondVersion = initial.getValue(second)
            for (invalid in listOf(model.delete(missing), model.delete(second, lastVersion = secondVersion - 1uL))) {
                val rejected = store.executeAtomic(AtomicRequest(Uuid.random().toString(), deleteFirst, invalid))
                assertEquals(AtomicStatus.Rejected, rejected.status)
                assertEquals(initial, store.execute(model.get(first, second)).values.associate { it.key to it.lastVersion })
            }

            val request = AtomicRequest("delete-both", deleteFirst, model.delete(second, lastVersion = secondVersion))
            val committed = store.executeAtomic(request)
            assertEquals(AtomicStatus.Committed, committed.status)
            assertTrue(store.execute(model.get(first, second)).values.isEmpty())
            store.execute(model.delete(first, hardDelete = true))
            store.execute(model.add(first to row))
            assertEquals(committed, store.executeAtomic(request))
            assertEquals(first, store.execute(model.get(first, second)).values.single().key)
        } finally { store.close() }
    }

    @Test
    fun exhaustedRevisionStillReplaysReceipts() = runTest {
        val directory = listOf("maryk", "receipt-exhaustion", Random.nextInt().toString())
        assertExhaustedRevisionStillReplaysReceipts {
            FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                dataModelsById = mapOf(1u to Log),
            )
        }
    }

    @Test
    fun interruptedBulkWindowReportsGapAndKeepsTheCommittedRows() = runTest {
        val model = SimpleMarykModel
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "bulk-notification-failure", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to model),
        )
        val values = listOf("haha bulk one", "haha bulk two", "haha bulk three").map { text ->
            model.create { value with text }
        }
        val keys = values.map { model.key(it) }
        val request = model.get(*keys.toTypedArray())
        val events = Channel<Result<IsUpdateResponse<SimpleMarykModel>>>(Channel.UNLIMITED)
        val listener = launch {
            store.executeFlow(request).catch { events.send(Result.failure(it)) }
                .collect { events.send(Result.success(it)) }
        }
        try {
            assertTrue(assertIs<InitialValuesUpdate<SimpleMarykModel>>(events.receive().getOrThrow()).values.isEmpty())
            store.beforeBulkUpdatePublication.value = { error("Interrupted before bulk notifications") }
            assertFailsWith<IllegalStateException> {
                store.bulkAdd(model.add(*keys.zip(values).toTypedArray()), concurrency = 2)
            }
            store.beforeBulkUpdatePublication.value = null
            val failure = withContext(Dispatchers.Default) { withTimeoutOrNull(2.seconds) { events.receive() } }
            assertIs<UpdateStreamGapException>(failure?.exceptionOrNull())
            val primary = store.execute(request).values
            assertEquals(keys.take(2).toSet(), primary.map { it.key }.toSet())
            assertEquals(primary, assertIs<InitialValuesUpdate<SimpleMarykModel>>(store.executeFlow(request).first()).values)
            val later = assertIs<AddSuccess<SimpleMarykModel>>(
                store.execute(model.add(keys.last() to values.last())).statuses.single(),
            )
            assertTrue(primary.all { it.lastVersion < later.version })
        } finally { listener.cancelAndJoin(); store.beforeBulkUpdatePublication.value = null; store.close() }
    }

    @Test
    fun bulkAddOwnsValuesBeforeProcessingLaterWindows() = runTest {
        val model = LaggedSnapshotRecord
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "bulk-input-ownership", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to model),
        )
        try {
            val firstKey = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
            val secondKey = model.key(ByteArray(model.Meta.keyByteSize) { 2 })
            val submittedItems = mutableListOf("submitted")
            val first = model.create {
                enabled with "yes"
                items with listOf("first")
                rank with "first"
            }
            val second = model.create {
                enabled with "yes"
                items with submittedItems
                rank with "second"
            }
            store.beforeBulkUpdatePublication.value = {
                submittedItems[0] = "mutated"
                store.beforeBulkUpdatePublication.value = null
            }

            val result = store.bulkAdd(model.add(firstKey to first, secondKey to second), concurrency = 1)

            assertEquals(listOf(firstKey, secondKey), result.statuses.map { assertIs<AddSuccess<LaggedSnapshotRecord>>(it).key })
            assertEquals(listOf("mutated"), submittedItems)
            assertEquals(listOf("submitted"), store.execute(model.get(secondKey)).values.single().values { items })
        } finally {
            store.beforeBulkUpdatePublication.value = null
            store.close()
        }
    }

    @Test
    fun bulkAddRejectsMismatchedExplicitKeysBeforeCommitting() = runTest {
        val model = SimpleMarykModel
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "bulk-input-shape", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to model),
        )
        try {
            val rows = listOf("haha first", "haha second").map { text -> model.create { value with text } }
            val keys = rows.mapTo(mutableListOf()) { model.key(it) }
            val request = AddRequest(AddRequest.create(context = model.createRequestContext()) {
                to with model
                objects with rows
                keysForObjects with keys
            })
            keys.removeAt(keys.lastIndex)

            assertFailsWith<RequestException> { store.bulkAdd(request, concurrency = 1) }
            assertTrue(store.execute(model.get(keys.single())).values.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun transactionStagingHintDoesNotBecomeTheDurableClock() = runTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "transaction-clock-boundary", Random.nextInt().toString()),
            dataModelsById = dataModelsForTests,
        )
        try {
            val values = SimpleMarykModel.create { value with "haha-clock" }
            val key = SimpleMarykModel.key(values)
            val result = store.executeTransaction(TransactionRequest(
                "clock-boundary", listOf(SimpleMarykModel.add(key to values)),
                stagingVersion = ULong.MAX_VALUE - 2uL, commit = true,
            ))
            val versions = store.execute(SimpleMarykModel.get(key)).values.map { it.lastVersion }
            assertEquals(TransactionStatus.Committed, result.status)
            assertTrue(versions.single() < ULong.MAX_VALUE - 2uL)
            val nextValues = SimpleMarykModel.create { value with "haha-next" }
            assertEquals(AtomicStatus.Committed, store.executeAtomic(AtomicRequest(
                "clock-still-usable", SimpleMarykModel.add(SimpleMarykModel.key(nextValues) to nextValues),
            )).status)
        } finally { store.close() }
    }

    // Each shared contract runs many integration cases against the real server.
    @Test
    fun sharedTransactionContract() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "transaction", Random.nextInt().toString()), dataModelsById = dataModelsForTests, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            runTransactionDataStoreTests(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun sharedAtomicContract() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "atomic", Random.nextInt().toString()), dataModelsById = dataModelsForTests, keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            assertTrue(store.supportsAtomicRequests)
            runAtomicDataStoreTests(store)
        } finally {
            store.close()
        }
    }
    @Test
    fun competingStoreInstances() = runTest {
        val directory = listOf("maryk", "atomic-race", Random.nextInt().toString())
        val first = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory, dataModelsById = dataModelsForTests)
        try {
            val second = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory, dataModelsById = dataModelsForTests)
            try {
                testAtomicCompetingStores(first, second)
                testTransactionCompetingStores(first, second)
                assertTransactionHistories(first, second)
            } finally {
                second.close()
            }
        } finally { first.close() }
    }
    @Test
    fun parallelCommitPublishesWholeCrossModelState() = runTest {
        val directory = listOf("maryk", "parallel-commit-publication", Random.nextInt().toString())
        suspend fun open() = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory, dataModelsById = dataModelsForTests)
        val first = open()
        try {
            val second = open()
            try {
                val observer = open()
                try {
                    assertParallelTransactionPublication(first, second, observer)
                } finally {
                    observer.close()
                }
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun concurrentOpenKeepsOneReceiptStoreIdentity() = runTest {
        val directory = listOf("maryk", "receipt-identity-race", Random.nextInt().toString())
        assertConcurrentReceiptStoreIdentity {
            FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                dataModelsById = dataModelsForTests)
        }
    }

    @Test
    fun receiptSurvivesReopen() = runTest {
        val directory = listOf("maryk", "atomic-receipt", Random.nextInt().toString())
        suspend fun open() = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory, dataModelsById = dataModelsForTests)
        var store = open()
        try {
            val (request, committed) = createAtomicReceiptForReopen(store)
            val receiptOrigin = Uuid.random()
            val (journal, journalCommit) = createTransactionReceiptForReopen(store, receiptOrigin)
            val totals = store.receiptStorageStatistics()
            assertEquals(2L, totals.receiptCount)
            assertEquals(2L, totals.compactCount)
            assertEquals(4L, totals.entryCount)
            val receiptStoreId = requireNotNull(store.transactionReceiptStoreId)
            store.close()
            store = open()
            assertEquals(receiptStoreId, store.transactionReceiptStoreId)
            assertEquals(committed, store.executeAtomic(request))
            assertEquals(journalCommit, store.readTransactionReceipt(journal, receiptOrigin))
            assertEquals(journalCommit, store.executeTransaction(journal))
            assertEquals(totals, store.receiptStorageStatistics())
        } finally { store.close() }
    }
    @Test
    fun largeValueSharesAnAtomicCommitWithEarlierMember() = runTest {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "atomic-value-limit", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try {
            val request = AtomicRequest("native-value-limit",
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-first" }),
                SimpleMarykModel.add(SimpleMarykModel.create { value with ("ha" + "x".repeat(100_000)) }))
            val result = store.executeAtomic(request)
            assertEquals(AtomicStatus.Committed, result.status)
            assertEquals(result.status, store.executeAtomic(request).status)
            assertEquals(2, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)

            val oversized = store.executeAtomic(AtomicRequest("large-value-over-budget",
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-second" }),
                SimpleMarykModel.add(SimpleMarykModel.create { value with ("ha" + "x".repeat(1_048_576)) })))
            assertEquals(AtomicStatus.Rejected, oversized.status)
            assertEquals(AtomicFailureCode.LimitExceeded, oversized.failure?.code)
            assertEquals("requestBytes", oversized.failure?.limit)
            assertEquals(2, store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        } finally { store.close() }
    }

    @Test
    fun limitShapedNotificationFailureDoesNotClaimRollback() = runTest {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "atomic-postcommit-limit", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try {
            val request = AtomicRequest("postcommit-limit", SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-postcommit" }))
            store.beforeUpdateEmission.value = { rejectAtomicLimit("workBytes", 0uL, 1uL) }
            assertEquals(AtomicStatus.OutcomeUnknown, store.executeAtomic(request).status)
            store.beforeUpdateEmission.value = null
            assertEquals(AtomicStatus.Committed, store.executeAtomic(request).status)
        } finally { store.beforeUpdateEmission.value = null; store.close() }
    }

    @Test
    fun retryRecoversCommitAfterNotificationFailure() = runTest {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "atomic-unknown", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try {
            val request = AtomicRequest("unknown", SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-unknown" }))
            store.beforeUpdateEmission.value = { error("Injected failure after native commit") }
            assertEquals(AtomicStatus.OutcomeUnknown, store.executeAtomic(request).status)
            store.beforeUpdateEmission.value = null
            assertEquals(AtomicStatus.Committed, store.executeAtomic(request).status)
        } finally { store.beforeUpdateEmission.value = null; store.close() }
    }
    @Test
    fun transactionStartsAboveVersionsWrittenByAnotherLiveInstance() = runTest {
        val directory = listOf("maryk", "transaction-clock", Random.nextInt().toString())
        val first = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory, dataModelsById = dataModelsForTests)
        val second = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory, dataModelsById = dataModelsForTests)
        try {
            val values = SimpleMarykModel.create { value with "haha-future" }
            val key = SimpleMarykModel.key(values)
            val future = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u).timestamp
            first.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(key, future, future, 0, false, values)))
            val tx = second.beginTransaction()
            assertTrue(tx.stagingVersion > future)
            tx.execute(SimpleMarykModel.change(key.change(Change(SimpleMarykModel.ref { value } with "haha-first"))))
            val staged = tx.execute(SimpleMarykModel.get(key)).response.values.single()
            tx.execute(SimpleMarykModel.change(key.change(Change(SimpleMarykModel.ref { value } with "haha-final"), lastVersion = staged.lastVersion)))
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals("haha-final", first.execute(SimpleMarykModel.get(key)).values.single().values[SimpleMarykModel.ref { value }])
        } finally { second.close(); first.close() }
    }

    @Test
    fun postCommitTransactionAbortCannotClaimRollback() = runTest {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "transaction-postcommit", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try {
            val tx = store.beginTransaction()
            tx.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-published" }))
            store.beforeUpdateEmission.value = { throw TransactionAbort(TransactionResponse(TransactionStatus.Aborted)) }
            assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
            store.beforeUpdateEmission.value = null
            assertEquals(TransactionStatus.Committed, tx.resolveCommit().status)
        } finally { store.beforeUpdateEmission.value = null; store.close() }
    }

    @Test
    fun notificationFailureTerminatesListenersInsteadOfLeavingThemStale() = runTest {
        val model = LaggedSnapshotRecord
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "transaction-notifications", Random.nextInt().toString()), dataModelsById = mapOf(1u to model))
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val request = model.get(key)
        val seeded = model.create { enabled with "yes"; items with listOf("initial"); rank with "rank" }
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val failures = Channel<Throwable>(1)
        val firstAppendDelivered = CompletableDeferred<Unit>()
        val listener = launch(start = CoroutineStart.LAZY) {
            store.executeFlow(request).catch { failures.send(it) }.collect { update ->
                events.send(update)
                if (update is ChangeUpdate) firstAppendDelivered.complete(Unit)
            }
        }
        try {
            assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(key to seeded)).statuses.single())
            listener.start()
            val opening = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive())
            assertEquals(store.execute(request).values, opening.values)
            val tx = store.beginTransaction()
            val items = model.ref { items }
            for (item in listOf("first", "second")) {
                tx.execute(model.change(key.change(ListChange(items.change(addValuesToEnd = listOf(item))))))
            }
            var emissions = 0
            store.beforeUpdateEmission.value = {
                if (++emissions == 2) {
                    firstAppendDelivered.await()
                    error("Injected notification failure")
                }
            }
            assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
            val delivered = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receive())
            val partial = processUpdateResponse(delivered, opening.values)
            assertEquals(listOf("initial", "first"), partial.single().values[items])
            val gap = assertIs<UpdateStreamGapException>(failures.receive())
            assertTrue(gap.message.orEmpty().contains("notifications"))
            store.beforeUpdateEmission.value = null
            assertEquals(TransactionStatus.Committed, tx.resolveCommit().status)
            val primary = store.execute(request).values
            val fresh = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(store.executeFlow(request).first())
            assertEquals(listOf("initial", "first", "second"), primary.single().values[items])
            assertEquals(primary, processUpdateResponse(fresh, partial))
        } finally { listener.cancelAndJoin(); store.beforeUpdateEmission.value = null; store.close() }
    }

    @Test
    fun ordinaryCommittedWriteReportsGapWhenItsNotificationFails() = runTest {
        val model = SimpleMarykModel
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "ordinary-notification-failure", Random.nextInt().toString()),
            dataModelsById = mapOf(1u to model),
        )
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val request = model.get(key)
        val events = Channel<Result<IsUpdateResponse<SimpleMarykModel>>>(Channel.UNLIMITED)
        val listener = launch {
            store.executeFlow(request).catch { events.send(Result.failure(it)) }
                .collect { events.send(Result.success(it)) }
        }
        try {
            assertEquals(emptyList(), assertIs<InitialValuesUpdate<SimpleMarykModel>>(events.receive().getOrThrow()).values)
            val values = model.create { value with "haha committed" }
            store.beforeUpdateEmission.value = { error("Injected ordinary notification failure") }
            assertIs<ServerFail<SimpleMarykModel>>(store.execute(model.add(key to values)).statuses.single())
            store.beforeUpdateEmission.value = null
            val primary = store.execute(request).values
            assertEquals(values, primary.single().values)
            val termination = withContext(Dispatchers.Default) { withTimeoutOrNull(2.seconds) { events.receive() } }
            assertIs<UpdateStreamGapException>(termination?.exceptionOrNull())
            val fresh = assertIs<InitialValuesUpdate<SimpleMarykModel>>(store.executeFlow(request).first())
            assertEquals(primary, fresh.values)
        } finally { listener.cancelAndJoin(); store.beforeUpdateEmission.value = null; store.close() }
    }

    @Test
    fun transactionContractWithoutHistory() = runTest {
        val store = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = listOf("maryk", "transaction-current", Random.nextInt().toString()), dataModelsById = dataModelsForTests)
        try { runTransactionDataStoreTests(store) } finally { store.close() }
    }

}
