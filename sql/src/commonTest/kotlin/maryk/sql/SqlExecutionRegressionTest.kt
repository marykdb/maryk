package maryk.sql

import kotlinx.coroutines.flow.toList
import maryk.core.properties.types.Decimal
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SqlExecutionRegressionTest {
    @Test fun duplicateEliminationBuffersOnlyDistinctRowsAcrossPages() = sqlTest { withSql { sql ->
        val rows = (1..80).joinToString { "($it, " + when (it % 4) {
            0 -> "NULL"
            1 -> "'a'"
            2 -> "'b'"
            else -> "'c'"
        } + ")" }
        sql.execute("INSERT INTO SqlTestModel (id, category) VALUES $rows")
        val bounded = MarykSql.create(sql.dataStore, options = SqlOptions(allowTableScan = true, pageSize = 3, maxBufferedBytes = 2048))
        val left = "SELECT category FROM SqlTestModel"
        val right = "$left WHERE category = 'b' OR category IS NULL"
        val a = SqlValue.Text("a")
        val b = SqlValue.Text("b")
        val c = SqlValue.Text("c")
        for ((query, expected) in listOf(
            "SELECT DISTINCT category FROM SqlTestModel" to listOf(a, b, c, SqlValue.Null),
            "SELECT DISTINCT category FROM SqlTestModel ORDER BY category DESC NULLS LAST LIMIT 2 OFFSET 1" to listOf(b, a),
            "$left UNION $right" to listOf(a, b, c, SqlValue.Null),
            "$left INTERSECT $right" to listOf(b, SqlValue.Null),
            "$left EXCEPT $right" to listOf(a, c),
        )) {
            assertEquals(expected, bounded.query(query).rows.map { it[0] }, query)
        }
        assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> {
            bounded.query("SELECT DISTINCT id FROM SqlTestModel")
        }.code)
    } }

    @Test fun duplicateEliminationStillEvaluatesLaterRowsBeforeLimit() = sqlTest { withSql { sql ->
        for (query in listOf(
            "SELECT DISTINCT 1 / column1 FROM (VALUES (1), (1), (0)) v LIMIT 1",
            "SELECT 1 UNION SELECT 1 / 0 LIMIT 1",
            "SELECT 1 INTERSECT VALUES (1), (1 / 0) LIMIT 1",
            "SELECT 1 EXCEPT VALUES (2), (1 / 0) LIMIT 1",
        )) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { sql.query(query) }.code, query)
        }
    } }

    private suspend fun withSql(block: suspend (MarykSql) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try { block(MarykSql.create(store, options = SqlOptions(allowTableScan = true))) }
        finally { store.close() }
    }

    @Test fun invalidWindowConstantsFailEvenWhenNoRowsMatch() = sqlTest { withSql { sql ->
        val expressions = listOf(
            "NTILE(0) OVER ()",
            "NTH_VALUE(column1, 0) OVER ()",
            "LAG(column1, -2) OVER ()",
            "LEAD(column1, NULL) OVER ()",
            "SUM(column1) OVER (ORDER BY column1 ROWS 1.5 PRECEDING)",
            "SUM(column1) OVER (ORDER BY column1 RANGE -1 PRECEDING)",
        )
        for ((predicate, count) in listOf("column1 > 0" to 2, "column1 > 2" to 0)) {
            val source = "FROM (VALUES (1), (2)) v WHERE $predicate"
            for (expression in expressions) {
                val error = assertFailsWith<SqlException>("$expression $source") {
                    sql.query("SELECT $expression $source")
                }
                assertEquals(SqlErrorCode.TYPE, error.code, expression)
            }
            val statement = "SELECT NTILE(?) OVER (PARTITION BY column1) $source"
            val error = assertFailsWith<SqlException> { sql.query(statement, listOf(SqlValue.Int64(0))) }
            assertEquals(SqlErrorCode.TYPE, error.code)
            val result = sql.query(statement, listOf(SqlValue.Int64(1)))
            assertEquals(count, result.rows.size)
        }
    } }

    @Test fun existsPreservesDistinctAcrossNestedOffsets() = sqlTest { withSql { sql ->
        val cases = mapOf(
            "(SELECT DISTINCT column1 FROM (VALUES (1), (1)) t) OFFSET 1" to false,
            "(SELECT DISTINCT column1 FROM (VALUES (1), (2)) t) OFFSET 1" to true,
            "((SELECT DISTINCT column1 FROM (VALUES (1), (1)) t)) OFFSET 1" to false,
            "SELECT DISTINCT column1 FROM (VALUES (1), (1)) t UNION ALL SELECT 2 OFFSET 2" to false,
            "SELECT DISTINCT column1 FROM (VALUES (1), (1)) t UNION ALL SELECT 2 OFFSET 1" to true,
            "SELECT 1 / 0 UNION ALL SELECT 2 / 0 OFFSET 1" to true,
        )
        for ((query, expected) in cases) {
            assertEquals(SqlValue.Bool(expected), sql.query("SELECT EXISTS ($query)").rows.single()[0], query)
        }
    } }

    @Test fun existsOmitsUnusedProjectionAndOrderingInputs() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id, note) VALUES (1, ?)", listOf(SqlValue.Text("x".repeat(5000))))
        val bounded = MarykSql.create(sql.dataStore, options = SqlOptions(allowTableScan = true, pageSize = 1, maxBufferedBytes = 256))
        for (inner in listOf("SELECT 1 FROM SqlTestModel", "SELECT note FROM SqlTestModel", "SELECT 1 FROM SqlTestModel ORDER BY note")) {
            assertEquals(SqlValue.Bool(true), bounded.query("SELECT EXISTS ($inner)").rows.single()[0], inner)
        }
        // Predicate values remain live even when the selected value is discarded.
        assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> {
            bounded.query("SELECT EXISTS (SELECT 1 FROM SqlTestModel WHERE LENGTH(note) > 0)")
        }.code)
    } }

    @Test fun nativeAccessPreservesLazyConjunctions() = sqlTest { withSql { sql ->
        assertEquals(1, sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)").affectedRows)
        assertEquals(1, sql.query("SELECT id FROM SqlTestModel").rows.size)
        assertEquals(
            sql.query("SELECT id FROM SqlTestModel WHERE id + 0 > 0").rows.map { it[0] },
            sql.query("SELECT id FROM SqlTestModel WHERE id > 0").rows.map { it[0] },
        )
        for (predicate in listOf("FALSE AND id = 1 / 0", "id > 10 AND id = 1 / 0", "(id > 10 AND id < 20) AND id = ABS(1 / 0)")) {
            assertEquals(emptyList(), sql.query("SELECT id FROM SqlTestModel WHERE $predicate").rows, predicate)
        }
        assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
            sql.query("SELECT id FROM SqlTestModel WHERE id > 0 AND id = 1 / 0")
        }.code)
        assertEquals(1, sql.query("SELECT id FROM SqlTestModel WHERE TRUE AND id = 1").rows.size)
    } }

    @Test fun floatingOverflowHasAnArithmeticErrorCategory() = sqlTest { withSql { sql ->
        for (statement in listOf("SELECT 1e308 * 1e308", "SELECT 1e308 + 1e308", "SELECT SUM(column1) FROM (VALUES (1e308), (1e308)) t")) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { sql.query(statement) }.code, statement)
        }
        assertEquals(SqlValue.Float64(1e308), sql.query("SELECT 1e308 * 1.0e0").rows.single()[0])
        assertEquals(SqlValue.Float64(1.0), sql.query("SELECT CASE WHEN TRUE THEN 1.0e0 ELSE 1e308 * 1e308 END").rows.single()[0])
    } }

    @Test fun scaledFloatingSumKeepsSubnormalCancellation() = sqlTest { withSql { sql ->
        val max = Double.MAX_VALUE
        val result = sql.query(
            "SELECT SUM(column1), AVG(column1) FROM (VALUES ($max), ($max), (3.5e-323), (-$max), (-$max)) t"
        ).rows.single()
        assertEquals(SqlValue.Float64(7 * Double.MIN_VALUE), result[0])
        assertEquals(SqlValue.Float64(Double.MIN_VALUE), result[1])
    } }

    @Test fun zeroDivisionAndRemainderUseArithmeticErrorsAtEveryScale() = sqlTest { withSql { sql ->
        for (operator in listOf("/", "%")) for (zero in listOf("0", "0.0", "0.00", "-0.00")) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
                sql.query("SELECT 1 $operator $zero")
            }.code, "1 $operator $zero")
        }
    } }

    @Test fun nativeKeyInKeepsLaterCandidatesLazy() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        val key = sql.query("SELECT __key FROM SqlTestModel").rows.single()[0]
        val statement = "SELECT id FROM SqlTestModel WHERE __key IN (?, CASE WHEN 1 / 0 = 0 THEN ? ELSE NULL END)"
        assertEquals(SqlValue.UInt64(1u), sql.query(statement, listOf(key, key)).rows.single()[0])
        assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
            sql.query(statement, listOf(SqlValue.Null, key))
        }.code)
        val indexed = MarykSql.create(sql.dataStore)
        assertEquals(SqlValue.UInt64(1u), indexed.query("SELECT id FROM SqlTestModel WHERE __key IN (?, ?)", listOf(key, SqlValue.Null)).rows.single()[0])
    } }

    @Test fun nativeFiltersDoNotHideEarlierArithmeticErrors() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
            sql.query("SELECT id FROM SqlTestModel WHERE id / 0 > 0 AND id = 99")
        }.code)
    } }

    @Test fun nativeFiltersPreserveDynamicallyTypedComparisonErrors() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        val parameters = listOf(SqlValue.Int64(1), SqlValue.Text("1"))
        for (predicate in listOf("? = ? AND id = 99", "category = 'missing' AND ? = ?")) {
            val error = assertFailsWith<SqlException> {
                sql.query("SELECT id FROM SqlTestModel WHERE $predicate", parameters)
            }
            assertEquals(SqlErrorCode.TYPE, error.code, predicate)
        }
        assertEquals(emptyList(), sql.query(
            "SELECT id FROM SqlTestModel WHERE id = 99 AND ? = ?", parameters,
        ).rows)
    } }

    @Test fun nativeCandidatesEvaluateComputedOperandsOnlyForRows() = sqlTest { withSql { sql ->
        val predicates = listOf("id = 1 / 0", "id = ABS(1 / 0)", "1 / 0 = id")
        for (predicate in predicates) {
            assertEquals(emptyList(), sql.query("SELECT id FROM SqlTestModel WHERE $predicate").rows, predicate)
        }
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        for (predicate in predicates) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
                sql.query("SELECT id FROM SqlTestModel WHERE $predicate")
            }.code, predicate)
            assertEquals(emptyList(), sql.query("SELECT id FROM SqlTestModel WHERE FALSE AND $predicate").rows, predicate)
        }
        assertEquals(SqlValue.UInt64(1u), sql.query("SELECT id FROM SqlTestModel WHERE id = ?", listOf(SqlValue.UInt64(1u))).rows.single()[0])
    } }

    @Test fun rowExpressionsRunOnlyWhenTheQueryReachesThem() = sqlTest { withSql { sql ->
        val emptyQueries = listOf(
            "SELECT 1 / 0 FROM SqlTestModel",
            "SELECT id FROM SqlTestModel WHERE 1 / 0 = 0",
            "SELECT 1 / 0 FROM SqlTestModel ORDER BY 1 / 0 LIMIT 0",
            "SELECT * FROM (SELECT 1 / 0) q LIMIT 0",
        )
        for (query in emptyQueries) assertEquals(emptyList(), sql.query(query).rows, query)
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        for (query in emptyQueries.take(2)) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { sql.query(query) }.code, query)
        }
        for (query in emptyQueries.drop(2)) assertEquals(emptyList(), sql.query(query).rows, query)
        assertEquals(emptyList(), sql.query("SELECT 1 / 0 FROM SqlTestModel WHERE FALSE").rows)
        assertEquals(SqlValue.Exact(Decimal.parse("1")),
            sql.query("SELECT 1 UNION ALL SELECT 1 / 0 LIMIT 1").rows.single()[0])
    } }

    @Test fun nativeFiltersDoNotHideErrorsAfterUnknownConjuncts() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        val predicates = listOf(
            "category = 'missing' AND id / 0 > 0" to emptyList(),
            "(id > 0 AND category = 'missing') AND id / 0 > 0" to emptyList(),
            "__key = ? AND id / 0 > 0" to listOf(SqlValue.Null),
            "__key IN (NULL) AND id / 0 > 0" to emptyList(),
        )
        for ((predicate, parameters) in predicates) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
                sql.query("SELECT id FROM SqlTestModel WHERE $predicate", parameters)
            }.code, predicate)
        }
        assertEquals(emptyList(), sql.query(
            "SELECT id FROM SqlTestModel WHERE id > 10 AND category = 'missing' AND id / 0 > 0"
        ).rows)
        assertEquals(emptyList(), sql.query("SELECT id FROM SqlTestModel WHERE category = 'missing' AND id > 0").rows)
    } }

    @Test fun hashJoinsPreservePredicateErrorOrder() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        for (join in listOf("JOIN", "LEFT JOIN")) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
                sql.query("SELECT a.id FROM SqlTestModel a $join (VALUES (2)) b ON a.id / 0 > 0 AND a.id = b.column1")
            }.code, join)
        }
        assertEquals(emptyList(), sql.query("SELECT a.id FROM SqlTestModel a JOIN (VALUES (2)) b ON a.id = b.column1 AND a.id / 0 > 0").rows)
        assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
            sql.query("SELECT a.id FROM SqlTestModel a JOIN (VALUES (1)) b ON a.id = b.column1 AND a.id / 0 > 0")
        }.code)
    } }

    @Test fun hashJoinsDoNotHideErrorsAfterUnknownKeys() = sqlTest { withSql { sql ->
        sql.execute("INSERT INTO SqlTestModel (id) VALUES (1)")
        for (join in listOf("JOIN", "LEFT JOIN")) {
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
                sql.query("SELECT a.id FROM SqlTestModel a $join SqlTestModel b ON a.category = b.category AND a.id / 0 > 0")
            }.code, join)
        }
        assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> {
            sql.query(
                "SELECT a.id FROM SqlTestModel a LEFT JOIN SqlTestModel b ON a.id = b.id + 1 " +
                    "JOIN SqlTestModel c ON b.id = c.id AND a.id / 0 > 0"
            )
        }.code)
    } }

    @Test fun joinAccessPathsAgreeOnDynamicallyTypedComparisons() = sqlTest { withSql { sql ->
        val equal = "a.column1 = b.column1"
        val parameters = listOf(SqlValue.Int64(1), SqlValue.Text("1"))
        for (join in listOf("JOIN", "LEFT JOIN")) {
            for ((from, predicate) in listOf(
                "(VALUES (?)) a $join (VALUES (?)) b" to equal,
                "(VALUES (?, 1)) a $join (VALUES (?, 2)) b" to "$equal AND a.column2 = b.column2",
            )) {
                val baseline = assertFailsWith<SqlException> {
                    sql.query("SELECT a.column1 FROM $from ON CASE WHEN $predicate THEN TRUE ELSE FALSE END", parameters)
                }
                assertEquals(SqlErrorCode.TYPE, baseline.code)
                val optimized = assertFailsWith<SqlException> {
                    sql.query("SELECT a.column1 FROM $from ON $predicate", parameters)
                }
                assertEquals(baseline.code, optimized.code)
            }
        }
    } }

    @Test fun numericCategoryReachesAggregateParameters() = sqlTest { withSql { sql ->
        for (aggregate in listOf("SUM", "AVG", "MIN", "MAX")) {
            val prepared = sql.prepare("SELECT $aggregate(?) + 1.0e0")
            assertEquals(SqlType.FLOAT64, prepared.parameters.single().type, aggregate)
            assertEquals(SqlValue.Float64(3.0), prepared.execute(listOf(SqlValue.Float64(2.0))).rows.toList().single()[0])
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> {
                prepared.execute(listOf(SqlValue.Int64(2)))
            }.code)
        }
        assertEquals(SqlType.ANY, sql.prepare("SELECT SUM(?)").parameters.single().type)
        assertEquals(SqlValue.Text("text"), sql.query("SELECT MIN(?)", listOf(SqlValue.Text("text"))).rows.single()[0])
    } }
}
