package maryk.datastore.foundationdb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.requireAllSuccessful
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.ServerFail
import maryk.datastore.shared.receiptStorageStatistics
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.transaction
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class FoundationDBSnapshotReadsTest {
    private val model = SimpleMarykModel

    private suspend fun withStore(block: suspend (FoundationDBDataStore) -> Unit) {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "native-snapshot", Uuid.random().toString()),
            dataModelsById = mapOf(1u to model),
            keepAllVersions = false,
        )
        try { block(store) } finally { store.close() }
    }

    @Test
    fun singleWriterHistorySurvivesReopenWithoutAdvertisingClusterSnapshots() = runBlocking {
        val directory = listOf("maryk", "single-writer-history", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(
            directoryPath = directory,
            dataModelsById = mapOf(1u to model),
            keepAllVersions = true,
        )
        val original = model.create { value with "ha-original" }
        val key = model.key(original)
        val first = open()
        val boundary = try {
            assertFailsWith<RequestException> { first.captureSnapshotVersion() }
            first.execute(model.add(key to original)).requireAllSuccessful()
            first.captureSingleWriterSnapshotVersion()
        } finally { first.close() }
        val second = open()
        try {
            second.execute(model.change(key.change(Change(model.ref { value } with "ha-changed")))).requireAllSuccessful()
            assertEquals(original, second.execute(model.get(key, toVersion = boundary)).values.single().values)
            assertEquals("ha-changed", second.execute(model.get(key)).values.single().values { value })
        } finally { second.close() }
        withStore { assertFailsWith<IllegalStateException> { it.captureSingleWriterSnapshotVersion() } }
    }

    @Test
    fun enablingCoordinatedHistoryPreservesExecutionSettings() {
        val original = FoundationDBExecutionConfiguration(maxTransactionWorkBytes = 8192L)
        original.fieldChunkBytes = 4096
        val coordinated = original.withCoordinatedHistory()
        assertTrue(!original.coordinatedHistory)
        assertTrue(coordinated.coordinatedHistory)
        assertEquals(original.maxTransactionWorkBytes, coordinated.maxTransactionWorkBytes)
        assertEquals(original.fieldChunkBytes, coordinated.fieldChunkBytes)
    }

    @Test
    fun coordinatedHistoryFencesInFlightWritesAndSurvivesReopen() = runBlocking {
        val directory = listOf("maryk", "coordinated-history", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(
            directoryPath = directory,
            dataModelsById = mapOf(1u to model),
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration().withCoordinatedHistory(),
        )
        val original = model.create { value with "ha-original" }
        val key = model.key(original)
        val first = open()
        val second = open()
        var cutoff: ULong
        try {
            first.execute(model.add(key to original)).requireAllSuccessful()
            val entered = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val pending = async {
                second.transaction { tx ->
                    tx.execute(model.change(key.change(Change(model.ref { value } with "ha-changed"))))
                    entered.complete(Unit)
                    proceed.await()
                }
            }
            entered.await()
            // Simulate a writer well ahead of the other server's wall clock.
            first.runTransaction { first.clockWatermarks.recordReceipt(it, "ahead", HLC().timestamp + (1uL shl 44)) }
            cutoff = first.captureCoordinatedSnapshotVersion()
            proceed.complete(Unit)
            assertEquals(TransactionStatus.Committed, pending.await().commit.status)
            assertEquals("ha-changed", first.execute(model.get(key)).values.single().values { value })
            assertEquals(original, first.execute(model.get(key, toVersion = cutoff)).values.single().values)
            val later = model.create { value with "ha-later" }
            val laterKey = model.key(later)
            // Put a real FDB conflict between preparing an ordinary write and committing it.
            second.afterOrdinaryMutationPrepared.value = {
                second.afterOrdinaryMutationPrepared.value = null
                first.runTransaction { first.clockWatermarks.recordReceipt(it, "ahead", cutoff + (1uL shl 42)) }
                cutoff = runBlocking { first.captureCoordinatedSnapshotVersion() }
            }
            val stale = second.execute(model.add(laterKey to later)).statuses.single()
            assertIs<ServerFail<*>>(stale)
            assertTrue(stale.cause?.message.orEmpty().contains("history cutoff"))
            assertTrue(first.execute(model.get(laterKey)).values.isEmpty())
            second.execute(model.add(laterKey to later)).requireAllSuccessful()
            assertEquals(key, first.execute(model.scan(toVersion = cutoff, allowTableScan = true)).values.single().key)
            val versions = listOf(first, second).map { async { it.captureCoordinatedSnapshotVersion() } }.awaitAll()
            assertTrue(versions.all { it > cutoff })
            assertEquals(2, versions.distinct().size)
            cutoff = versions.max()
        } finally {
            second.close()
            first.close()
        }
        assertFailsWith<IllegalStateException> {
            FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model))
        }
        val reopened = open()
        try {
            assertTrue(reopened.captureCoordinatedSnapshotVersion() > cutoff)
        } finally { reopened.close() }
    }

    @Test
    fun firstGetPinsMissingRowsAndOldValuesWithoutAReceipt() = runBlocking {
        withStore { store ->
            val original = model.create { value with "ha-original" }
            val key = model.key(original)
            val later = model.key(original)
            store.execute(model.add(key to original)).requireAllSuccessful()
            val before = assertNotNull(store.receiptStorageStatistics())
            val escaped = store.readAtNativeSnapshot {
                assertNull(getOrNull(model, later))
                store.execute(model.change(key.change(Change(model.ref { value } with "ha-changed")))).requireAllSuccessful()
                store.execute(model.add(later to original)).requireAllSuccessful()
                assertNull(getOrNull(model, later))
                assertEquals(original, execute(model.get(key)).values.single().values)
                assertEquals(key, execute(model.scan(allowTableScan = true)).values.single().key)
                this
            }
            assertFailsWith<IllegalStateException> { escaped.execute(model.scan(allowTableScan = true)) }
            assertEquals(before, store.receiptStorageStatistics())
            assertEquals("ha-changed", store.execute(model.get(key)).values.single().values { value })
            assertEquals(2, store.readAtNativeSnapshot { execute(model.scan(allowTableScan = true)).values.size })
        }
    }

    @Test
    fun scanPinsContinuationAndParallelReadsAcrossHardDeletion() = runBlocking {
        withStore { store ->
            val rows = List(3) { model.create { value with "ha-$it" } }
            store.execute(model.add(*rows.toTypedArray())).requireAllSuccessful()
            val expected = store.execute(model.scan(allowTableScan = true)).values
            store.readAtNativeSnapshot {
                val first = execute(model.scan(allowTableScan = true, limit = 1u))
                val last = expected.last().key
                store.execute(model.delete(last, hardDelete = true)).requireAllSuccessful()
                val remaining = execute(model.scan(allowTableScan = true, limit = 3u, cursor = assertNotNull(first.nextCursor)))
                assertEquals(expected, first.values + remaining.values)
                coroutineScope {
                    assertEquals(expected, expected.map { async { getOrNull(model, it.key) } }.awaitAll())
                }
            }
            assertEquals(2, store.execute(model.scan(allowTableScan = true)).values.size)
        }
    }

    @Test
    fun rejectsHistoricalCutoffsAndTransactionScopes() = runBlocking {
        withStore { store ->
            assertFailsWith<RequestException> {
                store.readAtNativeSnapshot { execute(model.scan(toVersion = 10uL)) }
            }
            assertFailsWith<IllegalStateException> {
                store.transaction(readOnly = true) { store.readAtNativeSnapshot { execute(model.scan(allowTableScan = true)) } }
            }
        }
    }

    @Test
    fun cancellationClosesEscapedReceiverAndReleasesReadResources() = runBlocking {
        withStore { store ->
            val entered = CompletableDeferred<FoundationDBSnapshotReads>()
            val job = launch {
                store.readAtNativeSnapshot {
                    execute(model.scan(allowTableScan = true))
                    entered.complete(this)
                    awaitCancellation()
                }
            }
            val receiver = entered.await()
            job.cancelAndJoin()
            assertFailsWith<IllegalStateException> { receiver.execute(model.scan(allowTableScan = true)) }
            assertEquals(0, store.readAtNativeSnapshot { execute(model.scan(allowTableScan = true)).values.size })
        }
    }

    @Test
    fun expiryNeverRestartsTheBlockOrRefreshesTheReadVersion() = runBlocking {
        withStore { store ->
            var attempts = 0
            assertFailsWith<FoundationDBSnapshotExpiredException> {
                store.readAtNativeSnapshot {
                    attempts++
                    execute(model.scan(allowTableScan = true))
                    delay(4100)
                    execute(model.scan(allowTableScan = true))
                }
            }
            assertEquals(1, attempts)
            assertEquals(0, store.readAtNativeSnapshot { execute(model.scan(allowTableScan = true)).values.size })
        }
    }
}
