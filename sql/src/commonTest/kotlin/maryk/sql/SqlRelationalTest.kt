package maryk.sql

import kotlinx.coroutines.flow.toList
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.requests.add
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private object SqlOrderingModel : RootDataModel<SqlOrderingModel>(
    indexes = {
        listOf(
            Multiple(SqlOrderingModel.rank.ref(), SqlOrderingModel.detail.ref()),
            SqlOrderingModel.rank.ref(),
            SqlOrderingModel.detail.ref(),
        )
    },
) {
    val rank by number(index = 1u, type = SInt32)
    val detail by number(index = 2u, type = SInt32, required = false)
}

class SqlRelationalTest {
    @Test fun wildcardExpansionPreservesIdentifierQuotingAndSourcePosition() = sqlTest { withSql { sql ->
        for (query in listOf(
            "SELECT x.* FROM (SELECT 1 AS A, 2 AS \"A\") x",
            "WITH x(A, \"A\") AS (VALUES (1, 2)) SELECT * FROM x",
            "SELECT y.a, y.\"A\" FROM (SELECT * FROM (SELECT 1 AS A, 2 AS \"A\") x) y"
        )) {
            assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(2)), sql.query(query).rows.single().values, query)
        }
        val wide = (1..40).joinToString { "$it AS MixedCase$it" }
        val result = sql.query("SELECT x.*, x.mixedcase40 FROM (SELECT $wide) x")
        assertEquals((1L..40L).map(SqlValue::Int64) + SqlValue.Int64(40), result.rows.single().values)
        assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> { sql.prepare("SELECT \"MixedCase40\" FROM (SELECT $wide) x") }.code)
    } }

    @Test fun groupingAndDistinctUseBoundPositionsForEqualDisplayLabels() = sqlTest { withSql { sql ->
        val source = "(SELECT 1 AS A, column1 AS \"A\" FROM (VALUES (1), (2)) v) x"
        for (query in listOf(
            "SELECT x.\"A\", COUNT(*) FROM $source GROUP BY x.a",
            "SELECT (SELECT x.\"A\"), COUNT(*) FROM $source GROUP BY x.a",
            "SELECT DISTINCT x.a FROM $source ORDER BY x.\"A\""
        )) {
            assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> { sql.prepare(query) }.code, query)
        }
        val rows = sql.query("SELECT x.\"A\", COUNT(*) FROM $source GROUP BY x.\"A\" ORDER BY 1").rows
        assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(2)), rows.map { it[0] })
    } }

    @Test fun orderByAliasAndOrdinalReadCorrelatedProjectionOnce() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, maxRequests = 4)) { sql ->
            for (order in listOf("target", "1", "target, 1")) {
                val query = "SELECT (SELECT j.id FROM items j WHERE j.__key = i.__key) AS target FROM items i ORDER BY $order"
                val execution = sql.prepare(query).execute()
                assertEquals(listOf(1uL, 2uL, 3uL), execution.rows.toList().map { (it[0] as SqlValue.UInt64).value })
                assertEquals(4, execution.awaitCompletion().storeRequests)
            }
        }
    }

    @Test fun outputLabelsAreExactAndReportAllAmbiguousMatches() = sqlTest { withSql { sql ->
        val query = sql.prepare("SELECT id AS x, id AS x, id AS x, category AS \"X\" FROM items ORDER BY id")
        val rows = query.execute().rows.toList()
        assertEquals(3, rows.size)
        for (row in rows) {
            assertEquals(row[3], row["X"])
            assertEquals(row[0], row[2])
            for ((label, count) in listOf("x" to 3, "missing" to 0)) {
                val error = assertFailsWith<SqlException> { row[label] }
                assertEquals(SqlErrorCode.BINDING, error.code)
                assertTrue(error.message.orEmpty().contains("found $count"))
            }
        }
    } }

    @Test fun repeatedTextAndSubqueryMembershipFitOneLookupPerPredicate() = sqlTest {
        withSql(SqlOptions(maxExpressionSteps = 5_000)) { sql ->
            val source = (1..64).joinToString { "($it, 'row$it')" }
            val numbers = (100..227).joinToString { "($it.00)" }
            val texts = (100..227).joinToString { "'row$it'" }
            val plan = sql.prepare(
                "SELECT column1 IN (VALUES $numbers, (7.00), (NULL)), " +
                    "column2 NOT IN ($texts, ?), column2 IN (VALUES ('row2'), ('row2'), " +
                    (100..227).joinToString { "('row$it')" } + ") FROM (VALUES $source) v"
            )
            for (hit in listOf(3, 63)) {
                val execution = plan.execute(listOf(SqlValue.Text("row$hit")))
                val rows = execution.rows.toList()
                assertEquals(64, rows.size)
                rows.forEachIndexed { index, row ->
                    val n = index + 1
                    assertEquals(if (n == 7) SqlValue.Bool(true) else SqlValue.Null, row[0])
                    assertEquals(SqlValue.Bool(n != hit), row[1])
                    assertEquals(SqlValue.Bool(n == 2), row[2])
                }
            }
        }
    }

    @Test fun correlatedMembershipReevaluatesEvenWhenTheResultSizeIsStable() = sqlTest { withSql { sql ->
        val source = (1..24).joinToString { "($it)" }
        val query = "SELECT v.column1 IN (SELECT t.column1 FROM (VALUES $source) t " +
            "WHERE t.column1 <> v.column1) FROM (VALUES $source) v"
        assertEquals(List(24) { SqlValue.Bool(false) }, sql.query(query).rows.map { it[0] })
    } }

    @Test fun membershipFallsBackForFractionalSuffixesAndSmallBudgets() = sqlTest {
        val terms = (10..25).joinToString { "($it.00)" }
        val query = "SELECT id NOT IN (VALUES $terms, (1.50), (3.00), (NULL)) FROM items ORDER BY id"
        for (limit in listOf(3_200L, 65_536L)) {
            withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = limit)) { sql ->
                assertEquals(listOf(SqlValue.Null, SqlValue.Null, SqlValue.Bool(false)), sql.query(query).rows.map { it[0] })
            }
        }
    }

    @Test fun alternatingPredicatesReuseBoundValuesWithoutLeakingBetweenExecutions() = sqlTest {
        withSql(SqlOptions(maxExpressionSteps = 5_000)) { sql ->
            val source = (1..64).joinToString { "($it, 'a')" }
            val placeholders = List(128) { "?" }.joinToString()
            val literals = (100..227).joinToString()
            val statement = sql.prepare(
                "SELECT column1 IN ($placeholders), column1 NOT IN ($literals, NULL), " +
                    "column2 LIKE ?, column2 NOT LIKE ? FROM (VALUES $source) v"
            )
            for (hit in listOf(63L, 3L)) {
                val inputs = List(127) { SqlValue.Int64(1000L + it) } + SqlValue.Int64(hit) +
                    SqlValue.Text("x".repeat(128) + "%") + SqlValue.Text("y".repeat(128) + "%")
                val execution = statement.execute(inputs)
                val rows = execution.rows.toList()
                assertEquals(64, rows.size)
                rows.forEachIndexed { index, row ->
                    assertEquals(listOf(SqlValue.Bool(index + 1L == hit), SqlValue.Null, SqlValue.Bool(false), SqlValue.Bool(true)), row.values)
                }
                assertTrue(execution.awaitCompletion().peakBufferedBytes >= 2 * 128 * 64L)
            }
        }
    }

    @Test fun repeatedKeyMembershipUsesTypedValuesAndPreservesNulls() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, maxExpressionSteps = 3_000)) { sql ->
            val source = (1..32).joinToString { "($it)" }
            val placeholders = List(64) { "?" }.joinToString()
            val key = SqlTestModel.key(SqlTestModel.create { id with 2uL })
            val inputs = List(63) { SqlValue.Text(key.toString()) } + SqlValue.Null
            val query = "SELECT i.id, i.__key IN ($placeholders), " +
                "i.__key NOT IN (SELECT j.__key FROM items j CROSS JOIN (VALUES $source) w WHERE j.id = 2) " +
                "FROM items i CROSS JOIN (VALUES $source) v"
            val rows = sql.query(query, inputs).rows
            assertEquals(96, rows.size)
            for (row in rows) {
                val hit = row[0] == SqlValue.UInt64(2u)
                assertEquals(if (hit) SqlValue.Bool(true) else SqlValue.Null, row[1])
                assertEquals(SqlValue.Bool(!hit), row[2])
            }
        }
    }

    @Test fun membershipCachesRespectDynamicDomainsAndSqlScalarEquality() = sqlTest { withSql { sql ->
        val placeholders = List(16) { "?" }.joinToString()
        val statement = sql.prepare("SELECT x.value IN ($placeholders) FROM UNNEST(?) x")
        fun collection(vararg values: SqlValue) = SqlValue.Collection(
            SqlCollectionKind.LIST, values.map { SqlCollectionEntry(value = it) }
        )
        val key = SqlTestModel.key(SqlTestModel.create { id with 1uL })
        val first = SqlValue.Key("first", key)
        val other = SqlValue.Key("other", key)
        val input = collection(SqlValue.Null, SqlValue.Null, first)
        val mixed = listOf(other) + List(15) { first }
        assertEquals(SqlErrorCode.TYPE, assertFailsWith<SqlException> { statement.execute(mixed + input).rows.toList() }.code)
        for ((candidate, same) in listOf(
            SqlValue.Float64(-0.0) to SqlValue.Float64(0.0),
            SqlValue.Enum("kind", 1u, "old") to SqlValue.Enum("kind", 1u, "new"),
            SqlValue.Binary(key) to SqlValue.Binary(key),
            first to first,
        )) {
            val bindings = List(16) { candidate } + collection(SqlValue.Null, SqlValue.Null, same, same)
            assertEquals(listOf(SqlValue.Null, SqlValue.Null, SqlValue.Bool(true), SqlValue.Bool(true)),
                statement.execute(bindings).rows.toList().map { it[0] })
        }
    } }

    @Test fun cachedMembershipStillEvaluatesUnseenTermsOnNullOrMiss() = sqlTest { withSql { sql ->
        val list = List(16) { "?" }.joinToString()
        val bindings = (1..16).map { SqlValue.Int64(it.toLong()) }
        val statement = "SELECT column1 IN ($list, 1 / 0) FROM (VALUES (1), (2), (3), "
        for (miss in listOf("NULL", "17")) {
            assertFailsWith<SqlException> { sql.query("$statement($miss)) v", bindings) }
        }
        val rows = sql.query("$statement(2)) v", bindings).rows
        assertTrue(rows.all { it[0] == SqlValue.Bool(true) })
    } }

    @Test fun predicateBuffersYieldToCollectedRowsAndExtraPredicatesFallBack() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = 1800)) { sql ->
            val terms = (10..25).joinToString()
            val pattern = "z".repeat(80) + "%"
            val query = "SELECT id IN ($terms), id NOT IN ($terms), category LIKE '$pattern' FROM items"
            val rows = sql.query(query).rows
            assertEquals(3, rows.size)
            for (row in rows) assertEquals(listOf(SqlValue.Bool(false), SqlValue.Bool(true), SqlValue.Bool(false)), row.values)
        }
        withSql { sql ->
            val many = (0 until 12).joinToString { n -> "id IN (" + List(16) { n % 3 + 1 }.joinToString() + ")" }
            val rows = sql.query("SELECT $many FROM items ORDER BY id").rows
            rows.forEachIndexed { i, row -> assertEquals(List(12) { SqlValue.Bool(it % 3 == i) }, row.values) }
        }
    }

    @Test fun integerMembershipPreservesUnknownAndShortCircuiting() = sqlTest { withSql { sql ->
        val ints = (1..32).joinToString()
        val source = "(VALUES (1), (2), (33), (NULL), (1), (32), (34)) v"
        for (predicate in listOf("IN", "NOT IN")) {
            for (suffix in listOf(", 1", ", NULL, 1", ", 33.00", ", column1")) {
                val query = "SELECT column1 $predicate ($ints$suffix) FROM $source"
                // A computed first term forces ordinary comparisons for every row.
                val linear = query.replace("(1, 2,", "(CAST(1 AS BIGINT), 2,")
                assertEquals(sql.query(linear).rows.map { it[0] }, sql.query(query).rows.map { it[0] })
            }
        }
        val lazy = "SELECT column1 IN ($ints, 1 / 0) FROM (VALUES (1), (2), (32), (1)) v"
        assertTrue(sql.query(lazy).rows.all { it[0] == SqlValue.Bool(true) })
        assertFailsWith<SqlException> { sql.query(lazy.replace("(32), (1)", "(32), (33)")) }

        val prepared = sql.prepare("SELECT column1 IN ($ints, ?) FROM (VALUES (33), (33), (33)) v")
        for (last in listOf(33L, 34L)) {
            val rows = prepared.execute(listOf(SqlValue.Int64(last))).rows.toList()
            assertEquals(List(3) { SqlValue.Bool(last == 33L) }, rows.map { it[0] })
        }
    } }

    @Test fun integerMembershipKeepsUnsignedExtremesDistinctFromNegativeValues() = sqlTest { withSql { sql ->
        val list = (100..131).joinToString() + ", 3, 9223372036854775808, 18446744073709551615"
        val unsigned = sql.query("SELECT id IN ($list) FROM items ORDER BY id")
        assertEquals(listOf(false, false, true).map(SqlValue::Bool), unsigned.rows.map { it[0] })
        val prepared = sql.prepare("SELECT ? IN ($list) FROM items")
        for (value in listOf(ULong.MAX_VALUE, 1uL shl 63, 3uL, 4uL)) {
            val rows = prepared.execute(listOf(SqlValue.UInt64(value))).rows.toList()
            assertEquals(List(3) { SqlValue.Bool(value != 4uL) }, rows.map { it[0] })
        }
        val signed = sql.query("SELECT column1 IN ($list) FROM (VALUES (7), (8), (CAST(-1 AS BIGINT)), (CAST(-9223372036854775808 AS BIGINT))) v")
        assertTrue(signed.rows.all { it[0] == SqlValue.Bool(false) })
    } }

    @Test fun predicateCachesRespectWorkAndBufferLimits() = sqlTest {
        val ints = (100..227).joinToString()
        val pattern = "x".repeat(128) + "%"
        val source = (1..64).joinToString { "($it, 'a')" }
        val query = "SELECT column1 IN ($ints), column2 LIKE '$pattern' FROM (VALUES $source) v"
        withSql(SqlOptions(maxExpressionSteps = 3000)) { sql ->
            val rows = sql.query(query).rows
            assertEquals(64, rows.size)
            assertTrue(rows.all { it[0] == SqlValue.Bool(false) && it[1] == SqlValue.Bool(false) })
        }
        withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = 1024)) { sql ->
            val result = sql.query("SELECT 1 IN ($ints), category LIKE '$pattern' FROM items")
            assertEquals(3, result.rows.size)
        }
        withSql(SqlOptions(maxExpressionSteps = 50)) { sql ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.query(query) }.code)
        }
    }

    @Test fun likeRebindsUnicodePatternsAndSkipsUnreachedErrors() = sqlTest { withSql { sql ->
        val prepared = sql.prepare("SELECT category LIKE ? ESCAPE '🍋' FROM items ORDER BY id")
        for (pattern in listOf("a", "_", "🍋%", "b%")) {
            val expected = listOf("a", "a", "b").map { SqlValue.Bool(pattern == "_" || it == pattern.removeSuffix("%")) }
            assertEquals(expected, prepared.execute(listOf(SqlValue.Text(pattern))).rows.toList().map { it[0] })
        }
        assertEquals(SqlValue.Null, sql.query("SELECT NULL LIKE 'a!' ESCAPE '!'").rows.single()[0])
        assertFailsWith<SqlException> { prepared.execute(listOf(SqlValue.Text("🍋"))).rows.toList() }
    } }

    @Test fun sharedWindowOrderingRespectsTiesNullsAndDifferentSpecifications() = sqlTest { withSql { sql ->
        val source = "(VALUES (1, 4), (1, NULL), (2, 1), (1, 4), (2, NULL), (1, 2)) v"
        val order = "PARTITION BY column1 ORDER BY column2 NULLS FIRST"
        val fields = "ROW_NUMBER() OVER w, RANK() OVER w, LAG(column2) OVER w, " +
            "ROW_NUMBER() OVER r, DENSE_RANK() OVER r, LEAD(column2) OVER w"
        val spec = "WINDOW w AS ($order), r AS (PARTITION BY column1 ORDER BY column2 DESC NULLS LAST)"
        val shared = sql.query("SELECT $fields FROM $source $spec").rows
        val inline = fields.replace("OVER w", "OVER ($order)")
            .replace("OVER r", "OVER (PARTITION BY column1 ORDER BY column2 DESC NULLS LAST)")
        assertEquals(sql.query("SELECT $inline FROM $source").rows.map { it.values }, shared.map { it.values })
        assertTrue(sql.query("SELECT $fields FROM $source WHERE FALSE $spec").rows.isEmpty())
    } }

    @Test fun namedWindowsFitOneSortAndIndependentResultWork() = sqlTest {
        withSql(SqlOptions(maxExpressionSteps = 20_000)) { sql ->
            val source = (512 downTo 1).joinToString { "($it)" }
            val fields = "ROW_NUMBER() OVER w, RANK() OVER w, DENSE_RANK() OVER w, NTILE(1) OVER w, COUNT(*) OVER w"
            val rows = sql.query("SELECT $fields FROM (VALUES $source) v WINDOW w AS (ORDER BY column1)").rows
            assertEquals(512, rows.size)
            for ((i, row) in rows.withIndex()) {
                val rank = SqlValue.Int64(512L - i)
                assertEquals(listOf(rank, rank, rank, SqlValue.Int64(1), rank), row.values)
            }
        }
    }

    private suspend fun withSql(options: SqlOptions = SqlOptions(allowTableScan = true, pageSize = 1), block: suspend (MarykSql) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            for (i in 1..3) store.execute(SqlTestModel.add(SqlTestModel.create(setDefaults = false) {
                id with i.toULong()
                category with if (i < 3) "a" else "b"
            }))
            block(MarykSql.create(store, SqlCatalog(listOf(SqlTable("items", SqlTestModel))), options))
        } finally { store.close() }
    }

    @Test fun selfJoinsKeepSourceIdentityAndLeftJoinNullExtension() = sqlTest { withSql { sql ->
        val joined = sql.query("SELECT a.id, b.id FROM items a INNER JOIN items b ON a.category = b.category WHERE a.id <> b.id ORDER BY a.id")
        assertEquals(listOf(listOf(SqlValue.UInt64(1u), SqlValue.UInt64(2u)), listOf(SqlValue.UInt64(2u), SqlValue.UInt64(1u))), joined.rows.map { it.values })
        val left = sql.query("SELECT a.id, b.id FROM items a LEFT JOIN items b ON a.id = b.id AND b.id < 2 ORDER BY a.id")
        assertEquals(listOf(SqlValue.UInt64(1u), SqlValue.Null, SqlValue.Null), left.rows.map { it[1] })
        assertEquals(false, left.columns[0].nullable)
        assertEquals(true, left.columns[1].nullable)
        assertEquals(1, sql.query("SELECT a.id FROM items a LEFT JOIN items b ON a.id = b.id AND b.id < 2 WHERE b.id IS NOT NULL").rows.size)
        assertEquals(listOf(SqlValue.UInt64(2u), SqlValue.UInt64(3u)), sql.query("SELECT a.id FROM items a LEFT JOIN items b ON a.id = b.id AND b.id < 2 WHERE b.id IS NULL ORDER BY a.id").rows.map { it[0] })
    } }

    @Test fun emptyAndConstantAggregateInputsKeepTheirCardinality() = sqlTest { withSql { sql ->
        val cases = mapOf(
            "SELECT COUNT(*) FROM (SELECT 1 WHERE FALSE) t" to 0L,
            "SELECT COUNT(*) FILTER (WHERE FALSE)" to 0L,
            "SELECT COUNT(*) FROM (VALUES (1), (2)) t GROUP BY (1 + 1)" to 2L,
        )
        for ((statement, expected) in cases) {
            assertEquals(listOf(SqlValue.Int64(expected)), sql.query(statement).rows.map { it[0] }, statement)
        }
    } }

    @Test fun nullOnlyConditionalCallsReturnNull() = sqlTest { withSql { sql ->
        assertEquals(listOf(SqlValue.Null, SqlValue.Null), sql.query("SELECT COALESCE(NULL, NULL), NULLIF(NULL, 1)").rows.single().values)
    } }

    @Test fun valuesDerivedTablesAndReusableCtes() = sqlTest { withSql { sql ->
        val result = sql.query("WITH x(n) AS (VALUES (1), (2)), y AS (SELECT n + 1 AS m FROM x) SELECT a.n, b.m FROM x a CROSS JOIN y b ORDER BY 1, 2")
        assertEquals(4, result.rows.size)
        assertEquals(listOf(SqlValue.Int64(1), SqlValue.Exact(Decimal.parse("2"))), result.rows.first().values)
        assertEquals(listOf("n", "m"), result.columns.map { it.name })
        assertEquals(SqlValue.Int64(3), sql.query("SELECT d.column1 FROM (VALUES (3)) d").rows.single()[0])
        assertEquals(SqlValue.Int64(2), sql.query("WITH x AS (SELECT 1 AS n) SELECT n FROM (WITH x AS (SELECT 2 AS n) SELECT n FROM x) d").rows.single()[0])
    } }

    @Test fun compoundQueriesPreserveBagsNullEqualityAndTailScope() = sqlTest { withSql { sql ->
        assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(1), SqlValue.Int64(2)), sql.query("VALUES (1), (1) UNION ALL VALUES (2) ORDER BY 1").rows.map { it[0] })
        assertEquals(1, sql.query("VALUES (NULL), (NULL) UNION VALUES (NULL)").rows.size)
        assertEquals(2, sql.query("VALUES (1), (1), (2) INTERSECT ALL VALUES (1), (1), (1)").rows.size)
        assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(2)), sql.query("VALUES (1), (1), (2) EXCEPT ALL VALUES (1)").rows.map { it[0] })
        val exact = sql.query("VALUES (1) UNION VALUES (1.00)")
        assertEquals(SqlType.DECIMAL, exact.columns.single().type)
        assertEquals(SqlType.DECIMAL, exact.rows.single()[0].type)
        val streaming = sql.query("VALUES (3) UNION ALL VALUES (2.50)")
        assertEquals(SqlType.DECIMAL, streaming.columns.single().type)
        assertEquals(listOf("3.00", "2.50"), streaming.rows.map { it[0].decimal().rescaleExact(2u).toString() })
        assertEquals(listOf(SqlValue.Int64(2), SqlValue.Int64(3)), sql.query("(VALUES (2), (1) ORDER BY 1 DESC LIMIT 1) UNION ALL VALUES (3) ORDER BY 1").rows.map { it[0] })
    } }

    @Test fun setOperationMultiplicitiesAgreeWithIndependentCounts() = sqlTest { withSql { sql ->
        val left = listOf(null, null, 0, 0, 1, 1, 1, 3)
        val right = listOf(null, 0, 2, 2, 1, 1, 1, 1)
        fun rows(values: List<Int?>, decimals: String) = values.joinToString {
            if (it == null) "(NULL)" else "($it$decimals)"
        }
        val operands = "VALUES ${rows(left, ".0")}" to "VALUES ${rows(right, ".000")}"
        val counts = mapOf<String, (Int, Int) -> Int>(
            "UNION ALL" to { a, b -> a + b },
            "INTERSECT ALL" to { a, b -> minOf(a, b) },
            "EXCEPT ALL" to { a, b -> maxOf(0, a - b) },
            "UNION" to { a, b -> if (a + b > 0) 1 else 0 },
            "INTERSECT" to { a, b -> if (a > 0 && b > 0) 1 else 0 },
            "EXCEPT" to { a, b -> if (a > 0 && b == 0) 1 else 0 },
        )
        val keys = listOf(0, 1, 2, 3, null)
        for ((operation, expectedCount) in counts) {
            val result = sql.query("${operands.first} $operation ${operands.second} ORDER BY 1 NULLS LAST")
            val expected = keys.flatMap { key ->
                List(expectedCount(left.count { it == key }, right.count { it == key })) { key }
            }
            val actual = result.rows.map { row ->
                if (row[0] == SqlValue.Null) null else row[0].decimal().rescaleExact(0u).toString().toInt()
            }
            assertEquals(expected, actual, operation)
        }
    } }

    @Test fun subqueryCardinalityAndThreeValuedIn() = sqlTest { withSql { sql ->
        val result = sql.query("SELECT (SELECT id FROM items WHERE id = 9), EXISTS (SELECT COUNT(*) FROM items WHERE id = 9), 2 IN (VALUES (1), (NULL)), 1 NOT IN (VALUES (1), (NULL)), NULL IN (SELECT id FROM items WHERE id = 9)")
        assertEquals(listOf(SqlValue.Null, SqlValue.Bool(true), SqlValue.Null, SqlValue.Bool(false), SqlValue.Bool(false)), result.rows.single().values)
        assertEquals(SqlValue.UInt64(2u), sql.query("SELECT (SELECT id FROM items WHERE id = 2)").rows.single()[0])
        assertEquals(SqlErrorCode.TYPE, assertFailsWith<SqlException> { sql.query("SELECT (VALUES (1), (2))") }.code)
    } }

    @Test fun nestedCorrelationTracksEachOuterRowAndExecution() = sqlTest { withSql { sql ->
        val plan = sql.prepare(
            "SELECT EXISTS (SELECT 1 WHERE EXISTS (SELECT 1 WHERE v.column1 = ?)), " +
                "(SELECT v.column1), (SELECT ?) FROM (VALUES (1), (2), (3)) v"
        )
        for (match in listOf(2L, 1L)) {
            val label = SqlValue.Text("run-$match")
            val rows = plan.execute(listOf(SqlValue.Int64(match), label)).rows.toList()
            assertEquals((1L..3L).map { listOf(SqlValue.Bool(it == match), SqlValue.Int64(it), label) }, rows.map { it.values })
        }
    } }

    @Test fun bindingRejectsWholeInvalidRelationsBeforeReading() = sqlTest { withSql { sql ->
        for (query in listOf(
            "SELECT a.id FROM items a JOIN items b ON missing = b.id",
            "SELECT id FROM items a JOIN items b ON a.id = b.id",
            "SELECT * FROM items a CROSS JOIN items a",
            "WITH x AS (SELECT * FROM y), y AS (SELECT 1) SELECT * FROM x",
            "WITH x AS (SELECT * FROM x) SELECT * FROM x",
            "WITH x(n, m) AS (VALUES (1)) SELECT * FROM x",
            "WITH x AS (SELECT 1), x AS (SELECT 2) SELECT * FROM x",
            "SELECT d.n FROM (SELECT 1 AS n, 2 AS n) d",
            "VALUES (1) UNION VALUES (1, 2)",
            "SELECT 1 IN (VALUES (1, 2))",
            "SELECT (VALUES (1, 2))"
        )) assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException>(query) { sql.prepare(query) }.code)
        assertEquals(SqlErrorCode.SYNTAX, assertFailsWith<SqlException> { sql.prepare("VALUES (1), (1, 2)") }.code)
        sql.prepare("SELECT a.id FROM items a WHERE EXISTS (SELECT 1 FROM items b WHERE b.id = a.id)")
    } }

    @Test fun coercionAndGroupingUseBoundTypesAndSourceIdentity() = sqlTest { withSql { sql ->
        val result = sql.query("SELECT CASE WHEN TRUE THEN 1 ELSE 2.5 END, COALESCE(1, 2.5), ROUND(2.5), ROUND(3.5), CAST(2.345 AS DECIMAL(4, 2))")
        assertTrue(result.columns.all { it.type == SqlType.DECIMAL })
        assertTrue(result.rows.single().values.all { it.type == SqlType.DECIMAL })
        assertEquals(listOf("1", "1", "2", "4", "2.34"), result.rows.single().values.map { (it as SqlValue.Exact).value.toString() })
        assertEquals(2, sql.query("SELECT i.category, COUNT(*) FROM items i GROUP BY category").rows.size)
        assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> { sql.prepare("VALUES (1) UNION VALUES (CAST(1 AS DOUBLE))") }.code)
    } }

    @Test fun nestedRelationsShareFetchAndMemoryBudgetsAndZeroLimit() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, pageSize = 1, maxFetchedRows = 4)) { sql ->
            val execution = sql.prepare("SELECT a.id FROM items a CROSS JOIN items b").execute()
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { execution.rows.toList() }.code)
            assertEquals(SqlExecutionStatus.FAILED, execution.awaitCompletion().status)
            val zero = sql.prepare("WITH x AS (SELECT * FROM items) SELECT * FROM x CROSS JOIN items LIMIT 0").execute()
            assertTrue(zero.rows.toList().isEmpty())
            assertEquals(0, zero.awaitCompletion().storeRequests)
        }
        withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = 300)) { sql ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.query("VALUES ('long retained value'), ('another retained value'), ('third retained value')") }.code)
        }
    }

    @Test fun nativeKeyAccessAndExactPushdownKeepResidualSemantics() = sqlTest {
        val key = SqlTestModel.key(SqlTestModel.create { id with 2uL })
        withSql(SqlOptions(allowTableScan = false, pageSize = 1)) { sql ->
            val byKey = sql.prepare("SELECT id FROM items WHERE __key IN (?, ?) AND category = 'a'")
            val execution = byKey.execute(listOf(SqlValue.Text(key.toString()), SqlValue.Text(key.toString())))
            assertEquals(listOf(SqlValue.UInt64(2u)), execution.rows.toList().map { it[0] })
            assertEquals(1, execution.awaitCompletion().storeRequests)
            assertTrue(byKey.explain().contains("Get", ignoreCase = true))
            assertEquals(SqlValue.UInt64(2u), sql.query("SELECT id FROM items WHERE id = 2").rows.single()[0])
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { byKey.execute(listOf(SqlValue.Key("WrongModel", key), SqlValue.Null)) }.code)
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { byKey.execute(listOf(SqlValue.Text("bad"), SqlValue.Null)) }.code)
        }
        withSql { sql ->
            assertEquals(3, sql.query("SELECT id FROM items WHERE id > -1").rows.size)
            assertEquals(3, sql.query("SELECT id FROM items WHERE id < 18446744073709551616").rows.size)
            assertEquals(1, sql.query("SELECT id FROM items WHERE id > 1.5 AND id < 3").rows.size)
            assertEquals(3, sql.query("SELECT id FROM items WHERE id = 1 OR category IS NOT NULL").rows.size)
        }
    }

    @Test fun rowDependentInQueriesAndNullHashJoins() = sqlTest { withSql { sql ->
        assertEquals(listOf(SqlValue.UInt64(2u)), sql.query("SELECT id FROM items WHERE id IN (VALUES (2), (NULL))").rows.map { it[0] })
        assertTrue(sql.query("SELECT id FROM items WHERE id NOT IN (VALUES (2), (NULL))").rows.isEmpty())
        val rows = sql.query("SELECT a.column1, b.column1 FROM (VALUES (1), (2), (NULL)) a LEFT JOIN (VALUES (1), (1), (NULL)) b ON a.column1 = b.column1 ORDER BY 1 NULLS LAST").rows
        assertEquals(4, rows.size)
        assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(1), SqlValue.Null, SqlValue.Null), rows.map { it[1] })
        assertEquals(3, sql.query("SELECT a.column1 FROM (VALUES (1), (2)) a JOIN (VALUES (2), (3)) b ON a.column1 < b.column1").rows.size)
    } }

    @Test fun composedJoinPagesMatchIndependentSqlNullAndOrderingRules() = sqlTest { withSql { sql ->
        data class Input(val id: Int, val group: Int?, val part: Int?, val score: Int?)
        val left = listOf(Input(1, 1, 1, 0), Input(2, 1, null, 2), Input(3, 1, 2, 4),
            Input(4, null, 1, 0), Input(5, 2, 1, 3), Input(6, 1, 1, 5))
        val right = listOf(Input(10, 1, 1, 4), Input(11, 1, 1, 4), Input(12, 1, 1, 6),
            Input(13, 1, null, 9), Input(14, 1, 2, null), Input(15, 2, 1, 2))
        val ranks = listOf(Input(21, 10, 1, 1), Input(22, 10, 1, 1), Input(23, 11, 2, 2),
            Input(24, 12, 1, null), Input(25, null, 1, 3))
        fun asValues(inputs: List<Input>) = inputs.joinToString { "(${it.id}, ${it.group}, ${it.part}, ${it.score})" }
        fun same(a: Int?, b: Int?) = a != null && b != null && a == b
        val reference = left.flatMap { a ->
            val matching = right.filter { b -> same(a.group, b.group) && same(a.part, b.part) &&
                b.score != null && b.score > requireNotNull(a.score) }
            val first: List<Input?> = if (matching.isEmpty()) listOf(null) else matching
            first.flatMap { b ->
                val assigned = ranks.filter { c -> same(b?.id, c.group) && same(a.part, c.part) }
                val second: List<Input?> = if (assigned.isEmpty()) listOf(null) else assigned
                second.map { c -> Triple(a, b, c) }
            }
        }.filter { (_, b, _) -> b == null || requireNotNull(b.score) >= 4 }

        val first = "a.column2 = b.column2 AND a.column3 = b.column3 AND b.column4 > a.column4"
        val second = "b.column1 = c.column2 AND a.column3 = c.column3"
        for (nullsFirst in listOf(false, true)) for (offset in listOf(0, 1, 4, 20)) {
            val order = if (nullsFirst) "FIRST" else "LAST"
            val sorted = reference.sortedWith(compareBy<Triple<Input, Input?, Input?>> {
                it.third?.score ?: if (nullsFirst) Int.MIN_VALUE else Int.MAX_VALUE
            }.thenByDescending { it.first.id }.thenBy { it.second?.id }.thenBy { it.third?.id })
            val expected = sorted.drop(offset).take(4).map { (a, b, c) ->
                listOf(a.id.toString(), b?.id?.toString() ?: "NULL", c?.id?.toString() ?: "NULL")
            }
            for (forceLocal in listOf(false, true)) {
                fun condition(value: String) = if (forceLocal) "CASE WHEN $value THEN TRUE ELSE FALSE END" else value
                val query = "SELECT a.column1, b.column1, c.column1 FROM (VALUES ${asValues(left)}) a " +
                    "LEFT JOIN (VALUES ${asValues(right)}) b ON ${condition(first)} " +
                    "LEFT JOIN (VALUES ${asValues(ranks)}) c ON ${condition(second)} " +
                    "WHERE b.column1 IS NULL OR b.column4 >= 4 " +
                    "ORDER BY c.column4 ASC NULLS $order, a.column1 DESC, b.column1, c.column1 LIMIT 4 OFFSET $offset"
                assertEquals(expected, sql.query(query).rows.map { row -> row.values.map(SqlValue::display) }, query)
            }
        }
    } }

    @Test fun nativeKeyFilterOrderAndLimitAgreeWithLocalEvaluation() = sqlTest { withSql { sql ->
        for (ascending in listOf(false, true)) for (offset in 0..4) {
            val direction = if (ascending) "ASC" else "DESC"
            val expected = (if (ascending) listOf(1, 3) else listOf(3, 1)).drop(offset).take(1)
            val native = "SELECT id FROM items WHERE id >= 1 AND id <> 2 ORDER BY __key $direction LIMIT 1 OFFSET $offset"
            val local = "SELECT id FROM items WHERE CASE WHEN id >= 1 AND id <> 2 THEN TRUE ELSE FALSE END " +
                "ORDER BY id + 0 $direction LIMIT 1 OFFSET $offset"
            assertTrue(sql.prepare(native).explainPlan().operators.none { it.operation == "TOP_N" })
            assertTrue(sql.prepare(local).explainPlan().operators.any { it.operation == "TOP_N" })
            for (query in listOf(native, local)) {
                assertEquals(expected.map(Int::toString), sql.query(query).rows.map { it[0].display() })
            }
        }
    } }

    @Test fun sparseCompoundIndexCannotOverrideCompleteScalarOrder() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlOrderingModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = false, pageSize = 1))
            sql.execute("INSERT INTO SqlOrderingModel (rank, detail) VALUES (2, 20)")
            sql.execute("INSERT INTO SqlOrderingModel (rank) VALUES (1)")

            for (ascending in listOf(true, false)) {
                val direction = if (ascending) "ASC" else "DESC"
                val expected = if (ascending) listOf(SqlValue.Int64(1), SqlValue.Int64(2)) else listOf(SqlValue.Int64(2), SqlValue.Int64(1))
                val ranks = sql.prepare("SELECT rank FROM SqlOrderingModel WHERE rank IS NOT NULL ORDER BY rank $direction").execute()
                assertEquals(expected, ranks.rows.toList().map { it[0] })
                val access = ranks.awaitCompletion().accesses.single()
                assertEquals(SqlAccessPath.INDEX_SCAN, access.path)
                assertEquals(SqlOrderingModel.rank.ref().referenceStorageByteArray.toString(), access.index)
            }

            val details = sql.prepare("SELECT detail FROM SqlOrderingModel WHERE detail IS NOT NULL ORDER BY detail").execute()
            assertEquals(listOf(SqlValue.Int64(20)), details.rows.toList().map { it[0] })
            assertEquals(SqlAccessPath.INDEX_SCAN, details.awaitCompletion().accesses.single().path)

            val pinned = sql.prepare("SELECT rank FROM SqlOrderingModel WHERE rank IS NOT NULL AND detail = ? ORDER BY rank")
            assertTrue(pinned.explainPlan().operators.any { it.operation == "SORT" })
            val filtered = pinned.execute(listOf(SqlValue.Int64(20)))
            assertEquals(listOf(SqlValue.Int64(2)), filtered.rows.toList().map { it[0] })
            assertEquals(SqlOrderingModel.detail.ref().referenceStorageByteArray.toString(), filtered.awaitCompletion().accesses.single().index)
        } finally {
            store.close()
        }
    }

    @Test fun ctesAreMaterializedOnceAndUnusedRelationsDoNotRead() = sqlTest { withSql { sql ->
        val execution = sql.prepare("WITH x AS (SELECT id FROM items), unused AS (SELECT id FROM items) SELECT COUNT(*) FROM x a CROSS JOIN x b").execute()
        assertEquals(SqlValue.Int64(9), execution.rows.toList().single()[0])
        // This store finishes a full one-row cursor page with an empty continuation request.
        assertEquals(4, execution.awaitCompletion().storeRequests)
        assertEquals(3L, execution.awaitCompletion().fetchedRows)
    } }

    @Test fun parametersPropagateThroughDerivedRelationsBeforeReading() = sqlTest { withSql { sql ->
        val prepared = sql.prepare("WITH x(n) AS (VALUES (?)) SELECT n + 1 FROM x")
        assertEquals(SqlType.DECIMAL, prepared.parameters.single().type)
        assertEquals(SqlValue.Exact(Decimal.parse("3")), prepared.execute(listOf(SqlValue.Int64(2))).rows.toList().single()[0])
        assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { prepared.execute(listOf(SqlValue.Text("wrong"))) }.code)
        val key = SqlTestModel.key(SqlTestModel.create { id with 2uL })
        val throughCte = sql.prepare("WITH wanted(k) AS (VALUES (?)) SELECT i.id FROM items i CROSS JOIN wanted w WHERE i.__key = w.k")
        assertEquals(SqlValue.UInt64(2u), throughCte.execute(listOf(SqlValue.Text(key.toString()))).rows.toList().single()[0])
        assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { throughCte.execute(listOf(SqlValue.Key("wrong", key))) }.code)
    } }

    @Test fun quotedDerivedNamesRemainDistinct() = sqlTest { withSql { sql ->
        assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(2)), sql.query("SELECT d.\"A\", d.a FROM (SELECT 1 AS \"A\", 2 AS a) d").rows.single().values)
        assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> { sql.prepare("SELECT a FROM (SELECT 1 AS \"A\") d") }.code)
    } }

    @Test fun exactRemaindersScaledProductsAndScientificFloatCasts() = sqlTest { withSql { sql ->
        val result = sql.query("SELECT 7.5 % 2, -7.5 % 2, 0.123456789012345678 * 0.1, CAST(1e20 AS DECIMAL), CAST(1e-7 AS DECIMAL)")
        assertEquals(listOf("1.5", "-1.5", "0.012345678901234568", "100000000000000000000", "0.0000001"), result.rows.single().values.map { (it as SqlValue.Exact).value.toString() })
    } }

    @Test fun planDepthAndRetainedSubqueriesHaveExplicitLimits() = sqlTest {
        withSql { sql ->
            val chain = (0..70).joinToString(", ") { if (it == 0) "x0 AS (SELECT 1 AS n)" else "x$it AS (SELECT n FROM x${it - 1})" }
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.prepare("WITH $chain SELECT * FROM x70") }.code)
        }
        withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = 600)) { sql ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.query("WITH x AS (VALUES ('one'), ('two'), ('three')) SELECT * FROM x") }.code)
        }
    }

    @Test fun constantPreflightPreservesShortCircuitBranches() = sqlTest { withSql { sql ->
        assertEquals(listOf(SqlValue.Exact(Decimal.parse("1")), SqlValue.Exact(Decimal.parse("1")), SqlValue.Bool(true)),
            sql.query("SELECT CASE WHEN TRUE THEN 1 ELSE 1 / 0 END, COALESCE(1, 1 / 0), TRUE OR (1 / 0 = 0)").rows.single().values)
        val empty = sql.prepare("SELECT id FROM items WHERE FALSE AND 1 / 0 = 0").execute()
        assertTrue(empty.rows.toList().isEmpty())
        assertEquals(0, empty.awaitCompletion().storeRequests)
    } }

    @Test fun textOperationsRespectCodePointBoundariesAndEscapes() = sqlTest { withSql { sql ->
        val result = sql.query(
            "SELECT CHAR_LENGTH('a😀b'), SUBSTRING('a😀b', 2, 1), SUBSTR('😀bc', 0, 3), " +
                "SUBSTR('😀bc', -2, 2), SUBSTR('a😀b', 2, 9223372036854775807), SUBSTR('😀b', 3)"
        )
        assertEquals(
            listOf(SqlValue.Int64(3), SqlValue.Text("😀"), SqlValue.Text("😀b"), SqlValue.Text(""), SqlValue.Text("😀b"), SqlValue.Text("")),
            result.rows.single().values
        )
        val like = sql.prepare("SELECT ? LIKE ? ESCAPE '💡'")
        suspend fun matches(text: String, pattern: String): SqlValue =
            like.execute(listOf(SqlValue.Text(text), SqlValue.Text(pattern))).rows.toList().single()[0]
        assertEquals(SqlValue.Bool(true), matches("", "%%"))
        assertEquals(SqlValue.Bool(true), matches("😀", "_"))
        assertEquals(SqlValue.Bool(false), matches("😀", "__"))
        assertEquals(SqlValue.Bool(true), matches("a😀b😀c", "%😀_"))
        assertEquals(SqlValue.Bool(false), matches("a😀b😀c", "%😀😀_"))
        assertEquals(SqlValue.Bool(true), matches("%_💡", "💡%💡_💡💡"))
        assertEquals(SqlValue.Bool(false), matches("x", "💡_"))
        assertEquals(SqlErrorCode.TYPE, assertFailsWith<SqlException> { matches("", "x💡") }.code)
    } }

    @Test fun likeMatchesEveryShortPatternAgainstARecursiveReference() = sqlTest { withSql { sql ->
        // The reference treats 'b' as one symbol. SQL receives a surrogate pair in its place.
        fun words(alphabet: String, depth: Int): List<String> = if (depth == 0) listOf("") else
            listOf("") + words(alphabet, depth - 1).flatMap { prefix -> alphabet.map { prefix + it } }
        fun matches(value: String, pattern: String): Boolean = when (pattern.firstOrNull()) {
            null -> value.isEmpty()
            '%' -> matches(value, pattern.drop(1)) || value.isNotEmpty() && matches(value.drop(1), pattern)
            else -> value.isNotEmpty() && (pattern.first() == '_' || pattern.first() == value.first()) &&
                matches(value.drop(1), pattern.drop(1))
        }
        fun literals(words: List<String>) = words.joinToString { "('${it.replace("b", "😀")}')" }
        val inputs = words("ab", 3)
        val patterns = words("ab_%", 3)
        val result = sql.query(
            "SELECT x.column1, p.column1, x.column1 LIKE p.column1 " +
                "FROM (VALUES ${literals(inputs)}) x CROSS JOIN (VALUES ${literals(patterns)}) p"
        )
        assertEquals(inputs.size * patterns.size, result.rows.size)
        for (row in result.rows) {
            val input = (row[0] as SqlValue.Text).value.replace("😀", "b")
            val pattern = (row[1] as SqlValue.Text).value.replace("😀", "b")
            assertEquals(SqlValue.Bool(matches(input, pattern)), row[2], "'$input' LIKE '$pattern'")
        }
    } }

    @Test fun textInputDoesNotRequireABufferPerCharacter() = sqlTest {
        val text = "😀" + "a".repeat(12_000) + "b"
        withSql(SqlOptions(maxBufferedBytes = 32_000)) { sql ->
            val row = sql.query("SELECT ? LIKE '_%b', SUBSTR(?, 1, 2)", List(2) { SqlValue.Text(text) }).rows.single()
            assertEquals(listOf(SqlValue.Bool(true), SqlValue.Text("😀a")), row.values)
        }
        withSql(SqlOptions(maxExpressionSteps = 128)) { sql ->
            val row = sql.query("SELECT ? LIKE '😀a%', SUBSTR(?, 1, 2)", List(2) { SqlValue.Text(text) }).rows.single()
            assertEquals(listOf(SqlValue.Bool(true), SqlValue.Text("😀a")), row.values)
        }
    }

    @Test fun likeScratchBuffersAndParserDepthUseLimitErrors() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = 500)) { sql ->
            assertEquals(SqlValue.Bool(true), sql.query("SELECT '${"a".repeat(100)}' LIKE '%'").rows.single()[0])
            // Both scalars fit. The compiled pattern alone exceeds the workspace budget.
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.query("SELECT 'a' LIKE '${"a".repeat(140)}'") }.code)
        }
        withSql { sql ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.prepare("SELECT ${"(".repeat(100)}1${")".repeat(100)}") }.code)
        }
    }
}
