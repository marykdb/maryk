package maryk.datastore.test

import kotlin.time.measureTime
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.asFlow
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.WriteStreamOptions
import maryk.datastore.shared.WriteStreamResult
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.receiptStorageStatistics
import maryk.datastore.shared.transactionWithRetry
import maryk.datastore.shared.writeStream
import maryk.test.models.SimpleMarykModel

/** Local comparison. Use fresh keys on every pass and verify all persisted values outside the timer. */
suspend fun runWriteStreamBenchmark(
    store: IsDataStore,
    bulk: (suspend (AddRequest<SimpleMarykModel>) -> Unit)? = null,
) {
    val model = SimpleMarykModel
    val ref = model.ref { value }
    // Hide the optional atomic capability to run the original ordered stream on the same store.
    val ordered = object : IsDataStore by store, TransactionalDataStore by (store as TransactionalDataStore) {}
    val methods = listOf("single", "multi", "multiStage", "atomic", "preview", "stage", "orderedStream", "stream") +
        if (bulk == null) emptyList() else listOf("bulkAdd")
    for ((length, count, group) in listOf(Triple(64, 128, 64), Triple(32768, 32, 16))) {
        val samples = methods.associateWith { mutableListOf<Long>() }
        val values = List(count) { i -> model.create { value with "ha-$i-".padEnd(length, 'x') } }
        val options = WriteStreamOptions(maxItems = group)
        repeat(9) { round ->
            val offset = round % methods.size
            for (index in methods.indices) {
                val method = methods[(index + offset) % methods.size]
                val rows = values.map { model.key(it) to it }
                val batched = method == "multi" || method == "multiStage" || method == "bulkAdd"
                val adds = if (batched) emptyList() else rows.map { model.add(it) }
                val blocks = if (method == "single") emptyList() else adds.chunked(group)
                val multi = if (batched) rows.chunked(group).map { model.add(*it.toTypedArray()) } else emptyList()
                val time = measureTime {
                    when (method) {
                        "single" -> for (request in adds) store.execute(request)
                        "multi" -> for (request in multi) store.execute(request)
                        "multiStage" -> for (request in multi) {
                            val result = store.transactionWithRetry { it.stage(request) }
                            check(result.commit.status == TransactionStatus.Committed)
                        }
                        "bulkAdd" -> for (request in multi) checkNotNull(bulk)(request)
                        "atomic" -> for (block in blocks) {
                            val reply = store.executeAtomic(AtomicRequest(Uuid.random().toString(), block))
                            check(reply.status == AtomicStatus.Committed) { reply.toString() }
                        }
                        "stage", "preview" -> for (block in blocks) {
                            val result = store.transactionWithRetry { tx ->
                                if (method == "preview") tx.executeBatch(block)
                                else for (request in block) tx.stage(request)
                            }
                            check(result.commit.status == TransactionStatus.Committed)
                        }
                        "orderedStream", "stream" -> {
                            val writer = if (method == "orderedStream") ordered else store
                            val result = writer.writeStream(adds.asFlow(), options)
                            check(result is WriteStreamResult.Completed && result.progress.committedItems == count.toLong()
                                && result.progress.committedBatches == blocks.size.toLong()) { result.toString() }
                        }
                    }
                }
                for (part in rows.chunked(group)) {
                    val persisted = store.execute(model.get(*Array(part.size) { part[it].first })).values
                    check(persisted.associate { it.key to it.values[ref] } == part.associate { it.first to it.second[ref] })
                }
                if (round >= 2) samples.getValue(method).add(time.inWholeMicroseconds)
            }
        }
        for ((method, times) in samples) {
            println("WRITE_STREAM bytes=$length rows=$count group=$group path=$method medianUs=${times.sorted()[times.size / 2]} samplesUs=$times")
        }
    }
    val stats = store.receiptStorageStatistics()
    if (stats == null) return measureMutationReceipts(store)
    check(stats.receiptCount == 9L * 2 * 2 * 6)
    val times = List(7) { measureTime { check(store.receiptStorageStatistics() == stats) }.inWholeMicroseconds }
    println("RECEIPT_STATS count=${stats.receiptCount} compact=${stats.compactCount} entries=${stats.entryCount} " +
        "keys=${stats.keyBytes} values=${stats.valueBytes} medianUs=${times.sorted()[3]} samplesUs=$times")
    measureMutationReceipts(store)
}

/** Include the transport, fingerprint and backend. Keep seed writes outside the measurements. */
private suspend fun measureMutationReceipts(store: IsDataStore) {
    val model = SimpleMarykModel
    val row = model.create { value with "ha".padEnd(64, 'x') }
    val ref = model.ref { value }
    for (kind in listOf("change", "softDelete", "mixed")) {
        val commits = mutableListOf<Long>()
        val retries = mutableListOf<Long>()
        val before = store.receiptStorageStatistics()
        repeat(12) { round ->
            val keys = List(64) { model.key(row) }
            store.execute(model.add(*keys.map { it to row }.toTypedArray()))
            val edits = keys.map { model.change(it.change(Change(ref with "ha-next".padEnd(64, 'y')))) }
            val members = when (kind) {
                "change" -> edits
                "softDelete" -> keys.map { model.delete(it) }
                else -> listOf(model.get(keys.first())) + edits + model.get(keys.last()) +
                    model.delete(*keys.toTypedArray(), hardDelete = true)
            }
            val request = TransactionRequest(Uuid.random().toString(), members, commit = true, initialStateChecks = kind != "mixed")
            val result: TransactionResponse
            val commit = measureTime { result = store.executeTransaction(request) }
            check(result.status == TransactionStatus.Committed) { result.toString() }
            val replay: TransactionResponse
            val retry = measureTime { replay = store.executeTransaction(request) }
            check(replay == result)
            if (round >= 5) {
                commits.add(commit.inWholeMicroseconds)
                retries.add(retry.inWholeMicroseconds)
            }
        }
        val after = store.receiptStorageStatistics()
        if (before != null) check(requireNotNull(after).receiptCount == before.receiptCount + 12)
        val bytes = if (before != null && after != null) (after.totalBytes - before.totalBytes) / 12 else null
        println("MUTATION_RECEIPT kind=$kind rows=64 bytes=$bytes commitUs=${commits.sorted()[3]} retryUs=${retries.sorted()[3]} " +
            "commitsUs=$commits retriesUs=$retries")
    }
}
