package maryk.sql

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import maryk.core.properties.types.Decimal
import maryk.core.query.requests.add
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqlQueryTest {
    @Test
    fun wideCountWindowsDoNotRevisitEveryRowInEachFrame() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val source = (1..512).joinToString { "($it)" }
            val execution = sql.prepare(
                "SELECT column1, COUNT(*) OVER (ORDER BY column1 ROWS BETWEEN 255 PRECEDING AND 255 FOLLOWING), " +
                    "COUNT(*) OVER (ORDER BY column1 RANGE BETWEEN CURRENT ROW AND 300 FOLLOWING) " +
                    "FROM (VALUES $source) t ORDER BY column1"
            ).execute()
            val rows = execution.rows.toList()
            assertEquals(512, rows.size)
            for ((i, row) in rows.withIndex()) {
                assertEquals(SqlValue.Int64(i + 1L), row[0])
                assertEquals(SqlValue.Int64(1L + minOf(255, i) + minOf(255, rows.lastIndex - i)), row[1])
                assertEquals(SqlValue.Int64(minOf(301L, rows.size.toLong() - i)), row[2])
            }
            val steps = execution.awaitCompletion().expressionSteps
            assertTrue(steps < 50_000, "Used $steps steps for two wide COUNT(*) windows")
        } finally { store.close() }
    }

    @Test
    fun floatingCastsToIntegerPreserveTheStoredBinaryNumber() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val value = SqlValue.Float64(1e18 + 256.0)
            val result = sql.query("SELECT CAST(? AS BIGINT), CAST(? AS UINT64)", listOf(value, value))
            assertEquals(
                listOf(SqlValue.Int64(1_000_000_000_000_000_256L), SqlValue.UInt64(1_000_000_000_000_000_256uL)),
                result.rows.single().values
            )
        } finally { store.close() }
    }

    @Test
    fun floatingLongMinimumIsWithinTheSignedIntegerRange() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val result = sql.query("SELECT CAST(? AS BIGINT)", listOf(SqlValue.Float64(Long.MIN_VALUE.toDouble())))
            assertEquals(SqlValue.Int64(Long.MIN_VALUE), result.rows.single()[0])
        } finally { store.close() }
    }

    @Test
    fun finiteWindowOffsetCanExtendBeyondTheLargestValue() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val result = sql.query(
                "SELECT COUNT(*) OVER (ORDER BY column1 NULLS LAST RANGE BETWEEN CURRENT ROW AND 1.7976931348623157e308 FOLLOWING) " +
                    "FROM (VALUES (1e308), (1.7e308), (NULL)) t ORDER BY column1 NULLS LAST"
            )
            assertEquals(listOf(2L, 1L, 1L).map { SqlValue.Int64(it) }, result.rows.map { it[0] })
        } finally { store.close() }
    }

    @Test
    fun floatingAverageCanFitWhenTheSumDoesNot() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            for (count in listOf(2, 5)) {
                val values = List(count) { "(${Double.MAX_VALUE})" }.joinToString()
                val result = sql.query("SELECT AVG(column1) FROM (VALUES $values) t")
                assertEquals(SqlValue.Float64(Double.MAX_VALUE), result.rows.single()[0])
            }
        } finally { store.close() }
    }

    @Test
    fun floatingSumCanRecoverFromIntermediateOverflow() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val max = SqlValue.Float64(Double.MAX_VALUE)
            val result = sql.query(
                "SELECT SUM(column1) FROM (VALUES (1.7976931348623157e308), (1.7976931348623157e308), (-1.7976931348623157e308)) t"
            )
            assertEquals(max, result.rows.single()[0])
        } finally { store.close() }
    }

    @Test
    fun aFloatingWindowSumKeepsSmallValuesAfterCancellation() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val result = sql.query(
                "SELECT SUM(column1) OVER () FROM (VALUES (1e16), (1e0), (-1e16)) t"
            )
            assertEquals(List(3) { SqlValue.Float64(1.0) }, result.rows.map { it[0] })
        } finally { store.close() }
    }

    @Test
    fun expressionsAndNullSemanticsWithoutStoreReads() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val result = sql.query("SELECT ? + 2 AS n, NULL = NULL AS unknown, FALSE AND NULL AS f, CASE WHEN ? IS NULL THEN 'yes' ELSE 'no' END AS answer", listOf(SqlValue.Int64(3), SqlValue.Null))
            assertEquals(listOf("n", "unknown", "f", "answer"), result.columns.map { it.name })
            assertEquals(listOf(SqlValue.Exact(Decimal.parse("5")), SqlValue.Null, SqlValue.Bool(false), SqlValue.Text("yes")), result.rows.single().values)
            assertEquals("0.333333", (sql.query("SELECT 1 / 3").rows.single()[0] as SqlValue.Exact).value.toString())
        } finally { store.close() }
    }

    @Test
    fun filtersSortOffsetAndAggregatesUseEveryPage() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            for (i in 1..7) store.execute(SqlTestModel.add(SqlTestModel.create(setDefaults = false) {
                id with i.toULong()
                category with if (i % 2 == 0) "even" else "odd"
                amount with Decimal.parse("$i.00")
            }))
            val sql = MarykSql.create(store, SqlCatalog(listOf(SqlTable("items", SqlTestModel))), SqlOptions(allowTableScan = true, pageSize = 2))
            assertEquals(listOf(6uL, 5uL), sql.query("SELECT id FROM items WHERE amount > 2 ORDER BY id DESC LIMIT 2 OFFSET 1").rows.map { (it[0] as SqlValue.UInt64).value })
            val groups = sql.query("SELECT category, COUNT(*) AS n, SUM(amount) AS total, AVG(amount) AS average FROM items GROUP BY category HAVING COUNT(*) > 2 ORDER BY category")
            assertEquals(listOf("even", "odd"), groups.rows.map { (it[0] as SqlValue.Text).value })
            assertEquals(listOf(3L, 4L), groups.rows.map { (it[1] as SqlValue.Int64).value })
            assertEquals(listOf("12.00", "16.00"), groups.rows.map { (it[2] as SqlValue.Exact).value.toString() })
            assertEquals(listOf("4.000000", "4.000000"), groups.rows.map { (it[3] as SqlValue.Exact).value.toString() })
            assertEquals(2, sql.query("SELECT DISTINCT category FROM items").rows.size)
            assertEquals(SqlValue.Null, sql.query("SELECT note FROM items LIMIT 1").rows.single()[0])
            assertEquals(SqlValue.Int64(0), sql.query("SELECT COUNT(*) FROM items WHERE id > 20").rows.single()[0])
            assertEquals(0, sql.query("SELECT category FROM items LIMIT 0").rows.size)
        } finally { store.close() }
    }

    @Test
    fun invalidSqlAndUngroupedColumnsFail() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, SqlCatalog(listOf(SqlTable("items", SqlTestModel))))
            assertFailsWith<SqlException> { sql.query("DELETE FROM items") }
            assertFailsWith<SqlException> { sql.query("SELECT missing FROM items") }
            assertFailsWith<SqlException> { sql.query("SELECT category, COUNT(*) FROM items") }
            assertFailsWith<SqlException> { sql.query("SELECT 1 WHERE 3") }
            assertFailsWith<SqlException> { sql.query("SELECT ?", emptyList()) }
        } finally { store.close() }
    }
}

internal fun sqlTest(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }
