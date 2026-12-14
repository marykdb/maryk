package maryk.sql

import maryk.core.properties.IsPropertyContext
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.IsUsableInMapValue
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.requests.add
import maryk.test.models.TestMarykModel
import maryk.datastore.shared.IsDataStore
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import maryk.core.query.responses.TransactionStatus
import kotlin.random.Random
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import maryk.core.query.responses.AtomicStatus

private object UpsertFieldModel : RootDataModel<UpsertFieldModel>(keyDefinition = { UpsertFieldModel.id.ref() }) {
    val id by number(1u, UInt64, final = true)
    val excluded by number(2u, UInt64)
}

private object CorrelatedOrder : RootDataModel<CorrelatedOrder>(indexes = { listOf(CorrelatedOrder.rank.ref()) }) {
    val id by number(index = 1u, type = SInt32)
    val rank by number(index = 2u, type = SInt32, required = false)
}

class SqlMaturityTest {
    @Test
    fun exactIntegerKeysAndBufferChargesMatchTheFullDecimalRepresentation() {
        val budget = SqlBudget(SqlOptions())
        for (text in listOf("0", "-1", "99", "-100", "123.00", "0.001",
            "-9223372036854775808", "9223372036854775807", "-9223372036854775809",
            "9223372036854775808", "18446744073709551615", "18446744073709551616")) {
            val value = SqlValue.Exact(Decimal.parse(text))
            assertEquals(32L + 2L * text.length, valueBytes(budget.checkValue(value)))
            assertEquals(text.toLongOrNull(), value.value.compactInteger())
            text.toLongOrNull()?.let { assertEquals(sqlKey(SqlValue.Int64(it)), sqlKey(value)) }
            text.toULongOrNull()?.let { assertEquals(sqlKey(SqlValue.UInt64(it)), sqlKey(value)) }
        }
        assertEquals(sqlKey(SqlValue.Int64(123)), sqlKey(SqlValue.Exact(Decimal.parse("123.00"))))
        val oversized = SqlValue.Exact(Decimal.parse("9".repeat(MAX_NUMERIC_DIGITS + 1)))
        assertFailsWith<SqlLimitException> { budget.checkValue(oversized) }
    }

