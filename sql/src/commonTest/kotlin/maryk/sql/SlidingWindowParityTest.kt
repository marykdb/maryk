package maryk.sql

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import maryk.datastore.memory.InMemoryDataStore

class SlidingWindowParityTest {
    @Test
    fun rangeBoundsStayExactAcrossSignedAndUnsignedEndpoints() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            for ((type, keys) in listOf(
                "BIGINT" to listOf("-9223372036854775808", "-9223372036854775806", "0", "9223372036854775806", "9223372036854775807"),
                "UINT64" to listOf("0", "2", "9223372036854775808", "18446744073709551614", "18446744073709551615"),
            )) {
                val data = keys.joinToString { "(CAST($it AS $type))" }
                for (order in listOf("ASC", "DESC")) {
                    val rows = sql.query(
                        "SELECT COUNT(*) OVER (ORDER BY column1 $order RANGE BETWEEN 2 PRECEDING AND 2 FOLLOWING) " +
                            "FROM (VALUES $data) v ORDER BY column1"
                    ).rows
                    assertEquals(listOf(2L, 2L, 1L, 2L, 2L), rows.map { (it[0] as SqlValue.Int64).value })
                }
            }
        } finally { store.close() }
    }

    @Test
    fun inlineWindowsShareOnlyMatchingColumnOrdersAndAdvanceRangeBounds() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(maxExpressionSteps = 18_000))
            val source = (512 downTo 1).joinToString { "($it)" }
            val rows = sql.query(
                "SELECT RANK() OVER (ORDER BY column1), " +
                    "COUNT(*) OVER (ORDER BY column1 NULLS LAST RANGE BETWEEN 2 PRECEDING AND CURRENT ROW), " +
                    "LAST_VALUE(column1) OVER (ORDER BY column1 RANGE BETWEEN CURRENT ROW AND 3 FOLLOWING) " +
                    "FROM (VALUES $source) v"
            ).rows
            assertEquals(512, rows.size)
            for ((i, row) in rows.withIndex()) {
                val n = 512L - i
                assertEquals(listOf(n, minOf(n, 3L), minOf(n + 3L, 512L)).map(SqlValue::Int64), row.values)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun filteredAndDistinctFramesOnlyVisitRowsEnteringAndLeaving() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(maxExpressionSteps = 55_000))
            val source = List(256) { i -> "($i, ${if (i % 7 == 0) "NULL" else i % 13})" }.joinToString()
            val filter = "FILTER (WHERE column2 < 9)"
            val columns = listOf("COUNT(*)", "COUNT(DISTINCT column2)", "SUM(DISTINCT column2)",
                "SUM(column2)", "MIN(column2)", "MAX(column2)").joinToString { "$it $filter OVER w" }
            val rows = sql.query(
                "SELECT $columns, COUNT(CASE WHEN column2 < 9 THEN column2 END) OVER w " +
                    "FROM (VALUES $source) v WINDOW w AS (ORDER BY column1 ROWS BETWEEN 80 PRECEDING AND 4 FOLLOWING)"
            ).rows
            assertEquals(256, rows.size)
            for ((i, row) in rows.withIndex()) {
                val values = (maxOf(0, i - 80)..minOf(255, i + 4)).filter { it % 7 != 0 }.map { it % 13 }.filter { it < 9 }
                val unique = values.distinct()
                val expected = listOf(values.size, unique.size, unique.sum(), values.sum(), values.min(), values.max(), values.size)
                assertEquals(expected.map { it.toString() }, row.values.map { it.display() }, "row $i")
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun integralTotalsWidenOnAdditionAndRemovalWithoutLosingPrecision() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val cases = listOf(
                listOf("-1", "9223372036854775807", "1", "0") to "9223372036854775808",
                listOf("1", "-9223372036854775808", "-1", "0") to "-9223372036854775809",
                listOf("0", "9223372036854775807", "1", "2") to "9223372036854775810",
            )
            for ((terms, expected) in cases) {
                val source = terms.mapIndexed { i, value -> "($i, CAST($value AS BIGINT))" }.joinToString()
                val rows = sql.query("SELECT SUM(column2) OVER (ORDER BY column1 ROWS BETWEEN 2 PRECEDING AND CURRENT ROW) FROM (VALUES $source) v").rows
                assertEquals(expected, rows.last()[0].display())
            }
            val large = sql.query("SELECT SUM(column1), AVG(column1) FROM (VALUES (CAST(1 AS UINT64)), (18446744073709551615)) v")
            assertEquals(listOf("18446744073709551616", "9223372036854775808.000000"), large.rows.single().values.map { it.display() })
        } finally {
            store.close()
        }
    }

    @Test
    fun fixedScaleDecimalFramesMatchGeneralAggregation() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val random = Random(271828)
            val frames = listOf(
                "ROWS BETWEEN 3 PRECEDING AND 2 FOLLOWING",
                "ROWS BETWEEN 2 FOLLOWING AND 4 FOLLOWING",
                "RANGE BETWEEN 2 PRECEDING AND 3 FOLLOWING",
            )
            repeat(64) { case ->
                val count = random.nextInt(7, 23)
                val source = List(count) { index ->
                    val order = random.nextInt(-3, 5)
                    val value = if (random.nextInt(5) == 0) "NULL" else "${random.nextInt(-500, 501) / 100}.${(random.nextInt(0, 100)).toString().padStart(2, '0')}"
                    "($index, CAST($order AS BIGINT), CAST($value AS DECIMAL))"
                }.joinToString()
                val frame = frames[case % frames.size]
                val direction = if (case % 2 == 0) "ASC" else "DESC"
                val aggregates = listOf("SUM", "AVG", "MIN", "MAX", "COUNT")
                // A scalar subquery forces the general path even though its filter is true.
                val columns = aggregates.map { "$it(column3) OVER w" } +
                    aggregates.map { "$it(column3) FILTER (WHERE (SELECT TRUE)) OVER w" }
                val query = "SELECT column1, ${columns.joinToString()} FROM (VALUES $source) v " +
                    "WINDOW w AS (ORDER BY column2 $direction $frame) ORDER BY column1"
                val result = sql.query(query).rows
                assertEquals(count, result.size, "case $case")
                for ((index, row) in result.withIndex()) {
                    for (aggregate in aggregates.indices) {
                        assertEquals(row[aggregate + 6].display(), row[aggregate + 1].display(),
                            "case $case row $index ${aggregates[aggregate]} $frame $direction")
                    }
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun slidingAndGeneralFramesAgreeOnNullableOrderedData() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val random = Random(314159)
            val frames = listOf(
                "ROWS BETWEEN 2 PRECEDING AND 3 FOLLOWING",
                "ROWS BETWEEN 2 FOLLOWING AND 4 FOLLOWING",
                "RANGE BETWEEN 2 PRECEDING AND 1 FOLLOWING",
                "RANGE BETWEEN 1 FOLLOWING AND 3 FOLLOWING",
            )
            val aggregates = listOf("SUM", "AVG", "MIN", "MAX", "COUNT")
            repeat(80) { case ->
                val count = random.nextInt(8, 24)
                val rows = List(count) {
                    (if (random.nextInt(5) == 0) null else random.nextInt(-5, 6)) to
                        (if (random.nextInt(4) == 0) null else random.nextInt(-20, 21))
                }
                val source = rows.mapIndexed { index, (order, value) ->
                    "($index, CAST(${order ?: "NULL"} AS BIGINT), CAST(${value ?: "NULL"} AS BIGINT))"
                }.joinToString()
                val frame = frames[case % frames.size]
                val direction = if (case % 2 == 0) "ASC" else "DESC"
                val nulls = if (case % 4 < 2) "FIRST" else "LAST"
                val columns = aggregates.map { "$it(column3) OVER w" } +
                    aggregates.map { "$it(column3) FILTER (WHERE (SELECT TRUE)) OVER w" }
                val query = "SELECT column1, ${columns.joinToString()} FROM (VALUES $source) v " +
                    "WINDOW w AS (ORDER BY column2 $direction NULLS $nulls $frame) ORDER BY column1"
                val result = sql.query(query).rows
                assertEquals(count, result.size, "case $case")
                for ((index, row) in result.withIndex()) {
                    for (aggregate in aggregates.indices) {
                        assertEquals(row[aggregate + 6].display(), row[aggregate + 1].display(),
                            "case $case row $index ${aggregates[aggregate]} $frame $direction NULLS $nulls")
                    }
                }
            }
        } finally {
            store.close()
        }
    }
}
