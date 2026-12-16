package maryk.sql

import kotlinx.coroutines.runBlocking
import maryk.datastore.memory.InMemoryDataStore
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Generate reproducible data and compare the engine to an independent, unbounded list implementation. */
class SqlBufferCombinationsTest {
    @Test fun composedQueriesPreserveRowsAndReleaseTheirBuffers() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val seeds = System.getenv("MARYK_SQL_BUFFER_SEEDS")?.toInt() ?: 6
            require(seeds > 0)
            repeat(seeds) { seed ->
                val random = Random(seed)
                // Include collisions, empty strings, unequal row sizes and duplicate nulls.
                val pool = listOf(null, "Aa", "BB", "", "x".repeat(random.nextInt(2, 128))) +
                    List(random.nextInt(1, 25)) { "v$it" }
                fun input(size: Int) = List(size) { pool.random(random) } + "end"
                val left = input(random.nextInt(1, 40))
                val right = input(random.nextInt(1, 40))
                val scalar = maxOf(48L, (left + right).maxOf { valueBytes(it?.let(SqlValue::Text) ?: SqlValue.Null) })
                val limit = random.nextInt(1, 10)
                val offset = random.nextInt(0, 8)
                for (op in listOf("UNION", "INTERSECT", "EXCEPT")) for (all in listOf(false, true)) {
                    val expression = "${left.asValues()} $op ${if (all) "ALL " else ""}${right.asValues()}"
                    val expected = combine(left, right, op, all)
                    val projection = "SELECT column1 FROM ($expression) x"
                    sql.checkRows(seed, scalar, projection, expected)
                    val ascending = random.nextBoolean()
                    val direction = if (ascending) "ASC" else "DESC"
                    val order = nullsLast(if (ascending) naturalOrder<String>() else reverseOrder())
                    val ranked = expected.sortedWith(order)
                    val tail = "ORDER BY 1 $direction NULLS LAST LIMIT $limit OFFSET $offset"
                    sql.checkRows(seed, scalar, "$expression $tail", ranked.drop(offset).take(limit))
                    sql.checkRows(seed, scalar, "$projection $tail", ranked.drop(offset).take(limit))
                    sql.checkRows(seed, scalar, "SELECT DISTINCT column1 FROM ($expression) x $tail",
                        ranked.distinct().drop(offset).take(limit))
                }
                val a = "(${left.asValues()}) a"
                val b = "(${right.asValues()}) b"
                val order = nullsLast(naturalOrder<String>())
                val suffix = "ORDER BY 1 ASC NULLS LAST LIMIT $limit OFFSET $offset"
                fun page(rows: List<String?>) = rows.sortedWith(order).drop(offset).take(limit)
                val groups = left.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList()
                sql.checkRows(seed, scalar, "SELECT column1 FROM $a GROUP BY column1 HAVING COUNT(*) > 1 $suffix", page(groups))
                for (outer in listOf(false, true)) {
                    val kind = if (outer) "LEFT" else "INNER"
                    val join = "$a $kind JOIN $b ON a.column1 = b.column1"
                    val matches = left.flatMap { value ->
                        val n = right.count { it != null && it == value }
                        List(if (outer) maxOf(1, n) else n) { value }
                    }
                    sql.checkRows(seed, scalar, "SELECT a.column1 FROM $join", matches)
                    sql.checkRows(seed, scalar, "SELECT DISTINCT a.column1 FROM $join $suffix", page(matches.distinct()))
                }
                for (negative in listOf(false, true)) {
                    val op = if (negative) "NOT IN" else "IN"
                    val matches = left.filter { it != null && if (negative) null !in right && it !in right else it in right }
                    sql.checkRows(seed, scalar, "SELECT column1 FROM $a WHERE column1 $op (SELECT column1 FROM $b) $suffix",
                        page(matches))
                }
                val sorted = left.sortedWith(order)
                sql.checkRows(seed, scalar, "SELECT LAG(column1) OVER (ORDER BY column1 NULLS LAST) FROM $a " +
                    "ORDER BY column1 NULLS LAST LIMIT $limit OFFSET $offset",
                    (listOf(null) + sorted.dropLast(1)).drop(offset).take(limit))
            }
        } finally { store.close() }
    }

    private fun List<String?>.asValues() = joinToString(prefix = "VALUES ") { value ->
        if (value == null) "(NULL)" else "('$value')"
    }

    private fun combine(left: List<String?>, right: List<String?>, op: String, all: Boolean): List<String?> {
        if (op == "UNION") return if (all) left + right else (left + right).distinct()
        val remaining = right.toMutableList()
        return (if (all) left else left.distinct()).filter { (op == "INTERSECT") == remaining.remove(it) }
    }

    private suspend fun MarykSql.checkRows(seed: Int, scalar: Long, query: String, expected: List<String?>) {
        val plan = prepare(query).plan
        val message = "seed=$seed $query"
        suspend fun run(limit: Long, mustFit: Boolean, collect: Boolean = false): Long {
            val bounded = MarykSql.create(dataStore, catalog, options.copy(maxBufferedBytes = limit))
            val budget = SqlBudget(bounded.options)
            val result = SqlMemory(budget)
            val rows = mutableListOf<SqlValue>()
            try {
                SqlRuntime(bounded, emptyList(), SqlReadOptions(), budget).execute(plan) {
                    if (collect) result.retain(it.rowBytes())
                    rows += it.single()
                }
                assertEquals(expected.map { it?.let(SqlValue::Text) ?: SqlValue.Null }, rows, message)
            } catch (error: SqlLimitException) {
                if (mustFit || error.limit !in listOf("bufferedBytes", "scalarBytes")) throw AssertionError(message, error)
            } finally {
                result.close()
                budget.buffers.discardOptional()
                assertEquals(0L, budget.retainedBytes, message)
                assertTrue(budget.peakBytes <= limit, message)
            }
            return budget.peakBytes
        }
        // A streamed scalar can be larger than all retained buffers combined.
        val peak = maxOf(scalar, run(options.maxBufferedBytes, true))
        run(peak, true)
        run(peak - 1, false)
        val resultBytes = expected.sumOf { listOf(it?.let(SqlValue::Text) ?: SqlValue.Null).rowBytes() }
        run(peak + resultBytes, true, collect = true)
    }
}
