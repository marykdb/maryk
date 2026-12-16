package maryk.sql

import maryk.core.models.RootDataModel
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private object AtomicSqlGeneratedKeyModel : RootDataModel<AtomicSqlGeneratedKeyModel>() {
    val value by string(1u)
}

private object SqlUniqueRecord : RootDataModel<SqlUniqueRecord>() {
    val code by string(1u, unique = true, required = false)
    val label by string(2u)
}

private object ReturningDetails : DataModel<ReturningDetails>() {
    val note by string(1u, required = false)
    val other by string(2u, required = false)
}

private object ReturningNestedRecord : RootDataModel<ReturningNestedRecord>() {
    val details by embed(1u, required = false, dataModel = { ReturningDetails })
}

class SqlAtomicWriteTest {
    @Test
    fun returningSlotsKeepConvertedValuesAndUnchangedFieldsInProjectionOrder() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id, note, category, amount) VALUES (9, 'same', 'old', 2.00)")
            val projection = "note, amount, __key, category, UPPER(category), note, __version"
            val update = "UPDATE items SET category = 'new', amount = amount + 1 WHERE id = 9 RETURNING $projection"
            val result = sql.prepareMutation(update).execute().returning.single().rows.single().values
            assertEquals(sql.query("SELECT $projection FROM items").rows.single().values, result)
            assertEquals(SqlValue.Text("NEW"), result[4])
            assertEquals("3.00", result[1].display())
        }
    }

    private suspend fun withSql(options: SqlOptions = SqlOptions(allowTableScan = true), block: suspend (MarykSql, IsDataStore) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel, 2u to AtomicSqlGeneratedKeyModel))
        try {
            block(MarykSql.create(store, SqlCatalog(listOf(SqlTable("items", SqlTestModel), SqlTable("generated", AtomicSqlGeneratedKeyModel))), options), store)
        } finally { store.close() }
    }

    @Test
    fun returningBindsKeyTextForDirectPreparedAndAtomicWrites() = sqlTest {
        withSql { sql, _ ->
            val key = sql.execute("INSERT INTO items (id) VALUES (1) RETURNING __key").returning.single().rows.single()[0] as SqlValue.Key
            val parameters = listOf(SqlValue.Text(key.value.toString()), SqlValue.Text(key.value.toString()))
            val update = "UPDATE items SET note = 'seen' WHERE id = 1 RETURNING __key = ?, __key IN (?, NULL)"
            for (result in listOf(
                sql.execute(update, parameters),
                sql.prepareMutation(update).execute(parameters),
                sql.executeAtomic("return-typed-key", update, parameters)
            )) {
                assertEquals(listOf(SqlValue.Bool(true), SqlValue.Bool(true)), result.returning.single().rows.single().values)
            }
            val miss = "UPDATE items SET note = 'ignored' WHERE id = 9 RETURNING __key = ?"
            val wrong = listOf(SqlValue.Key("Other", key.value))
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { sql.execute(miss, wrong) }.code)
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { sql.prepareMutation(miss).execute(wrong) }.code)
        }
    }

    @Test
    fun primaryConflictReadsOnePageAtATimeAndPreservesOrder() = sqlTest {
        withSql(SqlOptions(allowTableScan = true, pageSize = 2, maxRequests = 4)) { sql, _ ->
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'one'), (2, 'two'), (3, 'three')")
            val statement = "INSERT INTO items (id, category) VALUES (3, 'c'), (8, 'x'), (2, 'b'), (1, 'a'), (9, 'y') " +
                "ON CONFLICT (id) DO UPDATE SET category = excluded.category, note = category " +
                "RETURNING id, category, note, __version"
            val rows = sql.prepareMutation(statement).execute().returning.single().rows
            assertEquals(listOf(3uL, 8uL, 2uL, 1uL, 9uL), rows.map { (it[0] as SqlValue.UInt64).value })
            assertEquals(listOf("c", "x", "b", "a", "y"), rows.map { (it[1] as SqlValue.Text).value })
            assertEquals(listOf("three", "two", "one"), listOf(0, 2, 3).map { (rows[it][2] as SqlValue.Text).value })
            val stored = sql.query("SELECT id, category, note, __version FROM items").rows.associateBy { it[0] }
            for (row in rows) assertEquals(row.values, stored.getValue(row[0]).values)
            val duplicate = "INSERT INTO items (id, category) VALUES (10, 'first'), (2, 'new'), (10, 'last') ON CONFLICT (__key) "
            assertEquals(SqlErrorCode.TYPE, assertFailsWith<SqlException> { sql.execute(duplicate + "DO UPDATE SET category = excluded.category") }.code)
            assertEquals(0, sql.query("SELECT id FROM items WHERE id = 10").rows.size)
            assertEquals(SqlValue.Text("b"), sql.query("SELECT category FROM items WHERE id = 2").rows.single()[0])
            val kept = sql.execute(duplicate + "DO NOTHING RETURNING category").returning.single()
            assertEquals(SqlValue.Text("first"), kept.rows.single()[0])
        }
    }

    @Test
    fun preparedValueRowsKeepEveryParameterDomainAndIntegralBoundary() = sqlTest {
        withSql { sql, _ ->
            val insert = sql.prepareMutation("INSERT INTO items (id, note) VALUES (?, ?), (?, ?) RETURNING id")
            assertEquals(listOf(SqlType.UINT64, SqlType.TEXT, SqlType.UINT64, SqlType.TEXT), insert.parameters.map { it.type })
            val args = listOf(SqlValue.Int64(1), SqlValue.Text("one"), SqlValue.UInt64(ULong.MAX_VALUE), SqlValue.Text("last"))
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> {
                insert.execute(args.dropLast(1) + SqlValue.Int64(2))
            }.code)
            assertEquals(SqlErrorCode.TYPE, assertFailsWith<SqlException> {
                insert.execute(args.take(2) + listOf(SqlValue.Int64(-1), SqlValue.Text("bad")))
            }.code)
            val inserted = insert.execute(args).returning.single().rows
            assertEquals(listOf(SqlValue.UInt64(1uL), SqlValue.UInt64(ULong.MAX_VALUE)), inserted.map { it[0] })
            assertEquals(SqlErrorCode.TYPE, assertFailsWith<SqlException> {
                sql.execute("INSERT INTO items (id) VALUES (18446744073709551615 + 1)")
            }.code)
        }
    }

    @Test
    fun nestedUpdatesFetchOriginalsByPageAndPreserveSiblings() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ReturningNestedRecord))
        try {
            val sql = MarykSql.create(store, SqlCatalog(listOf(SqlTable("records", ReturningNestedRecord))),
                SqlOptions(allowTableScan = true, pageSize = 3, maxRequests = 7))
            val rows = (1..7).joinToString { "('keep-$it')" }
            sql.execute("""INSERT INTO records ("details.other") VALUES $rows""")
            val update = """UPDATE records SET "details.note" = "details.other" WHERE "details.other" IS NOT NULL RETURNING "details.note", "details.other" """
            val result = sql.execute(update)
            assertEquals(7, result.affectedRows)
            assertTrue(result.returning.single().rows.all { it[0] == it[1] })
            val saved = sql.query("""SELECT "details.note", "details.other" FROM records""").rows
            assertEquals((1..7).map { SqlValue.Text("keep-$it") }.toSet(), saved.map { it[1] }.toSet())
            assertTrue(saved.all { it[0] == it[1] })
        } finally { store.close() }
    }

    @Test
    fun uniqueMembershipOrdersReversedGetPagesBeforeLimitAndOffset() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlUniqueRecord))
        try {
            val options = SqlOptions(allowTableScan = true, pageSize = 4)
            val sql = MarykSql.create(store, options = options)
            val values = (1..8).joinToString { "('code-$it', 'label-$it')" }
            sql.execute("INSERT INTO SqlUniqueRecord (code, label) VALUES $values")
            val ascending = sql.query("SELECT code FROM SqlUniqueRecord ORDER BY __key").rows.map { it[0] }
            var sparse = false
            var duplicate = false
            var reversedPages = 0
            val transport = object : IsDataStore by store {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request !is GetRequest<*>) return store.execute(request)
                    return reorder(store.execute(request)) as RP
                }

                private fun <DM : IsRootDataModel> reorder(page: ValuesResponse<DM>): ValuesResponse<DM> {
                    assertEquals(4, page.values.size)
                    reversedPages++
                    val rows = page.values.filterIndexed { index, _ -> !sparse || index != 1 }.reversed()
                    return page.copy(values = if (duplicate) listOf(rows.first(), rows.first()) else rows)
                }
            }
            val reordered = MarykSql.create(transport, sql.catalog, options)
            val args = ascending.reversed() + ascending.first() + SqlValue.Text("missing")
            val query = "SELECT code FROM SqlUniqueRecord WHERE code IN (" +
                List(args.size) { "?" }.joinToString() + ") ORDER BY __key"
            for (direction in listOf("ASC", "DESC")) {
                val ordered = if (direction == "ASC") ascending else ascending.reversed()
                sparse = false
                reversedPages = 0
                assertEquals(ordered.take(1), reordered.query("$query $direction LIMIT 1", args).rows.map { it[0] })
                assertEquals(1, reversedPages)
                sparse = true
                reversedPages = 0
                val expected = ordered.filterIndexed { index, _ -> index % 4 != 1 }.drop(2).take(3)
                assertEquals(expected, reordered.query("$query $direction LIMIT 3 OFFSET 2", args).rows.map { it[0] })
                assertEquals(2, reversedPages)
            }
            duplicate = true
            val error = assertFailsWith<SqlException> { reordered.query("$query DESC LIMIT 1", args) }
            assertEquals(SqlErrorCode.CONSISTENCY, error.code)
        } finally { store.close() }
    }

    @Test
    fun uniqueMembershipHandlesClusteredScatteredAndMissingClaims() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlUniqueRecord))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 8))
            val values = (1..48).joinToString { "('code-$it', 'label-$it')" }
            sql.execute("INSERT INTO SqlUniqueRecord (code, label) VALUES $values")
            val all = sql.query("SELECT code FROM SqlUniqueRecord ORDER BY __key").rows.map { it[0] }
            val plan = sql.prepare("SELECT code FROM SqlUniqueRecord WHERE code IN (" +
                List(20) { "?" }.joinToString() + ") ORDER BY __key DESC")
            for (chosen in listOf(all.take(17), all.takeLast(17), all.filterIndexed { i, _ -> i % 2 == 0 }.take(17))) {
                val args = chosen.reversed() + listOf(SqlValue.Null, chosen.first(), SqlValue.Text("missing"))
                val result = mutableListOf<SqlValue>()
                val run = plan.execute(args)
                run.rows.collect { result.add(it[0]) }
                assertEquals(chosen.reversed(), result)
                assertTrue(run.awaitCompletion().fetchedRows < all.size)
            }
        } finally { store.close() }
    }

    @Test
    fun uniqueClaimsObserveStagedRowsAcrossPagesAndRollback() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlUniqueRecord))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true, pageSize = 2))
            val tx = sql.beginTransaction()
            try {
                tx.execute("INSERT INTO SqlUniqueRecord (code, label) VALUES ('a','old A'), ('b','old B')")
                val prefix = "INSERT INTO SqlUniqueRecord (code, label) VALUES " +
                    "('b','B'), ('a','A'), ('c','C'), ('d','D') ON CONFLICT (code) "
                val result = tx.execute(prefix + "DO UPDATE SET label = excluded.label RETURNING label")
                assertEquals(listOf("B", "A", "C", "D"), result.returning.single().rows.map { (it[0] as SqlValue.Text).value })
                assertEquals(0, tx.execute(prefix + "DO NOTHING").affectedRows)
            } finally { tx.rollback() }
            assertTrue(sql.query("SELECT code FROM SqlUniqueRecord").rows.isEmpty())
        } finally { store.close() }
    }

    @Test
    fun uniqueConflictLookupsReleaseCompletedPages() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlUniqueRecord))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            fun insert(label: String) = "INSERT INTO SqlUniqueRecord (code, label) VALUES " +
                (1..32).joinToString { "('item-$it', '$label')" }
            assertEquals(32, sql.execute(insert("old")).affectedRows)
            // All input values and duplicate checks fit, along with two pending claims.
            for (size in listOf(1, 2)) {
                val bounded = MarykSql.create(store, options = sql.options.copy(pageSize = size, maxBufferedBytes = 7000))
                assertEquals(0, bounded.execute(insert("new") + " ON CONFLICT (code) DO NOTHING").affectedRows)
            }
            assertEquals(List(32) { SqlValue.Text("old") }, sql.query("SELECT label FROM SqlUniqueRecord").rows.map { it[0] })
        } finally { store.close() }
    }

    @Test
    fun uniqueConflictUsesStoredKeysAndKeepsNullClaimsIndependent() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlUniqueRecord))
        try {
            val sql = MarykSql.create(store, options = SqlOptions(allowTableScan = true))
            val key = sql.execute("INSERT INTO SqlUniqueRecord (code, label) VALUES ('a', 'old') RETURNING __key").returning.single().rows.single()[0]
            val insert = "INSERT INTO SqlUniqueRecord (code, label) VALUES " +
                "(NULL, 'n1'), ('a', 'updated'), ('new', 'created'), (NULL, 'n2') ON CONFLICT (code) "
            val result = sql.execute(insert + "DO UPDATE SET label = excluded.label RETURNING __key, label")
            val rows = result.returning.single().rows
            assertEquals(listOf("n1", "updated", "created", "n2"), rows.map { (it[1] as SqlValue.Text).value })
            assertEquals(key, rows[1][0])
            assertEquals(4, rows.map { it[0] }.distinct().size)
            assertEquals(2, sql.execute(insert + "DO NOTHING").affectedRows)
            assertEquals(6, sql.query("SELECT label FROM SqlUniqueRecord").rows.size)
        } finally { store.close() }
    }

    @Test
    fun returningFollowsDurableNestedValuesAndDeletePreimage() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ReturningNestedRecord))
        try {
            val sql = MarykSql.create(store, SqlCatalog(listOf(SqlTable("records", ReturningNestedRecord))), SqlOptions(allowTableScan = true))
            val inserted = sql.execute("""INSERT INTO records ("details.other") VALUES ('keep') RETURNING __key, "details.note", "details.other", __version""")
            val select = """SELECT __key, "details.note", "details.other", __version FROM records"""
            assertEquals(1, inserted.affectedRows)
            assertEquals(sql.query(select).rows.single().values, inserted.returning.single().rows.single().values)
            val key = inserted.returning.single().rows.single()[0]
            for (assignment in listOf("'new'", "NULL")) {
                val update = sql.executeAtomic("nested-$assignment",
                    """UPDATE records SET "details.note" = $assignment WHERE __key = ? RETURNING __key, "details.note", "details.other", __version""",
                    listOf(key))
                assertEquals(1, update.affectedRows)
                assertEquals(sql.query(select).rows.single().values, update.returning.single().rows.single().values)
            }
            val beforeDelete = sql.query(select).rows.single().values.take(3)
            val deleted = sql.execute("""DELETE FROM records WHERE __key = ? RETURNING __key, "details.note", "details.other"""", listOf(key))
            assertEquals(1, deleted.affectedRows)
            assertEquals(beforeDelete, deleted.returning.single().rows.single().values)
            assertTrue(sql.query(select).rows.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun duplicateJoinedTargetLeavesPrimaryRowsUnchanged() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'one'), (2, 'two')")
            val query = "SELECT id, category, __version FROM items ORDER BY id"
            val before = sql.query(query).rows.map { it.values }
            val duplicate = assertFailsWith<SqlException> {
                sql.execute("UPDATE items AS i SET category = s.category FROM items AS s WHERE i.id = 1 RETURNING i.category")
            }
            assertEquals(SqlErrorCode.BINDING, duplicate.code)
            assertEquals(before, sql.query(query).rows.map { it.values })
            val empty = sql.execute("UPDATE items AS i SET category = s.category FROM items AS s WHERE i.id = 1 AND s.id = 3 RETURNING i.category")
            assertEquals(0, empty.affectedRows)
            assertTrue(empty.returning.single().rows.isEmpty())
            val unique = sql.execute("UPDATE items AS i SET category = s.category FROM items AS s WHERE i.id = 1 AND s.id = 2 RETURNING i.id, i.category, i.__version")
            assertEquals(1, unique.affectedRows)
            assertEquals(sql.query(query).rows.first().values, unique.returning.single().rows.single().values)
        }
    }

    @Test
    fun capabilityReportAndStructuredPlanningLimit() = sqlTest {
        withSql { sql, _ ->
            assertEquals(1000u, sql.atomicWriteCapabilities?.store?.maxMutations)
            assertEquals(1000u, sql.atomicWriteCapabilities?.maxStatements)
            val exception = assertFailsWith<SqlException> {
                sql.prepareAtomic("too-many-statements", List(1001) { SqlWriteStatement("INSERT INTO items (id) VALUES (1)") })
            }
            val limit = assertIs<SqlLimitException>(exception)
            assertEquals("statements", limit.limit)
            assertEquals(1000uL, limit.maximum)
            assertEquals(1001uL, limit.actual)
        }
    }

    @Test
    fun thousandSqlRowsCommitAndReplay() = sqlTest {
        withSql { sql, _ ->
            val rows = (1..1000).joinToString { "($it)" }
            val prepared = sql.prepareAtomic("thousand", "INSERT INTO items (id) VALUES $rows RETURNING id")
            val committed = prepared.execute()
            assertEquals(AtomicStatus.Committed, committed.response.status)
            assertEquals(1000, committed.affectedRows)
            assertEquals(1000, committed.returning.single().rows.size)
            assertEquals(committed.response, prepared.execute().response)
        }
    }

    @Test
    fun atomicInsertReturningAndRetryPreserveGeneratedKeys() = sqlTest {
        withSql { sql, _ ->
            val prepared = sql.prepareAtomic("insert-retry", "INSERT INTO generated (value) VALUES ('a'), ('b') RETURNING __key, __version, value AS name")
            val first = prepared.execute()
            assertEquals(AtomicStatus.Committed, first.response.status)
            assertEquals(2, first.affectedRows)
            assertEquals(listOf("__key", "__version", "name"), first.returning.single().columns.map { it.name })
            val rows = first.returning.single().rows
            assertEquals(listOf(SqlValue.Text("a"), SqlValue.Text("b")), rows.map { it["name"] })
            assertNotEquals(rows[0][0], rows[1][0])
            assertEquals(rows[0][1], rows[1][1])
            val again = prepared.execute()
            assertEquals(first.response, again.response)
            assertEquals(rows.map { it.values }, again.returning.single().rows.map { it.values })
            assertEquals(SqlValue.Int64(2), sql.query("SELECT COUNT(*) FROM generated").rows.single()[0])
        }
    }

    @Test
    fun committedHistoryReadsPreserveGeneratedKeysAndDurableReceipts() = sqlTest {
        val model = AtomicSqlGeneratedKeyModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        try {
            val sql = MarykSql.create(store, SqlCatalog(listOf(SqlTable("generated", model))), SqlOptions(allowTableScan = true))
            val tx = sql.beginTransaction()
            val first = tx.execute("INSERT INTO generated (value) VALUES ('first') RETURNING __key").returning.single().rows.single()[0]
            val snapshot = tx.query("SELECT COUNT(*) FROM generated", readOptions = SqlReadOptions(SqlConsistency.Snapshot))
            assertEquals(SqlValue.Int64(0), snapshot.rows.single()[0])
            val second = tx.execute("INSERT INTO generated (value) VALUES ('second') RETURNING __key").returning.single().rows.single()[0]
            val ordered = "SELECT __key FROM generated ORDER BY value"
            assertEquals(listOf(first, second), tx.query(ordered).rows.map { it[0] })
            val receipt = tx.commit()
            assertEquals(TransactionStatus.Committed, receipt.status)
            assertEquals(2, receipt.responses.size)
            assertEquals(receipt, tx.commit())
            assertEquals(listOf(first, second), sql.query(ordered).rows.map { it[0] })
        } finally {
            store.close()
        }
    }

    @Test
    fun lateDuplicateRollsBackEveryInsert() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id) VALUES (2)")
            val result = sql.executeAtomic("duplicate", "INSERT INTO items (id) VALUES (1), (2) RETURNING id")
            assertEquals(AtomicStatus.Rejected, result.response.status)
            assertEquals(0, result.affectedRows)
            assertTrue(result.returning.single().rows.isEmpty())
            assertEquals(listOf(SqlValue.UInt64(2u)), sql.query("SELECT id FROM items").rows.map { it[0] })
        }
    }

    @Test
    fun statementsAcrossModelsCommitTogether() = sqlTest {
        withSql { sql, _ ->
            val result = sql.executeAtomic("batch", listOf(
                SqlWriteStatement("INSERT INTO items (id, category) VALUES (?, ?)", listOf(SqlValue.UInt64(1u), SqlValue.Text("batch"))),
                SqlWriteStatement("INSERT INTO generated (value) VALUES (?) RETURNING value", listOf(SqlValue.Text("other model"))),
            ))
            assertEquals(AtomicStatus.Committed, result.response.status)
            assertEquals(2, result.affectedRows)
            assertTrue(result.returning[0].columns.isEmpty())
            assertEquals(SqlValue.Text("other model"), result.returning[1].rows.single()[0])
        }
    }

    @Test
    fun arbitraryPredicateUpdatesReturnPostImages() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id, category, amount) VALUES (1, 'a', 1), (2, 'a', 2), (3, 'b', 3)")
            val result = sql.executeAtomic("update-many", "UPDATE items SET category = 'changed', amount = amount + 10, note = NULL WHERE category = ? RETURNING id, category, amount, note, __version", listOf(SqlValue.Text("a")))
            assertEquals(AtomicStatus.Committed, result.response.status)
            assertEquals(2, result.affectedRows)
            val rows = result.returning.single().rows
            assertEquals(listOf("11.00", "12.00"), rows.map { it[2].display() })
            rows.forEach { assertEquals(SqlValue.Text("changed"), it[1]); assertEquals(SqlValue.Null, it[3]) }
            assertEquals(rows.map { it.values }, sql.query("SELECT id, category, amount, note, __version FROM items WHERE category = 'changed' ORDER BY id").rows.map { it.values })
        }
    }

    @Test
    fun staleSelectedRecordRejectsWholeChangeSet() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'old'), (2, 'old')")
            val prepared = sql.prepareAtomic("guarded", listOf(
                SqlWriteStatement("UPDATE items SET category = 'new' WHERE category = 'old' RETURNING id"),
                SqlWriteStatement("INSERT INTO generated (value) VALUES ('must roll back')"),
            ))
            sql.executeAtomic("competitor", "UPDATE items SET category = 'competitor' WHERE id = 2")
            val result = prepared.execute()
            assertEquals(AtomicStatus.Rejected, result.response.status)
            assertEquals(0, result.affectedRows)
            assertTrue(result.returning.all { it.rows.isEmpty() })
            assertEquals(listOf(SqlValue.Text("old"), SqlValue.Text("competitor")), sql.query("SELECT category FROM items ORDER BY id").rows.map { it[0] })
            assertTrue(sql.query("SELECT * FROM generated").rows.isEmpty())
        }
    }

    @Test
    fun deleteReturnsBeforeImagesAndUndeleteRestoresManyRows() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'a'), (2, 'a')")
            val deleted = sql.executeAtomic("delete-many", "DELETE FROM items WHERE category = 'a' RETURNING id, category")
            assertEquals(2, deleted.affectedRows)
            assertEquals(listOf(SqlValue.UInt64(1u), SqlValue.UInt64(2u)), deleted.returning.single().rows.map { it[0] })
            assertTrue(sql.query("SELECT * FROM items").rows.isEmpty())
            val restored = sql.executeAtomic("restore-many", "UNDELETE FROM items WHERE id IN (1, 2) RETURNING *")
            assertEquals(2, restored.affectedRows)
            assertEquals(2, sql.query("SELECT * FROM items").rows.size)
            assertEquals(7, restored.returning.single().columns.size)
        }
    }

    @Test
    fun insertSelectSupportsExpressionsParametersAndReturning() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'a'), (2, 'b')")
            val result = sql.executeAtomic("insert-select", "INSERT INTO items (id, category) SELECT id + ?, category FROM items ORDER BY id RETURNING id, category", listOf(SqlValue.UInt64(10u)))
            assertEquals(2, result.affectedRows)
            assertEquals(listOf(SqlValue.UInt64(11u), SqlValue.UInt64(12u)), result.returning.single().rows.map { it[0] })
            assertEquals(4, sql.query("SELECT * FROM items").rows.size)
        }
    }

    @Test
    fun emptySelectionHasNoCommitOrReturningRows() = sqlTest {
        withSql { sql, _ ->
            val prepared = sql.prepareAtomic("empty", "UPDATE items SET category = 'none' WHERE id = 42 RETURNING id")
            assertEquals(null, prepared.request)
            val result = prepared.execute()
            assertEquals(0, result.affectedRows)
            assertEquals(AtomicStatus.Committed, result.response.status)
            assertTrue(result.returning.single().rows.isEmpty())
            assertEquals(listOf("id"), result.returning.single().columns.map { it.name })
        }
    }

    @Test
    fun atomicLimitsNeverSplitWrites() = sqlTest {
        withSql { sql, _ ->
            val rows = (1..1001).joinToString { "($it)" }
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.prepareAtomic("too-many", "INSERT INTO items (id) VALUES $rows") }.code)
            assertTrue(sql.query("SELECT * FROM items").rows.isEmpty())
            sql.execute("INSERT INTO items (id) VALUES " + (1..1000).joinToString { "($it)" })
            sql.execute("INSERT INTO items (id) VALUES (1001)")
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.prepareAtomic("update-too-many", "UPDATE items SET category = 'no' WHERE TRUE") }.code)
            assertEquals(SqlValue.Int64(1001), sql.query("SELECT COUNT(*) FROM items WHERE category IS NULL").rows.single()[0])
        }
    }

    @Test
    fun duplicateTargetsAndHardDeletesAreRejectedBeforeWrites() = sqlTest {
        withSql { sql, _ ->
            sql.execute("INSERT INTO items (id) VALUES (1)")
            assertEquals(SqlErrorCode.UNSUPPORTED, assertFailsWith<SqlException> { sql.prepareAtomic("duplicate-target", listOf(
                SqlWriteStatement("UPDATE items SET category = 'a' WHERE id = 1"),
                SqlWriteStatement("DELETE FROM items WHERE id = 1"),
            )) }.code)
            assertEquals(SqlErrorCode.UNSUPPORTED, assertFailsWith<SqlException> { sql.prepareAtomic("hard", "DELETE HARD FROM items WHERE id = 1") }.code)
            assertEquals(SqlValue.Null, sql.query("SELECT category FROM items").rows.single()[0])
        }
    }

    @Test
    fun executeSupportsTransactionalPredicatesReturningAndInsertQueries() = sqlTest {
        withSql { sql, _ ->
            assertEquals(0, sql.execute("UPDATE items SET category = 'a' WHERE TRUE").affectedRows)
            assertEquals(1, sql.execute("INSERT INTO items (id) VALUES (1) RETURNING id").affectedRows)
            assertEquals(1, sql.execute("INSERT INTO items (id) SELECT 2").affectedRows)
            assertEquals(2, sql.query("SELECT * FROM items").rows.size)
        }
    }

    @Test
    fun unsupportedStoreFailsBeforePlanningReads() = sqlTest {
        withSql { sql, store ->
            val unsupported = object : IsDataStore by store {}
            val facade = MarykSql.create(unsupported, sql.catalog)
            assertEquals(false, facade.supportsAtomicWrites)
            assertEquals(SqlErrorCode.UNSUPPORTED, assertFailsWith<SqlException> { facade.prepareAtomic("unsupported", "UPDATE items SET category = 'no' WHERE TRUE") }.code)
        }
    }

    @Test
    fun returningExpressionsAndBadParametersFailBeforeCommit() = sqlTest {
        withSql { sql, _ ->
            assertEquals(SqlErrorCode.ARITHMETIC, assertFailsWith<SqlException> { sql.prepareAtomic("return-expression", "INSERT INTO items (id) VALUES (1) RETURNING id / 0") }.code)
            assertEquals(SqlErrorCode.PARAMETER, assertFailsWith<SqlException> { sql.prepareAtomic("parameter", "INSERT INTO items (id) VALUES (?)") }.code)
            assertTrue(sql.query("SELECT * FROM items").rows.isEmpty())
        }
    }

    @Test
    fun returningRetryKeepsCommitImagesAfterLaterWrites() = sqlTest {
        withSql { sql, _ ->
            val prepared = sql.prepareAtomic("return-image", "INSERT INTO items (id, category) VALUES (1, 'original') RETURNING *")
            val original = prepared.execute()
            sql.executeAtomic("later-write", "UPDATE items SET category = 'later' WHERE id = 1")
            assertEquals(original.returning.single().rows.single().values, prepared.execute().returning.single().rows.single().values)
            assertEquals(SqlValue.Text("later"), sql.query("SELECT category FROM items").rows.single()[0])
        }
    }

    @Test
    fun planningReadsPreBatchStateAndDoesNotFillOmittedDefaults() = sqlTest {
        withSql { sql, _ ->
            val prepared = sql.prepareAtomic("pre-batch", listOf(
                SqlWriteStatement("INSERT INTO items (id) VALUES (1) RETURNING note"),
                SqlWriteStatement("INSERT INTO generated (value) SELECT category FROM items WHERE id = 1 RETURNING value"),
            ))
            assertTrue(sql.query("SELECT * FROM items").rows.isEmpty())
            val result = prepared.execute()
            assertEquals(1, result.affectedRows)
            assertEquals(SqlValue.Null, result.returning[0].rows.single()[0])
            assertTrue(result.returning[1].rows.isEmpty())
        }
    }

    @Test
    fun insertQueriesSupportCtesAndRejectWrongWidths() = sqlTest {
        withSql { sql, _ ->
            val inserted = sql.executeAtomic("cte", "INSERT INTO items (id, category) WITH source AS (VALUES (1, 'one'), (2, 'two')) SELECT * FROM source RETURNING items.id AS item")
            assertEquals(listOf(SqlValue.UInt64(1u), SqlValue.UInt64(2u)), inserted.returning.single().rows.map { it[0] })
            assertEquals(listOf("item"), inserted.returning.single().columns.map { it.name })
            assertEquals(SqlErrorCode.SYNTAX, assertFailsWith<SqlException> { sql.prepareAtomic("width", "INSERT INTO items (id) SELECT 3, 'too many'") }.code)
        }
    }

    @Test
    fun tableScanPermissionAndBatchRowLimitRemainEffective() = sqlTest {
        withSql(SqlOptions(maxResultRows = 1, allowTableScan = true)) { sql, _ ->
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> { sql.prepareAtomic("budget", "INSERT INTO items (id) VALUES (1), (2)") }.code)
            assertTrue(sql.query("SELECT * FROM items").rows.isEmpty())
        }
        withSql(SqlOptions(allowTableScan = false)) { sql, _ ->
            assertFailsWith<SqlException> { sql.prepareAtomic("scan-denied", "UPDATE items SET category = 'no' WHERE TRUE") }
        }
    }
}
