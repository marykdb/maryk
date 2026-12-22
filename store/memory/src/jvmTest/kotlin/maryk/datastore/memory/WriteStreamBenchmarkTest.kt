package maryk.datastore.memory

import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.measureTime
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.AtomicReceiptCodec
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReceiptStorageStatistics
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.WriteStreamOptions
import maryk.datastore.shared.WriteStreamResult
import maryk.datastore.shared.writeStream
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runWriteStreamBenchmark
import maryk.test.models.SimpleMarykModel

class WriteStreamBenchmarkTest {
    @Test
    fun compareWrites() = runBlocking {
        if (System.getenv("MARYK_WRITE_STREAM_BENCHMARK") != "1") return@runBlocking
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        try {
            runWriteStreamBenchmark(store)
        } finally { store.close() }
    }

    @Test
    fun compareReceiptFormats() = runBlocking {
        if (System.getenv("MARYK_WRITE_STREAM_BENCHMARK") != "1") return@runBlocking
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        try {
            measureReceipts(store)
        } finally { store.close() }
    }

    /** Measure actual encoded receipt values, excluding storage keys, wrappers and engine overhead. */
    private suspend fun measureReceipts(store: InMemoryDataStore) {
        val codec = AtomicReceiptCodec(store.dataModelsById)
        val requests = mutableListOf<TransactionRequest>()
        val writer = object : IsDataStore by store, TransactionalDataStore by store, AtomicDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                requests += request
                return store.executeTransaction(request)
            }
        }
        suspend fun measure(
            kind: String, size: Int, count: Int, request: TransactionRequest, before: ReceiptStorageStatistics
        ) {
            val receipt = store.readTransactionReceipt(request)
            check(receipt.status == TransactionStatus.Committed)
            val fingerprint = codec.transactionFingerprint(request)
            val full = codec.transactionReceipt(fingerprint, receipt)
            val compact = codec.transactionReceipt(fingerprint, receipt, request)
            val after = store.receiptStorageStatistics()
            check(after.compactCount == before.compactCount + 1)
            check(after.valueBytes - before.valueBytes == compact.size.toLong())
            check(codec.replayTransaction(full, fingerprint, request) == receipt)
            check(codec.replayTransaction(compact, fingerprint, request) == receipt)

            // Alternate order. The identical precomputed fingerprint removes hashing and
            // backend I/O from both sides of this codec-only comparison.
            val iterations = maxOf(12, 2048 / count)
            val paths = listOf("encodeFull", "encodeCompact", "replayFull", "replayCompact")
            val samples = paths.associateWith { mutableListOf<Long>() }
            repeat(12) { round ->
                val offset = round % paths.size
                for (path in paths.drop(offset) + paths.take(offset)) {
                    var total = 0L
                    val elapsed = measureTime {
                        repeat(iterations) {
                            total += when (path) {
                                "encodeFull" -> codec.transactionReceipt(fingerprint, receipt).size
                                "encodeCompact" -> codec.transactionReceipt(fingerprint, receipt, request).size
                                "replayFull" -> codec.replayTransaction(full, fingerprint, request).responses.size
                                else -> codec.replayTransaction(compact, fingerprint, request).responses.size
                            }
                        }
                    }
                    check(total > 0)
                    if (round >= 5) samples.getValue(path).add(elapsed.inWholeNanoseconds / iterations)
                }
            }
            println("STREAM_RECEIPT kind=$kind bytes=$size rows=$count full=${full.size} compact=${compact.size}")
            for ((path, times) in samples) {
                println("RECEIPT_TIME kind=$kind bytes=$size rows=$count path=$path medianNs=${times.sorted()[3]} samplesNs=$times")
            }
        }
        for ((size, count) in listOf(64 to 1, 64 to 16, 64 to 64, 64 to 500, 32768 to 16)) {
            requests.clear()
            val add = SimpleMarykModel.add(SimpleMarykModel.create { value with "ha".padEnd(size, 'x') })
            val before = store.receiptStorageStatistics()
            val result = writer.writeStream(List(count) { add }.asFlow(),
                WriteStreamOptions(maxBufferDuration = Duration.INFINITE))
            check(result is WriteStreamResult.Completed && result.progress.committedItems == count.toLong())
            val request = requests.single()
            check(request.initialStateChecks && request.commit)
            measure("add", size, count, request, before)
            if (size != 64) continue

            suspend fun commit(kind: String, members: List<IsStoreRequest<*, *>>, atomic: Boolean) {
                val journal = TransactionRequest(Uuid.random().toString(), members, commit = true, initialStateChecks = atomic)
                val previous = store.receiptStorageStatistics()
                val response = store.executeTransaction(journal)
                check(response.status == TransactionStatus.Committed) { response.toString() }
                check(store.readTransactionReceipt(journal) == response)
                measure(kind, size, count, journal, previous)
            }

            val model = SimpleMarykModel
            val row = model.create { value with "ha".padEnd(size, 'x') }
            val keys = List(count) { model.key(row) }
            val ref = model.ref { value }
            store.execute(model.add(*keys.map { it to row }.toTypedArray()))
            commit("change", keys.map { model.change(it.change(Change(ref with "ha-next".padEnd(size, 'y')))) }, true)
            commit("softDelete", keys.map { model.delete(it) }, true)
            commit("hardDelete", keys.map { model.delete(it, hardDelete = true) }, false)
            if (count <= 64) commit("mixed", keys.flatMap { key ->
                listOf(model.add(key to row), model.get(key), model.change(key.change(Change(ref with "ha-edited"))),
                    model.delete(key, hardDelete = true))
            }, false)
        }
    }
}
