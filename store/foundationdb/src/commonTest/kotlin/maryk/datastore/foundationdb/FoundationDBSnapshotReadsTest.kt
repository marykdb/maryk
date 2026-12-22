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
import maryk.datastore.shared.receiptStorageStatistics
import maryk.datastore.shared.transaction
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