    @Test
    fun orderingByAnOuterColumnKeepsInnerRowsWithMissingIndexedValues() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to CorrelatedOrder))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            sql.execute("INSERT INTO CorrelatedOrder (id, rank) VALUES (1, 1), (2, NULL)")
            val query = """
                SELECT (SELECT i.id FROM CorrelatedOrder i
                    WHERE i.id <> o.id AND o.rank IS NOT NULL ORDER BY o.rank)
                FROM CorrelatedOrder o WHERE o.id = 1
            """.trimIndent()
            assertEquals(SqlValue.Int64(2), sql.query(query).rows.single()[0])
        } finally { store.close() }
    }

    @Test
    fun topNAndSimpleAggregatesUseBoundedStateAcrossPages() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            for (i in 1..200) store.execute(SqlTestModel.add(SqlTestModel.create(setDefaults = false) {
                id with i.toULong()
                category with if (i % 2 == 0) "even" else "odd"
                amount with Decimal.parse("$i.00")
            }))
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 7, maxBufferedBytes = 4096))
            assertEquals(listOf(197uL, 196uL, 195uL), sql.query("SELECT id FROM SqlTestModel ORDER BY id DESC LIMIT 3 OFFSET 3").rows.map { (it[0] as SqlValue.UInt64).value })
            val aggregate = sql.query("SELECT COUNT(*), SUM(amount), AVG(amount), MIN(amount), MAX(amount) FROM SqlTestModel").rows.single()
            assertEquals(SqlValue.Int64(200), aggregate[0])
            assertEquals("20100.00", aggregate[1].display())
            assertEquals("100.500000", aggregate[2].display())
            assertEquals("20101.00", sql.query("SELECT SUM(amount) + 1 FROM SqlTestModel").rows.single()[0].display())
            assertEquals(listOf(100L, 100L), sql.query("SELECT COUNT(*) FROM SqlTestModel GROUP BY category HAVING COUNT(*) >= 100").rows.map { (it[0] as SqlValue.Int64).value })
            assertEquals(listOf(100L, 100L), sql.query("SELECT category, COUNT(*) FROM SqlTestModel GROUP BY category ORDER BY category").rows.map { (it[1] as SqlValue.Int64).value })
        } finally { store.close() }
    }

    @Test
    fun sortKeepsTiesStableAndUsesAtMostOneScratchBuffer() = sqlTest {
        for (size in listOf(0, 1, 2, 3, 7, 8, 9, 23, 36, 101, 256, 511)) {
            val ordered = List(size) { it }
            val descending = ordered.reversed()
            val ties = descending.map { it / 3 }
            val mixed = ordered.map { (it * 29 + it / 5) % 17 }
            for (keys in listOf(ordered, descending, ties, mixed)) {
                val monotone = keys === ordered || keys === descending
                val budget = SqlBudget(SqlOptions(
                    maxBufferedBytes = if (monotone) 1L else size * 8L + 1,
                    maxExpressionSteps = if (monotone) size + 1L else 100_000L,
                ))
                val indices = keys.indices.toMutableList()
                sqlStableSort(indices, budget) { a, b -> keys[a].compareTo(keys[b]) }
                assertEquals(keys.indices.sortedBy { keys[it] }, indices)
                assertEquals(0L, budget.retainedBytes)
            }
        }
    }

    @Test
    fun scalarCallsKeepNullAndErrorEvaluationOrderAndDecimalPrecision() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val row = sql.query(
                "SELECT NULLIF(1, NULL), SUBSTRING('abc', 1, NULL), ROUND(1, NULL), " +
                    "CAST(-0.02 AS DECIMAL(2, 2)), CAST(CAST(42 AS UINT64) AS BIGINT), CONCAT('a', 'b', 'c', 'd')"
            ).rows.single()
            assertEquals(listOf("1", "NULL", "NULL", "-0.02", "42", "abcd"), row.values.map { it.display() })
            for (expression in listOf("SUBSTRING(NULL, 1, 1 / 0)", "ROUND(NULL, 1 / 0)", "CONCAT(NULL, CAST(1 / 0 AS TEXT))")) {
                assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { sql.query("SELECT $expression") }.code)
            }
            assertFailsWith<SqlException> { sql.query("SELECT CAST(99.995 AS DECIMAL(4, 2))") }
            assertFailsWith<SqlException> { sql.query("SELECT CAST(-1 AS UINT64)") }
        } finally { store.close() }
    }

    @Test
    fun topNPreservesStableTiesAndNullOrdering() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val text = "SELECT column1, column2 FROM (VALUES (1, NULL), (2, 4), (3, 4), (4, 1), (5, NULL)) v ORDER BY column2 DESC NULLS LAST LIMIT 3"
            assertEquals(listOf("2", "3", "4"), sql.query(text).rows.map { it[0].display() })
            assertEquals(SqlValue.Null, sql.query("SELECT SUM(column1) FROM (VALUES (NULL)) v").rows.single()[0])
        } finally { store.close() }
    }
    @Test
    fun upsertExpressionsPreparedWritesAndMetadataShareTheModelContract() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            val prepared = sql.prepareMutation("INSERT INTO SqlTestModel (id, amount) VALUES (?, ?)")
            assertEquals(2, prepared.parameters.size)
            assertEquals(AtomicStatus.Committed, prepared.execute(listOf(SqlValue.UInt64(1u), SqlValue.Exact(Decimal.parse("3.00")))).response.status)
            assertEquals(SqlErrorCode.UNSUPPORTED, assertFailsWith<SqlException> { sql.prepareMutation("INSERT INTO SqlTestModel (id, amount) VALUES (1, 7) ON CONFLICT (id) DO UPDATE SET amount = excluded.__version") }.code)
            val changed = sql.execute("INSERT INTO SqlTestModel (id, amount) VALUES (1, 7) ON CONFLICT (id) DO UPDATE SET amount = amount + excluded.amount RETURNING amount * 2 AS doubled, __version")
            assertEquals("20.00", changed.returning.single().rows.single()[0].display())
            assertEquals(0, sql.execute("INSERT INTO SqlTestModel (id) VALUES (1), (2), (2) ON CONFLICT (id) DO NOTHING").affectedRows - 1)
            assertEquals(2, sql.query("SELECT id FROM SqlTestModel").rows.size)
            assertEquals("SqlTestModel", sql.query("SELECT table_name FROM information_schema.tables").rows.single()[0].display())
            assertEquals(7, sql.query("SELECT column_name FROM information_schema.columns").rows.size)
            assertEquals(1, sql.query("SELECT encoding FROM information_schema.indexes WHERE is_primary").rows.size)
            assertFailsWith<SqlException> { sql.execute("INSERT INTO SqlTestModel (id) VALUES (9) ON CONFLICT (category) DO NOTHING") }
            assertEquals(2, sql.query("SELECT id FROM SqlTestModel").rows.size)
        } finally { store.close() }
    }

    @Test
    fun preparedUpsertUsesTheSameTargetAndExcludedFieldsAsDirectExecution() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            sql.execute("INSERT INTO SqlTestModel (id, amount, category) VALUES (1, 3, 'stored'), (2, 3, 'stored')")
            val statement = """
                INSERT INTO SqlTestModel (id, amount, category) VALUES (?, 7, 'incoming')
                ON CONFLICT (id) DO UPDATE SET amount = amount + excluded.amount,
                    category = SqlTestModel.category, note = ?
                RETURNING amount, category, note
            """.trimIndent()
            val note = SqlValue.Text("updated")
            val direct = sql.execute(statement, listOf(SqlValue.UInt64(1u), note))
            val prepared = sql.prepareMutation(statement)
            assertEquals(listOf(SqlType.UINT64, SqlType.TEXT), prepared.parameters.map { it.type })
            val result = prepared.execute(listOf(SqlValue.UInt64(2u), note))
            val expected = listOf(SqlValue.Exact(Decimal.parse("10.00")), SqlValue.Text("stored"), note)
            assertEquals(expected, direct.returning.single().rows.single().values)
            assertEquals(expected, result.returning.single().rows.single().values)
            assertEquals(listOf(expected, expected),
                sql.query("SELECT amount, category, note FROM SqlTestModel ORDER BY id").rows.map { it.values })
            assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException> {
                sql.prepare("SELECT amount FROM SqlTestModel a CROSS JOIN SqlTestModel b")
            }.code)
        } finally { store.close() }
    }

    @Test
    fun upsertDistinguishesTheExcludedQualifierFromAStoredFieldNamedExcluded() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to UpsertFieldModel))
        try {
            val sql = MarykSql.create(store)
            sql.execute("INSERT INTO UpsertFieldModel (id, excluded) VALUES (1, 3), (2, 3)")
            val statement = """
                INSERT INTO UpsertFieldModel (id, excluded) VALUES (?, 7)
                ON CONFLICT (id) DO UPDATE SET excluded = excluded + excluded.excluded RETURNING excluded
            """.trimIndent()
            val direct = sql.execute(statement, listOf(SqlValue.UInt64(1u)))
            val prepared = sql.prepareMutation(statement).execute(listOf(SqlValue.UInt64(2u)))
            assertEquals(SqlValue.UInt64(10u), direct.returning.single().rows.single()[0])
            assertEquals(SqlValue.UInt64(10u), prepared.returning.single().rows.single()[0])
        } finally { store.close() }
    }

    @Test
    fun preparedUpsertReusesOnlyBindingsAndAcceptsExactNumericParameters() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to UpsertFieldModel))
        try {
            val sql = MarykSql.create(store)
            val statement = sql.prepareMutation(
                "INSERT INTO UpsertFieldModel (id, excluded) VALUES (?, ?) " +
                    "ON CONFLICT (id) DO UPDATE SET excluded = ? RETURNING excluded, __version, __version AS copy"
            )
            for (i in 1L..4L) {
                val result = statement.execute(listOf(SqlValue.Int64(1), SqlValue.Int64(10), SqlValue.Int64(i)))
                val row = result.returning.single().rows.single()
                assertEquals(SqlValue.UInt64(if (i == 1L) 10uL else i.toULong()), row[0])
                assertEquals(row[1], row[2])
            }
        } finally { store.close() }
    }

    @Test
    fun upsertBindsConflictAssignmentsBeforeAnyWrite() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            sql.execute("INSERT INTO SqlTestModel (id, amount) VALUES (1, 3)")
            val invalidAssignments = listOf(
                "unknownColumn = 7" to SqlErrorCode.BINDING,
                "amount = unknownColumn" to SqlErrorCode.BINDING,
                "amount = excluded.unknownColumn" to SqlErrorCode.BINDING,
                "amount = TRUE + excluded.amount" to SqlErrorCode.BINDING,
                "amount = TRUE" to SqlErrorCode.TYPE,
            )
            for (id in listOf(1, 2)) {
                for ((assignment, code) in invalidAssignments) {
                    val statement = "INSERT INTO SqlTestModel (id, amount) VALUES ($id, 7) ON CONFLICT (id) DO UPDATE SET $assignment"
                    assertEquals(code, assertFailsWith<SqlException> { sql.prepareMutation(statement) }.code)
                    assertEquals(code, assertFailsWith<SqlException> { sql.execute(statement) }.code)
                    val scoped = sql.transaction { tx ->
                        assertEquals(code, assertFailsWith<SqlException> { tx.execute(statement) }.code)
                    }
                    assertEquals(TransactionStatus.Committed, scoped.commit.status)
                }
            }
            val parameterized = "INSERT INTO SqlTestModel (id, amount) VALUES (2, 7) ON CONFLICT (id) DO UPDATE SET amount = ?"
            val wrongType = listOf(SqlValue.Text("not numeric"))
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { sql.execute(parameterized, wrongType) }.code)
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { sql.prepareMutation(parameterized).execute(wrongType) }.code)
            assertEquals(SqlValue.Exact(Decimal.parse("3.00")), sql.query("SELECT amount FROM SqlTestModel WHERE id = 1").rows.single()[0])
            assertTrue(sql.query("SELECT id FROM SqlTestModel WHERE id = 2").rows.isEmpty())
        } finally { store.close() }
    }

    @Test
    fun upsertOnlyEvaluatesConflictAssignmentsWhenAConflictOccurs() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val statement = "INSERT INTO SqlTestModel (id, amount) VALUES (?, 7) ON CONFLICT (id) DO UPDATE SET amount = excluded.amount / 0"
            val prepared = sql.prepareMutation(statement)
            val directParameters = listOf(SqlValue.UInt64(1u))
            val preparedParameters = listOf(SqlValue.UInt64(2u))
            assertEquals(1, sql.execute(statement, directParameters).affectedRows)
            assertEquals(1, prepared.execute(preparedParameters).affectedRows)
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { sql.execute(statement, directParameters) }.code)
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { prepared.execute(preparedParameters) }.code)
            for (parameters in listOf(directParameters, preparedParameters)) {
                assertEquals(SqlValue.Exact(Decimal.parse("7.00")), sql.query("SELECT amount FROM SqlTestModel WHERE id = ?", parameters).rows.single()[0])
            }
        } finally { store.close() }
    }

    @Test
    fun upsertFindsSoftDeletedPrimaryKeysWithoutRestoringThem() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            sql.execute("INSERT INTO SqlTestModel (id, category) VALUES (1, 'before')")
            sql.execute("DELETE FROM SqlTestModel WHERE id = 1")
            val includeDeleted = SqlReadOptions(filterSoftDeleted = false)
            val before = sql.query("SELECT __version, category FROM SqlTestModel WHERE id = 1", readOptions = includeDeleted).rows.single()
            for (target in listOf("id", "__key")) {
                val skipped = sql.execute("INSERT INTO SqlTestModel (id, category) VALUES (1, 'ignored') ON CONFLICT ($target) DO NOTHING")
                assertEquals(AtomicStatus.Committed, skipped.response.status)
                assertEquals(0, skipped.affectedRows)
                assertEquals(before.values, sql.query("SELECT __version, category FROM SqlTestModel WHERE id = 1", readOptions = includeDeleted).rows.single().values)
            }
            val updated = sql.execute("INSERT INTO SqlTestModel (id, category) VALUES (1, 'updated') ON CONFLICT (id) DO UPDATE SET category = excluded.category RETURNING __version, category")
            assertEquals(AtomicStatus.Committed, updated.response.status)
            assertEquals(1, updated.affectedRows)
            assertEquals(updated.returning.single().rows.single().values,
                sql.query("SELECT __version, category FROM SqlTestModel WHERE id = 1", readOptions = includeDeleted).rows.single().values)
            assertTrue(sql.query("SELECT id FROM SqlTestModel WHERE id = 1").rows.isEmpty())
        } finally { store.close() }
    }

    @Test
    fun windowsRespectPartitionsPeersOffsetsFramesAndFinalPagination() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val source = "(VALUES (1, 'a', 2), (2, 'a', 2), (3, 'a', 5), (4, 'b', 7)) v"
            val rows = sql.query("SELECT column1, ROW_NUMBER() OVER (PARTITION BY column2 ORDER BY column3), RANK() OVER (PARTITION BY column2 ORDER BY column3), DENSE_RANK() OVER (PARTITION BY column2 ORDER BY column3), SUM(column3) OVER (PARTITION BY column2 ORDER BY column3), SUM(column3) OVER (PARTITION BY column2 ORDER BY column3 ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW), LAG(column3, 1, 0) OVER (PARTITION BY column2 ORDER BY column1), LEAD(column3) OVER (PARTITION BY column2 ORDER BY column1) FROM $source ORDER BY column1").rows
            assertEquals(listOf("1", "2", "3", "1"), rows.map { it[1].display() })
            assertEquals(listOf("1", "1", "3", "1"), rows.map { it[2].display() })
            assertEquals(listOf("1", "1", "2", "1"), rows.map { it[3].display() })
            assertEquals(listOf("4", "4", "9", "7"), rows.map { it[4].display() })
            assertEquals(listOf("2", "4", "9", "7"), rows.map { it[5].display() })
            assertEquals(listOf("0", "2", "2", "0"), rows.map { it[6].display() })
            assertEquals(listOf("2", "5", "NULL", "NULL"), rows.map { it[7].display() })
            assertEquals("4", sql.query("SELECT ROW_NUMBER() OVER () FROM $source ORDER BY column1 DESC LIMIT 1").rows.single()[0].display())
            assertEquals("4", sql.query("SELECT COUNT(*) OVER () FROM $source LIMIT 1").rows.single()[0].display())
            assertFailsWith<SqlException> { sql.prepare("SELECT 1 FROM $source WHERE ROW_NUMBER() OVER () = 1") }
            assertFailsWith<SqlException> { sql.query("SELECT LAG(column1, -1) OVER () FROM $source") }
        } finally { store.close() }
    }

    @Test
    fun boundedWindowsHandleEmptyFramesPeersDirectionAndNamedScopes() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val source = "(VALUES (1), (2), (2), (5), (NULL)) v"
            val rows = sql.query("SELECT column1, SUM(column1) OVER w, FIRST_VALUE(column1) OVER w, LAST_VALUE(column1) OVER w, NTH_VALUE(column1, 2) OVER w FROM $source WINDOW w AS (ORDER BY column1 NULLS LAST ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING) ORDER BY column1 NULLS LAST").rows
            assertEquals(listOf("3", "5", "9", "7", "5"), rows.map { it[1].display() })
            assertEquals(listOf("1", "1", "2", "2", "5"), rows.map { it[2].display() })
            assertEquals(listOf("2", "2", "5", "NULL", "NULL"), rows.map { it[3].display() })
            assertEquals(listOf("2", "2", "2", "5", "NULL"), rows.map { it[4].display() })
            assertEquals(listOf("1", "3", "3", "1", "1"), sql.query("SELECT COUNT(*) OVER (ORDER BY column1 RANGE BETWEEN 1 PRECEDING AND CURRENT ROW) FROM $source ORDER BY column1 NULLS LAST").rows.map { it[0].display() })
            assertEquals(listOf("1", "2", "2", "3", "1"), sql.query("SELECT COUNT(*) OVER (ORDER BY column1 DESC NULLS LAST RANGE BETWEEN 1 PRECEDING AND CURRENT ROW) FROM $source ORDER BY column1 DESC NULLS LAST").rows.map { it[0].display() })
            assertEquals(listOf("0", "0", "1", "1", "1"), sql.query("SELECT COUNT(*) OVER (ORDER BY column1 NULLS LAST ROWS BETWEEN 2 PRECEDING AND 2 PRECEDING) FROM $source ORDER BY column1 NULLS LAST").rows.map { it[0].display() })
            assertEquals(listOf("1", "1", "2", "2", "3"), sql.query("SELECT NTILE(3) OVER (ORDER BY column1 NULLS LAST) FROM $source ORDER BY column1 NULLS LAST").rows.map { it[0].display() })
            assertFailsWith<SqlException> { sql.prepare("SELECT COUNT(*) OVER missing FROM $source") }
            assertFailsWith<SqlException> { sql.prepare("SELECT COUNT(*) OVER w FROM $source WINDOW w AS (), w AS ()") }
            assertFailsWith<SqlException> { sql.prepare("SELECT COUNT(*) OVER (ORDER BY column1 ROWS BETWEEN CURRENT ROW AND 1 PRECEDING) FROM $source") }
            assertFailsWith<SqlException> { sql.query("SELECT COUNT(*) OVER (ROWS -1 PRECEDING) FROM $source") }
            assertFailsWith<SqlException> { sql.query("SELECT NTILE(0) OVER () FROM $source") }
        } finally { store.close() }
    }

    @Test
    fun wideIntegerWindowsAdvanceWithinALinearWorkBudget() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(maxExpressionSteps = 60_000))
            val values = List(256) { i -> if (i % 7 == 0) null else i % 23 - 11 }
            val source = values.mapIndexed { i, value -> "($i, CAST(${value ?: "NULL"} AS BIGINT))" }.joinToString()
            val rows = sql.query(
                "SELECT COUNT(column2) OVER w, SUM(column2) OVER w, AVG(column2) OVER w, " +
                    "MIN(column2) OVER w, MAX(column2) OVER w FROM (VALUES $source) v " +
                    "WINDOW w AS (ORDER BY column1 ROWS BETWEEN 80 PRECEDING AND 80 FOLLOWING) ORDER BY column1",
            ).rows
            assertEquals(values.size, rows.size)
            for ((i, row) in rows.withIndex()) {
                val frame = values.subList(maxOf(0, i - 80), minOf(values.size, i + 81)).filterNotNull()
                val sum = Decimal.parse(frame.sum().toString())
                assertEquals(listOf(
                    SqlValue.Int64(frame.size.toLong()), SqlValue.Exact(sum),
                    SqlValue.Exact(sum.divideRounded(Decimal.parse(frame.size.toString()), 6u)),
                    SqlValue.Int64(frame.min().toLong()), SqlValue.Int64(frame.max().toLong()),
                ), row.values)
            }
        } finally { store.close() }
    }

    @Test
    fun slidingDecimalWindowsKeepTheScaleOfTheCurrentFrame() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            suspend fun totals(source: String) = sql.query(
                "SELECT SUM(column2) OVER w, AVG(column2) OVER w FROM (VALUES $source) v " +
                    "WINDOW w AS (ORDER BY column1 ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) ORDER BY column1",
            ).rows.map { row -> row.values.map { (it as? SqlValue.Exact)?.value?.toString() } }
            assertEquals(listOf(
                listOf("1.23456789", "1.23456789"), listOf("3.23456789", "1.61728394"),
                listOf("2.00", "2.000000"), listOf(null, null), listOf("3.0", "3.000000"),
            ), totals("(1, 1.23456789), (2, 2.00), (3, NULL), (4, NULL), (5, 3.0)"))
            assertEquals(listOf(
                listOf("1.20", "1.200000"), listOf("3.20", "1.600000"),
                listOf("2.00", "2.000000"), listOf(null, null), listOf("3.00", "3.000000"),
            ), totals("(1, 1.20), (2, 2.00), (3, NULL), (4, NULL), (5, 3.00)"))
        } finally { store.close() }
    }

    @Test
    fun boundedWindowsMatchIndependentNullableFrameCalculations() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val random = Random(1313)
            repeat(20) {
                val values = List(12) { if (random.nextInt(4) == 0) null else random.nextInt(-10, 11) }
                val before = random.nextInt(5)
                val after = random.nextInt(5)
                val source = values.mapIndexed { index, value -> "($index, ${value ?: "NULL"})" }.joinToString(", ")
                val rows = sql.query("SELECT SUM(column2) OVER w, COUNT(column2) OVER w, MIN(column2) OVER w, MAX(column2) OVER w FROM (VALUES $source) v WINDOW w AS (ORDER BY column1 ROWS BETWEEN $before PRECEDING AND $after FOLLOWING) ORDER BY column1").rows
                for (index in values.indices) {
                    val members = values.subList(maxOf(0, index - before), minOf(values.size, index + after + 1)).filterNotNull()
                    assertEquals(if (members.isEmpty()) SqlValue.Null else SqlValue.Exact(Decimal.parse(members.sum().toString())), rows[index][0])
                    assertEquals(SqlValue.Int64(members.size.toLong()), rows[index][1])
                    assertEquals(members.minOrNull()?.toString() ?: "NULL", rows[index][2].display())
                    assertEquals(members.maxOrNull()?.toString() ?: "NULL", rows[index][3].display())
                }
            }
        } finally { store.close() }
    }

    @Test
    fun fractionalRangeWindowsMatchIndependentOrderedFilter() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            // Integer quarter-units make the oracle independent of SQL decimal arithmetic and rounding.
            val quarters = listOf(3, null, 0, -4, 3, 8, null, -4, 14)
            val source = quarters.mapIndexed { index, value -> "($index, ${value?.let { it / 4.0 } ?: "NULL"})" }.joinToString()
            fun bound(delta: Int) = when {
                delta < 0 -> "${-delta / 4.0} PRECEDING"
                delta > 0 -> "${delta / 4.0} FOLLOWING"
                else -> "CURRENT ROW"
            }
            for (ascending in listOf(true, false)) {
                val direction = if (ascending) 1 else -1
                for (nullsFirst in listOf(true, false)) {
                    val order = quarters.indices.sortedWith(
                        compareBy<Int> { if ((quarters[it] == null) == nullsFirst) 0 else 1 }
                            .thenBy { (quarters[it] ?: 0) * direction },
                    )
                    for ((lower, upper) in listOf(-3 to 4, 2 to 3, 0 to 0)) {
                        val rows = sql.query(
                            "SELECT COUNT(*) OVER w, FIRST_VALUE(column1) OVER w, LAST_VALUE(column1) OVER w, " +
                                "NTH_VALUE(column1, 2) OVER w FROM (VALUES $source) v WINDOW w AS " +
                                "(ORDER BY column2 ${if (ascending) "ASC" else "DESC"} NULLS ${if (nullsFirst) "FIRST" else "LAST"} " +
                                "RANGE BETWEEN ${bound(lower)} AND ${bound(upper)}) ORDER BY column1",
                        ).rows
                        for ((index, current) in quarters.withIndex()) {
                            val members = order.filter { candidate ->
                                val value = quarters[candidate]
                                if (current == null || value == null) current == value
                                else (value - current) * direction in lower..upper
                            }
                            fun indexValue(value: Int?) = value?.let { SqlValue.Int64(it.toLong()) } ?: SqlValue.Null
                            assertEquals(listOf(
                                SqlValue.Int64(members.size.toLong()), indexValue(members.firstOrNull()),
                                indexValue(members.lastOrNull()), indexValue(members.getOrNull(1)),
                            ), rows[index].values, "row $index, bounds $lower..$upper, order $direction, nullsFirst $nullsFirst")
                        }
                    }
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun floatingRangeOverflowHasAStructuredError() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val huge = "9".repeat(400)
            val failure = assertFailsWith<SqlException> { sql.query("SELECT COUNT(*) OVER (ORDER BY column1 RANGE $huge PRECEDING) FROM (VALUES (1.0e0)) v") }
            assertEquals(SqlErrorCode.ARITHMETIC, failure.code)
        } finally { store.close() }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun collectionSchemaDepthIsBoundedBeforeReadingValues() {
        var definition = StringDefinition() as IsUsableInMapValue<Any, IsPropertyContext>
        repeat(40) { definition = MapDefinition(keyDefinition = StringDefinition(), valueDefinition = definition) as IsUsableInMapValue<Any, IsPropertyContext> }
        assertEquals("collectionDepth", assertFailsWith<SqlLimitException> { collectionColumns(definition) }.limit)
    }

    @Test
    fun groupedQueriesValidateCorrelatedDependenciesAcrossSubqueryScopes() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val source = "(VALUES (1, 10), (1, 20)) v"
            val invalidQueries = listOf(
                "SELECT COUNT(*), (SELECT v.column2) FROM $source GROUP BY v.column1",
                "SELECT COUNT(*) FROM $source GROUP BY v.column1 HAVING EXISTS (SELECT 1 WHERE v.column2 = 10)",
                "SELECT COUNT(*) FROM $source GROUP BY v.column1 ORDER BY (SELECT v.column2)",
                "SELECT 10 IN (SELECT v.column2), COUNT(*) FROM $source GROUP BY v.column1",
                "SELECT (SELECT (SELECT v.column2)), COUNT(*) FROM $source GROUP BY v.column1",
                "SELECT (WITH c AS (SELECT v.column2 AS value) SELECT value FROM c), COUNT(*) FROM $source GROUP BY v.column1",
                "SELECT (SELECT v.column2 UNION SELECT v.column2), COUNT(*) FROM $source GROUP BY v.column1",
            )
            invalidQueries.forEach { query ->
                assertEquals(SqlErrorCode.BINDING, assertFailsWith<SqlException>(query) { sql.prepare(query) }.code)
            }
            assertEquals(
                listOf("2", "1", "3"),
                sql.query("SELECT COUNT(*), (SELECT (SELECT v.column1)), (SELECT 3) FROM $source GROUP BY v.column1").rows.single().values.map { it.display() },
            )
            assertEquals("1", sql.query("SELECT (WITH c AS (SELECT v.column1 AS value) SELECT value FROM c) FROM $source GROUP BY v.column1").rows.single()[0].display())
            assertEquals("2", sql.query("SELECT SUM((SELECT v.column1)) FROM $source").rows.single()[0].display())
        } finally { store.close() }
    }

    @Test
    fun correlatedCtesKeepTheEnclosingRow() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            assertEquals(listOf("1", "2"), sql.query("SELECT (WITH c AS (SELECT a.column1 AS value) SELECT value FROM c) FROM (VALUES (1), (2)) a").rows.map { it[0].display() })
        } finally { store.close() }
    }

    @Test
    fun correlatedSetOperandsDoNotCacheOtherRows() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            assertEquals(listOf("1", "2"), sql.query("SELECT (SELECT a.column1 UNION SELECT a.column1) FROM (VALUES (1), (2)) a").rows.map { it[0].display() })
            assertEquals(listOf(SqlValue.Bool(false), SqlValue.Bool(true)), sql.query("SELECT EXISTS (SELECT a.column1 INTERSECT SELECT 2) FROM (VALUES (1), (2)) a").rows.map { it[0] })
            assertEquals(listOf("1", "NULL"), sql.query("SELECT (SELECT a.column1 EXCEPT SELECT 2) FROM (VALUES (1), (2)) a").rows.map { it[0].display() })
        } finally { store.close() }
    }

    @Test
    fun correlatedQueriesRetainOuterProjectionsAndDoNotReuseOtherRowsResults() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val result = sql.query("SELECT a.column1, (SELECT COUNT(*) FROM (VALUES (1), (2), (2), (NULL)) b WHERE b.column1 = a.column1) FROM (VALUES (1), (2), (3), (NULL)) a ORDER BY a.column1 NULLS LAST")
            assertEquals(listOf("1", "2", "0", "0"), result.rows.map { it[1].display() })
            assertEquals(listOf("1", "2"), sql.query("SELECT a.column1 FROM (VALUES (1), (2), (3)) a WHERE EXISTS (SELECT 1 FROM (VALUES (1), (2)) b WHERE b.column1 = a.column1)").rows.map { it[0].display() })
            assertEquals(listOf("1", "2"), sql.query("SELECT a.column1 FROM (VALUES (1), (2), (3)) a WHERE a.column1 IN (SELECT b.column1 FROM (VALUES (1), (2)) b WHERE b.column1 = a.column1)").rows.map { it[0].display() })
            assertEquals("2", sql.query("SELECT (SELECT (SELECT x.column1) FROM (VALUES (2)) x) FROM (VALUES (1)) x").rows.single()[0].display())
            assertFailsWith<SqlException> { sql.prepare("SELECT (SELECT (SELECT x.column2) FROM (VALUES (2)) x) FROM (VALUES (1, 3)) x") }
            assertEquals("8", sql.query("SELECT (SELECT (SELECT a.column1)) FROM (VALUES (8)) a").rows.single()[0].display())
            assertFailsWith<SqlException> { sql.query("SELECT (SELECT b.column1 FROM (VALUES (1), (1)) b WHERE b.column1 = a.column1) FROM (VALUES (1)) a") }
        } finally { store.close() }
    }

    @Test
    fun collectionParametersExpandWithOrdinalityAndSharedLimits() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val values = SqlValue.Collection(SqlCollectionKind.LIST, listOf(SqlCollectionEntry(value = SqlValue.Text("first")), SqlCollectionEntry(value = SqlValue.Text("second"))))
            var shared: SqlValue = SqlValue.Int64(1)
            repeat(20) { shared = SqlValue.Collection(SqlCollectionKind.LIST, listOf(SqlCollectionEntry(value = shared), SqlCollectionEntry(value = shared))) }
            assertEquals("collectionValues", assertFailsWith<SqlLimitException> { sql.query("SELECT e.value FROM UNNEST(?) e", listOf(shared)) }.limit)
            var deep: SqlValue = SqlValue.Int64(1)
            repeat(34) { deep = SqlValue.Collection(SqlCollectionKind.LIST, listOf(SqlCollectionEntry(value = deep))) }
            assertEquals("collectionDepth", assertFailsWith<SqlLimitException> { sql.query("SELECT e.value FROM UNNEST(?) e", listOf(deep)) }.limit)
            val nested = SqlValue.Collection(SqlCollectionKind.LIST, listOf(SqlCollectionEntry(value = values)))
            assertEquals(listOf("first", "second"), sql.query("SELECT innerValue.value FROM UNNEST(?) outerValue CROSS JOIN UNNEST(outerValue.value) innerValue", listOf(nested)).rows.map { it[0].display() })
            assertFailsWith<IllegalArgumentException> { SqlValue.Collection(SqlCollectionKind.MAP, listOf(SqlCollectionEntry(value = SqlValue.Text("missing key")))) }
            val result = sql.query("SELECT e.value, e.ordinality FROM UNNEST(?) WITH ORDINALITY e", listOf(values))
            assertEquals(listOf("first", "second"), result.rows.map { it[0].display() })
            assertEquals(listOf("1", "2"), result.rows.map { it[1].display() })
            assertEquals(0, sql.query("SELECT e.value FROM UNNEST(?) e", listOf(SqlValue.Null)).rows.size)
        } finally { store.close() }
    }

    @Test
    fun generatedTopNAndAggregateCasesMatchIndependentReferenceResults() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store)
            val random = Random(47291)
            repeat(40) {
                val values = List(random.nextInt(5, 65)) { random.nextInt(-4, 8) }
                val rows = values.mapIndexed { index, value -> "($index, $value)" }.joinToString()
                val ascending = random.nextBoolean()
                val offset = random.nextInt(0, 4)
                val limit = random.nextInt(1, 5)
                val query = "SELECT column1 FROM (VALUES $rows) v ORDER BY column2 ${if (ascending) "ASC" else "DESC"} LIMIT $limit OFFSET $offset"
                val expected = values.withIndex().let { if (ascending) it.sortedBy { row -> row.value } else it.sortedByDescending { row -> row.value } }.drop(offset).take(limit).map { row -> row.index.toString() }
                assertEquals(expected, sql.query(query).rows.map { row -> row[0].display() })
                val result = sql.query("SELECT COUNT(*), SUM(column2), MIN(column2), MAX(column2) FROM (VALUES $rows) v").rows.single()
                assertEquals(listOf(values.size.toString(), values.sum().toString(), values.min().toString(), values.max().toString()), result.values.map { value -> value.display() })
            }
            assertEquals("99", sql.query("SELECT LAG(NULL, 1, 99) OVER () FROM (VALUES (1)) v").rows.single()[0].display())
            assertTrue(sql.prepare("SELECT column1 FROM (VALUES (3), (1)) v ORDER BY column1 LIMIT 1").explainPlan().operators.any { it.operation == "TOP_N" })
            val queryOnly = MarykSql.create(object : IsDataStore by store {})
            assertFalse(queryOnly.capabilities.embeddedScalarWrites)
            assertFalse(queryOnly.capabilities.scalarReturningExpressions)
            assertFalse(queryOnly.capabilities.transactionalUpsert)
        } finally { store.close() }
    }

    @Test
    fun preparedStreamingOwnsTheScopeUntilCleanupAndTerminalScopesRejectConstants() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val tx = MarykSql.create(store).beginTransaction()
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val read = async { tx.prepare("VALUES (1), (2)").execute().rows.collect { entered.complete(Unit); release.await() } }
                entered.await()
                val commit = async { tx.commit() }
                delay(20)
                assertFalse(commit.isCompleted)
                release.complete(Unit); read.await()
                assertEquals(TransactionStatus.Committed, commit.await().status)
            }
            assertEquals(SqlErrorCode.EXECUTION_STATE, assertFailsWith<SqlException> { tx.execute("UPDATE SqlTestModel SET category = 'closed' WHERE FALSE") }.code)
            assertFailsWith<SqlException> { tx.query("SELECT 1") }
            assertFailsWith<SqlException> { tx.prepare("SELECT 1").execute().rows.collect {} }
        } finally { store.close() }
    }

    @Test
    fun recursiveEmbeddedModelsLeaveOtherFieldsQueryable() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to TestMarykModel))
        try {
            val sql = MarykSql.create(store)
            assertEquals(SqlValue.Int64(1), sql.query("SELECT 1").rows.single()[0])
            sql.prepare("SELECT string FROM TestMarykModel")
            assertTrue(sql.catalog.tables.single().columns.any { it.type == SqlType.ANY })
        } finally { store.close() }
    }

    @Test
    fun fittingJoinRowsCanFallBackWhenTheHashDoesNotFit() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(maxBufferedBytes = 10000))
            val right = (1..30).joinToString { "($it)" }
            assertEquals("1", sql.query("SELECT a.column1 FROM (VALUES (1)) a JOIN (VALUES $right) b ON a.column1 = b.column1").rows.single()[0].display())
        } finally { store.close() }
    }

}
