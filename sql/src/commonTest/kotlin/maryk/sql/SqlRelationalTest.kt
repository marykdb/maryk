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

    @Test fun likeScratchBuffersAndParserDepthUseLimitErrors() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, maxBufferedBytes = 500)) { sql ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.query("SELECT '${"a".repeat(100)}' LIKE '%'") }.code)
        }
        withSql { sql ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.prepare("SELECT ${"(".repeat(100)}1${")".repeat(100)}") }.code)
        }
    }
}
