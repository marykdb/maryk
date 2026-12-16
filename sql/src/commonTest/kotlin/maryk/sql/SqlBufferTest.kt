package maryk.sql

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlBufferTest {
    @Test fun orderedSetResultsReuseTheSpaceOfTheMultiplicityIndex() = sqlTest { withRows { sql ->
        for (operator in listOf("INTERSECT ALL", "EXCEPT ALL")) {
            val right = if (operator == "INTERSECT ALL") "id" else "id + 100"
            val statement = "SELECT id FROM SqlTestModel $operator SELECT $right FROM SqlTestModel"
            val run = sql.prepare(statement).execute()
            val expected = run.rows.toList().map { it.values }
            assertEquals(96, expected.size)
            val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(
                maxBufferedBytes = run.awaitCompletion().peakBufferedBytes,
            ))
            assertEquals(expected.reversed(), bounded.query("$statement ORDER BY 1 DESC").rows.map { it.values })
        }
    } }

    @Test fun projectedPayloadIsSharedWithOrderingAndDistinctKeys() = sqlTest { withRows { sql ->
        val text = "x".repeat(1024)
        val source = "(VALUES ('$text'), ('$text')) d"
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = 2304))
        for (query in listOf(
            "SELECT column1 FROM $source ORDER BY 1 LIMIT 1",
            "SELECT DISTINCT column1 FROM $source",
            "SELECT DISTINCT column1 AS k FROM $source ORDER BY k",
            "SELECT DISTINCT column1, 1 FROM $source ORDER BY 1, 2",
            "SELECT column1 FROM $source UNION SELECT '$text' ORDER BY 1",
        )) {
            assertEquals(SqlValue.Text(text), bounded.query(query).rows.single()[0], query)
        }
        assertFailsWith<SqlLimitException> {
            bounded.query("SELECT column1 FROM $source ORDER BY column1 || 'extra' LIMIT 1")
        }
    } }

    @Test fun finishedGroupsGiveTheirSpaceToTheOutput() = sqlTest { withRows { sql ->
        for (aggregate in listOf("COUNT(*)", "COUNT(DISTINCT category)", "MAX(id)", "CASE WHEN COUNT(*) > 0 THEN MAX(id) END")) {
            val source = "SELECT id, $aggregate FROM SqlTestModel GROUP BY id"
            val groups = sql.prepare("$source HAVING id < 0").execute()
            assertTrue(groups.rows.toList().isEmpty())
            val peak = groups.awaitCompletion().peakBufferedBytes
            val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = peak + 256))
            for (suffix in listOf("", " ORDER BY id DESC")) {
                val query = source + suffix
                assertEquals(sql.query(query).rows.map { it.values }, bounded.query(query).rows.map { it.values })
            }
        }
    } }

    @Test fun projectedWindowsGiveTheirSpaceToTheOutput() = sqlTest { withRows { sql ->
        for (functions in listOf("ROW_NUMBER() OVER (ORDER BY id)", "LAG(category) OVER (ORDER BY id), LEAD(id) OVER (ORDER BY id)")) {
            val source = "SELECT id, $functions FROM SqlTestModel"
            val execution = sql.prepare(source).execute()
            val rows = execution.rows.toList().map { it.values }
            val peak = execution.awaitCompletion().peakBufferedBytes
            val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = peak))
            assertEquals(rows, bounded.query(source).rows.map { it.values })
            assertEquals(rows.reversed(), bounded.query("$source ORDER BY id DESC").rows.map { it.values })
        }
    } }

    @Test fun computedGroupingKeysCountTowardsTheBudget() = sqlTest { withRows { sql ->
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = 4096))
        for (prefix in listOf("", "category, ")) {
            val query = "SELECT COUNT(*) FROM SqlTestModel GROUP BY ${prefix}category || '${"x".repeat(1024)}'"
            assertEquals(4, sql.query(query).rows.size)
            assertFailsWith<SqlLimitException> { bounded.query(query) }
        }
    } }

    @Test fun distinctSetOperationsFitTheOriginalBudgetWithAFewRightKeys() = sqlTest { withRows { sql ->
        // INTERSECT previously needed 96 left rows, one right row, one right key and one result key.
        val limit = 99L * listOf(SqlValue.UInt64(1uL)).rowBytes()
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = limit))
        for (operator in listOf("INTERSECT", "EXCEPT")) {
            val query = "SELECT id FROM SqlTestModel $operator SELECT id FROM SqlTestModel WHERE id = 96"
            val execution = bounded.prepare(query).execute()
            val expected = if (operator == "INTERSECT") 96..96 else 1..95
            assertEquals(expected.map { SqlValue.UInt64(it.toULong()) }, execution.rows.toList().map { it[0] })
            assertEquals(96L * listOf(SqlValue.UInt64(1uL)).rowBytes(), execution.awaitCompletion().peakBufferedBytes)
            assertEquals(expected.map { SqlValue.UInt64(it.toULong()) }, bounded.query(query).rows.map { it[0] })
        }
        val source = "VALUES ('Aa', 1), ('BB', 1), ('Aa', 1)"
        for ((operator, result) in listOf("INTERSECT" to "BB", "EXCEPT" to "Aa")) {
            val rows = bounded.query("$source $operator VALUES ('BB', 1.00)").rows
            assertEquals(SqlValue.Text(result), rows.single()[0])
        }
    } }

    @Test fun membershipWithUniqueValuesStillFitsTheOriginalRowBudget() = sqlTest { withRows { sql ->
        val limit = 96 * listOf(SqlValue.UInt64(1uL)).rowBytes() + listOf(SqlValue.Bool(true)).rowBytes()
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = limit))
        for (predicate in listOf("96 IN", "97 NOT IN")) {
            val query = "SELECT $predicate (SELECT id FROM SqlTestModel)"
            assertEquals(SqlValue.Bool(true), bounded.query(query).rows.single()[0])
        }
    } }

    @Test fun existsFetchesOnlyTheFirstQualifyingPrefix() = sqlTest { withRows { sql ->
        for (offset in listOf(0, 3, 7)) {
            val execution = sql.prepare("SELECT EXISTS (SELECT id FROM SqlTestModel OFFSET $offset)").execute()
            assertEquals(SqlValue.Bool(true), execution.rows.toList().single()[0])
            assertEquals(offset + 1L, execution.awaitCompletion().fetchedRows)
        }
    } }

    @Test fun multiRowScalarValidatesTheWholeInputWithBoundedSpace() = sqlTest { withRows { sql ->
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = 512))
        val error = assertFailsWith<SqlException> { bounded.query("SELECT (SELECT id FROM SqlTestModel)") }
        assertEquals(SqlErrorCode.TYPE, error.code)
        assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
            bounded.query("SELECT (VALUES (1), (2), (3), (4), (5), (1 / 0))")
        }.code)
    } }

    @Test fun allOperatorsKeepTheSmallerIndexAndPreserveEarlyMatches() = sqlTest { withRows { sql ->
        for (op in listOf("INTERSECT ALL", "EXCEPT ALL")) {
            val wideLeft = "SELECT id FROM SqlTestModel $op SELECT id FROM SqlTestModel WHERE id = 1"
            val execution = sql.prepare(wideLeft).execute()
            val rows = execution.rows.toList()
            assertEquals(if (op == "INTERSECT ALL") 1 else 95, rows.size)
            val rowBytes = listOf(SqlValue.UInt64(1uL)).rowBytes()
            assertEquals(97L * rowBytes, execution.awaitCompletion().peakBufferedBytes)

            val mixed = "VALUES (2), (1), (2) $op VALUES (2), (9), (8), (1), (7)"
            val expected = if (op == "INTERSECT ALL") listOf(2L, 1L) else listOf(2L)
            assertEquals(expected.map { SqlValue.Int64(it) }, sql.query(mixed).rows.map { it[0] })
            assertFailsWith<SqlException> { sql.query("$mixed, (1 / 0)") }
        }
    } }

    @Test fun streamingLimitsFetchOnlyTheRequestedPrefix() = sqlTest { withRows { sql ->
        for (offset in listOf(0, 3, 7, 15)) {
            val execution = sql.prepare("SELECT id FROM SqlTestModel LIMIT 1 OFFSET $offset").execute()
            assertEquals(SqlValue.UInt64(offset.toULong() + 1uL), execution.rows.toList().single()[0])
            assertEquals(offset + 1L, execution.awaitCompletion().fetchedRows)
        }
    } }

    private suspend fun withRows(block: suspend (MarykSql) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 7))
            val rows = (1..96).joinToString { "($it, 'g${it % 4}')" }
            sql.execute("INSERT INTO SqlTestModel (id, category) VALUES $rows")
            block(sql)
        } finally { store.close() }
    }

    @Test fun optionalBuffersYieldTogetherAndScopesCannotReleaseEachOthersBytes() {
        val budget = SqlBudget(SqlOptions(maxBufferedBytes = 100))
        val first = SqlMemory(budget)
        val second = SqlMemory(budget)
        var discarded = 0
        val index = budget.buffers.Optional { discarded++ }
        val cache = budget.buffers.Optional { discarded++ }
        first.retain(20)
        assertTrue(index.tryRetain(30))
        assertTrue(cache.tryRetain(50))
        assertFalse(cache.tryRetain(1))
        assertEquals(100L, budget.peakBytes)
        second.retain(1)
        assertEquals(2, discarded)
        assertFailsWith<IllegalStateException> { second.release(2) }
        assertEquals(21L, budget.retainedBytes)
        assertFailsWith<SqlLimitException> { first.retain(80) }
        first.close()
        first.close()
        assertEquals(1L, budget.retainedBytes)
        second.close()
        assertTrue(cache.tryRetain(100))
        budget.buffers.discardOptional()
        assertEquals(3, discarded)
        assertEquals(0L, budget.retainedBytes)
    }

    @Test fun boundedOperatorsGrowWithKeysOrPrefixInsteadOfInputLength() = sqlTest { withRows { sql ->
        val source = "FROM SqlTestModel WHERE id <= ?"
        for (statement in listOf(
            "SELECT DISTINCT category $source",
            "SELECT 'g0' IN (SELECT category $source)",
            "SELECT 'missing' NOT IN (SELECT category $source)",
            "SELECT DISTINCT category FROM (SELECT category $source) d",
            "SELECT COUNT(*) FROM (SELECT id $source) d",
            "SELECT category $source UNION SELECT category $source",
            "SELECT category $source INTERSECT SELECT category $source",
            "SELECT category $source EXCEPT SELECT category $source",
            "SELECT id FROM SqlTestModel WHERE id = 1 INTERSECT ALL SELECT id $source",
            "SELECT id FROM SqlTestModel WHERE id = 1 EXCEPT ALL SELECT id $source",
            "SELECT category, COUNT(*) $source GROUP BY category",
            "SELECT COUNT(DISTINCT category) $source",
            "SELECT id $source ORDER BY id DESC LIMIT 3 OFFSET 2",
            "SELECT DISTINCT id $source ORDER BY id DESC LIMIT 3 OFFSET 2",
            "SELECT DISTINCT id $source LIMIT 3 OFFSET 2",
            "SELECT id $source UNION SELECT id $source ORDER BY 1 DESC LIMIT 3 OFFSET 2",
        )) {
            val plan = sql.prepare(statement)
            suspend fun peak(n: ULong): Long {
                val execution = plan.execute(List(statement.count { it == '?' }) { SqlValue.UInt64(n) })
                val _ = execution.rows.toList()
                val summary = execution.awaitCompletion()
                assertTrue(summary.fetchedRows >= n.toLong(), statement)
                return summary.peakBufferedBytes
            }
            assertEquals(peak(12uL), peak(96uL), statement)
        }
    } }

    @Test fun aSortedResultCanBeCollectedWithinItsExecutionPeak() = sqlTest { withRows { sql ->
        val statement = "SELECT id, category FROM SqlTestModel ORDER BY category, id DESC"
        val execution = sql.prepare(statement).execute()
        val expected = execution.rows.toList().map { it.values }
        val peak = execution.awaitCompletion().peakBufferedBytes
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = peak))
        assertEquals(expected, bounded.query(statement).rows.map { it.values })
        val tooSmall = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = peak - 1))
        assertFailsWith<SqlLimitException> { tooSmall.query(statement) }
    } }

    @Test fun joinIndexCanBeEvictedWhileEnumeratingMatches() = sqlTest { withRows { sql ->
        val statement = "SELECT a.id, b.id FROM SqlTestModel a LEFT JOIN SqlTestModel b " +
            "ON a.category = b.category WHERE a.id = 1"
        val expected = (1..96 step 4).map { SqlValue.UInt64(it.toULong()) }
        // The build side fits with its index. Collecting the first bucket takes
        // enough space to evict the index before the last match is visited.
        val execution = sql.prepare(statement).execute()
        val rows = execution.rows.toList()
        assertEquals(expected, rows.map { it[1] })
        val limit = execution.awaitCompletion().peakBufferedBytes + rows.dropLast(3).sumOf { it.values.rowBytes() }
        val bounded = MarykSql.create(sql.dataStore, options = sql.options.copy(maxBufferedBytes = limit))
        assertEquals(expected, bounded.query(statement).rows.map { it[1] })
    } }

    @Test fun aParentLimitDoesNotHideAnErrorInAnInlineTable() = sqlTest { withRows { sql ->
        val error = assertFailsWith<SqlException> {
            sql.query("SELECT column1 FROM (VALUES (1), (2), (1 / 0)) v LIMIT 1")
        }
        assertEquals(SqlErrorCode.ARITHMETIC, error.code)
    } }

    @Test fun correlatedSetOperationsReadIndependentOperandsOnlyOnce() = sqlTest { withRows { sql ->
        val source = "SELECT id FROM SqlTestModel WHERE id = 1"
        for (operator in listOf("UNION", "INTERSECT", "EXCEPT", "INTERSECT ALL", "EXCEPT ALL")) {
            for (inner in listOf("$source $operator SELECT v.column1", "SELECT v.column1 $operator $source")) {
                val execution = sql.prepare("SELECT EXISTS ($inner) FROM (VALUES (1), (2), (3)) v").execute()
                val expected = when (operator) {
                    "UNION" -> listOf(true, true, true)
                    "INTERSECT", "INTERSECT ALL" -> listOf(true, false, false)
                    else -> listOf(false, true, true)
                }
                assertEquals(expected.map(SqlValue::Bool), execution.rows.toList().map { it[0] }, inner)
                assertEquals(1, execution.awaitCompletion().storeRequests, inner)
            }
        }
    } }

    @Test fun temporaryMemoryReturnsToTheCallerAfterSuccessFailureAndCancellation() = sqlTest { withRows { sql ->
        val statements = listOf(
            "SELECT * FROM (SELECT id FROM SqlTestModel) v ORDER BY id DESC",
            "WITH v AS (SELECT id FROM SqlTestModel) SELECT id FROM v",
            "SELECT DISTINCT id FROM SqlTestModel ORDER BY id LIMIT 10",
            "SELECT category, SUM(id) FROM SqlTestModel GROUP BY category",
            "SELECT MIN(id) OVER (ORDER BY id ROWS 3 PRECEDING) FROM SqlTestModel",
            "SELECT a.id FROM SqlTestModel a JOIN SqlTestModel b ON a.id = b.id",
            "SELECT id FROM SqlTestModel INTERSECT ALL SELECT id FROM SqlTestModel",
        )
        for (statement in statements) {
            val plan = sql.prepare(statement).plan
            for (mode in listOf("complete", "cancel", "limit")) {
                val budget = SqlBudget(sql.options.copy(maxBufferedBytes = if (mode == "limit") 300 else 100_000))
                budget.buffers.retain(17)
                val runtime = SqlRuntime(sql, emptyList(), SqlReadOptions(), budget)
                when (mode) {
                    "complete" -> runtime.execute(plan) {}
                    "cancel" -> assertFailsWith<CancellationException> { runtime.execute(plan) { throw CancellationException() } }
                    else -> assertFailsWith<SqlLimitException> { runtime.execute(plan) {} }
                }
                assertEquals(17L, budget.retainedBytes, "$mode $statement")
            }
        }
    } }
}
