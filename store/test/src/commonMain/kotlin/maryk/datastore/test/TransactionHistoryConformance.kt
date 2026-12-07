package maryk.datastore.test

import maryk.core.models.key
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.transactionCapabilities
import maryk.test.models.Person
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private data class Observation(val actor: Int, val start: Int, val read: List<Int>, val end: Int, val wrote: Boolean)

private fun acceptsHistory(committed: List<Observation>, finalRows: List<Int>): Boolean {
    fun replay(remaining: List<Observation>, rows: List<Int>): Boolean {
        if (remaining.isEmpty()) return rows == finalRows
        return remaining.any { candidate ->
            remaining.none { it.end < candidate.start } &&
                candidate.read == rows &&
                replay(remaining - candidate, if (candidate.wrote) rows + candidate.actor else rows)
        }
    }
    return replay(committed, emptyList())
}

/** Positive steps open and stage an attempt. Negative steps submit its commit. */
suspend fun assertTransactionHistories(first: IsDataStore, second: IsDataStore, seedCount: Int = 0) {
    val fixed = listOf(
        listOf(1, 2, -1, -2, 3, -3),
        listOf(1, 2, -2, 3, -1, -3),
        listOf(3, -3, 2, -2, 1, -1),
    )
    for (schedule in fixed) checkTransactionHistory(first, second, schedule)
    repeat(seedCount) { seed ->
        val random = Random(seed)
        val ready = mutableListOf(1, 2, 3)
        val schedule = buildList {
            while (ready.isNotEmpty()) {
                val step = ready.removeAt(random.nextInt(ready.size))
                add(step)
                if (step > 0) ready += -step
            }
        }
        checkTransactionHistory(first, second, schedule, seed)
    }
}

private data class Attempt(val start: Int, val read: List<Int>, val transaction: Transaction)

private suspend fun checkTransactionHistory(
    first: IsDataStore,
    second: IsDataStore,
    schedule: List<Int>,
    seed: Int? = null,
) {
    val context = "seed=$seed schedule=$schedule"
    val group = "transaction-history-${Random.nextLong()}"
    val surname = Person.surname.ref()
    val firstName = Person.firstName.ref()
    val query = Person.scan(
        where = Equals(surname with group),
        order = Orders(surname.ascending(), firstName.ascending()),
    )
    val people = (1..3).associateWith { actor -> Person.create { Person.surname with group; Person.firstName with actor.toString() } }
    val keys = people.mapValues { (_, values) -> Person.key(values) }
    val markers = (1..3).associateWith { actor -> SimpleMarykModel.create { value with "haha-$group-$actor" } }
    val markerKeys = markers.mapValues { (_, values) -> SimpleMarykModel.key(values) }
    val attempts = mutableMapOf<Int, Attempt>()
    val committed = mutableListOf<Observation>()
    val visible = mutableListOf<Int>()
    var dropped: Pair<Transaction, TransactionResponse>? = null
    var submitting: Attempt? = null

    fun client(store: IsDataStore) = object : IsDataStore by store, TransactionalDataStore {
        override val transactionCapabilities get() = store.transactionCapabilities

        override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
            val response = store.executeTransaction(request)
            val attempt = submitting
            if (request.commit && response.status == TransactionStatus.Committed &&
                attempt != null && attempt.read.isEmpty() && dropped == null
            ) {
                dropped = attempt.transaction to response
                error("Lost acknowledgement after commit")
            }
            return response
        }
    }

    val clients = listOf(client(first), client(second))
    try {
        for ((ordinal, step) in schedule.withIndex()) {
            if (step > 0) {
                val tx = clients[(step - 1) % clients.size].beginTransaction()
                val read = tx.execute(query).response.values.map { it.values[firstName]!!.toInt() }
                assertEquals(visible, read, "$context step=$step predicate snapshot")
                if (read.isEmpty()) {
                    tx.execute(Person.add(keys.getValue(step) to people.getValue(step)))
                    tx.execute(SimpleMarykModel.add(markerKeys.getValue(step) to markers.getValue(step)))
                    assertEquals(listOf(step), tx.execute(query).response.values.map { it.values[firstName]!!.toInt() }, context)
                }
                attempts[step] = Attempt(ordinal, read, tx)
            } else {
                val actor = -step
                val attempt = attempts.getValue(actor)
                submitting = attempt
                val response = attempt.transaction.commit()
                submitting = null
                val status = if (response.status == TransactionStatus.OutcomeUnknown) {
                    val (lost, original) = assertNotNull(dropped, context)
                    assertEquals(attempt.transaction, lost, context)
                    original.status
                } else response.status
                when (status) {
                    TransactionStatus.Committed -> {
                        val wrote = attempt.read.isEmpty()
                        committed += Observation(actor, attempt.start, attempt.read, ordinal, wrote)
                        if (wrote) visible += actor
                    }
                    TransactionStatus.Aborted -> assertEquals(AtomicFailureCode.Conflict, response.failure?.code, context)
                    else -> error("$context unexpected commit status $status")
                }
                val observed = second.execute(query).values.map { it.values[firstName]!!.toInt() }
                assertEquals(visible.sorted(), observed, "$context step=$step published index")
                val publishedMarkers = second.execute(SimpleMarykModel.get(*markerKeys.values.toTypedArray())).values.map { it.key }.toSet()
                assertEquals(visible.map { markerKeys.getValue(it) }.toSet(), publishedMarkers, "$context step=$step published markers")
            }
        }

        val (lost, receipt) = assertNotNull(dropped, "$context expected a committed writer")
        assertEquals(receipt, lost.resolveCommit(), "$context resolved receipt")
        val rows = second.execute(query).values.map { it.values[firstName]!!.toInt() }
        val pointRows = first.execute(Person.get(*keys.values.toTypedArray())).values.map { it.values[firstName]!!.toInt() }.sorted()
        assertEquals(rows, pointRows, "$context after commit recovery")
        assertEquals(visible.map { markerKeys.getValue(it) }.toSet(),
            second.execute(SimpleMarykModel.get(*markerKeys.values.toTypedArray())).values.map { it.key }.toSet(),
            "$context receipt resolution must not republish rolled back writes")
        assertTrue(acceptsHistory(committed, rows), "$context has no legal serial order: $committed, rows=$rows")
    } finally {
        first.execute(Person.delete(*keys.values.toTypedArray(), hardDelete = true))
        first.execute(SimpleMarykModel.delete(*markerKeys.values.toTypedArray(), hardDelete = true))
    }
}
