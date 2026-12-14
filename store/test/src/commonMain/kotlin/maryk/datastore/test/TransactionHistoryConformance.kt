package maryk.datastore.test

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import maryk.datastore.shared.TransactionException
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

/** All 6! / 2^3 orders in which each of the three actors starts before it commits. */
suspend fun assertAllTransactionHistories(first: IsDataStore, second: IsDataStore) {
    var schedules = listOf(emptyList<Int>())
    repeat(6) {
        schedules = schedules.flatMap { prefix ->
            (1..3).mapNotNull { actor ->
                when {
                    -actor in prefix -> null
                    actor in prefix -> prefix + (-actor)
                    else -> prefix + actor
                }
            }
        }
    }
    assertEquals(90, schedules.size)
    assertEquals(90, schedules.toSet().size)
    for (schedule in schedules) checkTransactionHistory(first, second, schedule)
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
                    val person = Person.add(keys.getValue(step) to people.getValue(step))
                    val marker = SimpleMarykModel.add(markerKeys.getValue(step) to markers.getValue(step))
                    when (step) {
                        1 -> { tx.execute(person); tx.execute(marker) }
                        2 -> tx.executeBatch(listOf(person, marker))
                        3 -> { tx.stage(person); tx.stage(marker) }
                    }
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
                // This fixture has one writer. Only contenders that saw the empty
                // predicate before that write can or should lose their revision.
                val stale = attempt.read.isEmpty() && visible.isNotEmpty()
                assertEquals(if (stale) TransactionStatus.Aborted else TransactionStatus.Committed, status,
                    "$context step=$step revision outcome")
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

private data class Publication(val people: List<Int>, val markers: List<Int>)

/** Readers of a cross-model commit can see either complete state or a conflict. */
suspend fun assertParallelTransactionPublication(first: IsDataStore, second: IsDataStore, observer: IsDataStore) {
    val group = "parallel-publication-${Random.nextLong()}"
    val people = (1..2).associateWith { actor ->
        Person.create {
            firstName with actor.toString()
            surname with group
        }
    }
    val markers = (1..2).associateWith { actor -> SimpleMarykModel.create { value with "haha-$group-$actor" } }
    val personKeys = people.mapValues { (_, values) -> Person.key(values) }
    val markerKeys = markers.mapValues { (_, values) -> SimpleMarykModel.key(values) }
    val getPeople = Person.get(*personKeys.values.toTypedArray())
    val getMarkers = SimpleMarykModel.get(*markerKeys.values.toTypedArray())
    val releaseCommits = CompletableDeferred<Unit>()

    suspend fun stage(store: IsDataStore, actor: Int, ready: CompletableDeferred<Unit>): Transaction {
        val gated = object : IsDataStore by store, TransactionalDataStore {
            override val transactionCapabilities get() = store.transactionCapabilities

            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                if (request.commit) {
                    ready.complete(Unit)
                    releaseCommits.await()
                }
                return store.executeTransaction(request)
            }
        }
        val tx = gated.beginTransaction()
        assertTrue(tx.execute(getPeople).response.values.isEmpty())
        assertTrue(tx.execute(getMarkers).response.values.isEmpty())
        tx.execute(Person.add(personKeys.getValue(actor) to people.getValue(actor)))
        tx.execute(SimpleMarykModel.add(markerKeys.getValue(actor) to markers.getValue(actor)))
        return tx
    }

    suspend fun readPeople(tx: Transaction) = tx.execute(getPeople).response.values.map { row ->
        personKeys.entries.single { it.value == row.key }.key
    }

    suspend fun finishRead(tx: Transaction, peopleSeen: suspend () -> List<Int>): Publication? {
        return try {
            val people = peopleSeen()
            val markers = tx.execute(getMarkers).response.values.map { row ->
                markerKeys.entries.single { it.value == row.key }.key
            }
            val commit = tx.commit()
            if (commit.status == TransactionStatus.Committed) Publication(people, markers) else {
                assertEquals(TransactionStatus.Aborted, commit.status)
                assertEquals(AtomicFailureCode.Conflict, commit.failure?.code)
                null
            }
        } catch (failure: TransactionException) {
            assertEquals(AtomicFailureCode.Conflict, failure.response.failure?.code)
            null
        }
    }

    val before = Publication(emptyList(), emptyList())
    try {
        val spanningRead = observer.beginTransaction(readOnly = true)
        val peopleBefore = readPeople(spanningRead)
        assertEquals(before.people, peopleBefore)

        val leftReady = CompletableDeferred<Unit>()
        val rightReady = CompletableDeferred<Unit>()
        val left = stage(first, 1, leftReady)
        val right = stage(second, 2, rightReady)
        val outcomes = coroutineScope {
            val leftCommit = async { left.commit() }
            val rightCommit = async { right.commit() }
            val concurrentRead = async {
                releaseCommits.await()
                val tx = observer.beginTransaction(readOnly = true)
                finishRead(tx) { readPeople(tx) }
            }
            leftReady.await()
            rightReady.await()
            releaseCommits.complete(Unit)

            val commits = listOf(leftCommit.await(), rightCommit.await())
            assertEquals(1, commits.count { it.status == TransactionStatus.Committed })
            val rejected = commits.single { it.status != TransactionStatus.Committed }
            assertEquals(TransactionStatus.Aborted, rejected.status)
            assertEquals(AtomicFailureCode.Conflict, rejected.failure?.code)
            val winner = commits.indexOfFirst { it.status == TransactionStatus.Committed } + 1
            Publication(listOf(winner), listOf(winner)) to concurrentRead.await()
        }
        val (after, during) = outcomes
        assertTrue(during == null || during == before || during == after, "Concurrent reader saw $during")

        val spanning = finishRead(spanningRead) { peopleBefore }
        assertTrue(spanning == null || spanning == before, "Reader spanning publication saw $spanning")
        val fresh = observer.beginTransaction(readOnly = true)
        assertEquals(after, finishRead(fresh) { readPeople(fresh) })
    } finally {
        first.execute(Person.delete(*personKeys.values.toTypedArray(), hardDelete = true))
        first.execute(SimpleMarykModel.delete(*markerKeys.values.toTypedArray(), hardDelete = true))
    }
}
