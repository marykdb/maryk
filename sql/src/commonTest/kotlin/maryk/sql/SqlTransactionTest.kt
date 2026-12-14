package maryk.sql

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.captureSnapshotVersion

import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.TransactionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqlTransactionTest {
    @Test
    fun readSnapshotCanStillQueryTheLastAdmittedVersion() = sqlTest {
        withSql { sql ->
            val model = SqlTestModel
            val values = model.create { id with 1uL; category with "last" }
            val version = ULong.MAX_VALUE - 2uL
            sql.dataStore.processUpdate(UpdateResponse(model, AdditionUpdate(model.key(values), version, version, 0, false, values)))
            sql.readSnapshot { view ->
                repeat(2) {
                    assertEquals(SqlValue.Text("last"), view.query("SELECT category FROM items").rows.single()[0])
                }
            }
        }
    }

    private suspend fun withSql(block: suspend (MarykSql) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try { block(MarykSql.create(store, SqlCatalog(listOf(SqlTable("items", SqlTestModel))), SqlOptions(allowTableScan = true))) }
        finally { store.close() }
    }

    private suspend fun withLimitedHistory(
        limits: (TransactionCapabilities) -> TransactionCapabilities,
        afterPreview: suspend (InMemoryDataStore, TransactionRequest) -> Unit = { _, _ -> },
        block: suspend (MarykSql) -> Unit,
    ) {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel), keepAllVersions = true)
        try {
            val transport = object : IsDataStore by store, TransactionalDataStore, SnapshotVersionProvider {
                override val transactionCapabilities = limits(requireNotNull(store.transactionCapabilities))
                override suspend fun captureSnapshotVersion() = store.captureSnapshotVersion()
                override suspend fun executeTransaction(request: TransactionRequest) = store.executeTransaction(request).also {
                    afterPreview(store, request)
                }
            }
            val sql = MarykSql.create(transport, SqlCatalog(listOf(SqlTable("items", SqlTestModel))),
                SqlOptions(allowTableScan = true, pageSize = 1))
            MarykSql.create(store, sql.catalog).execute("INSERT INTO items (id, category) VALUES (1, 'one'), (2, 'two')")
            block(sql)
        } finally {
            store.close()
        }
    }

    @Test
    fun stagedAndCommittedReadsShareLimitsAndSavepoints() = sqlTest {
        val snapshot = SqlReadOptions(SqlConsistency.Snapshot)
        val get = "SELECT category FROM items WHERE __key = ?"
        val key = listOf(SqlValue.Key(SqlTestModel.Meta.name, SqlTestModel.key(SqlTestModel.create { id with 1uL })))
        val missing = listOf(SqlValue.Key(SqlTestModel.Meta.name, SqlTestModel.key(SqlTestModel.create { id with 9uL })))
        val cases = listOf<Pair<String, (TransactionCapabilities) -> TransactionCapabilities>>(
            "operations" to { it.copy(maxOperations = 2u) },
            "readKeys" to { it.copy(maxReadKeys = 2u) },
            "readRows" to { it.copy(maxReadRows = 2u) },
        )
        for ((limit, limits) in cases) {
            withLimitedHistory(limits) { sql ->
                for (firstMode in listOf(SqlReadOptions(), snapshot)) {
                    val nextMode = if (firstMode == snapshot) SqlReadOptions() else snapshot
                    val tx = sql.beginTransaction()
                    try {
                        tx.query(get, key, readOptions = firstMode)
                        val mark = tx.savepoint()
                        tx.query(get, key, readOptions = nextMode)
                        val exceeded = assertFailsWith<TransactionException> {
                            tx.query(get, key, readOptions = nextMode)
                        }
                        assertEquals(AtomicFailureCode.LimitExceeded, exceeded.response.failure?.code, limit)
                        assertEquals(limit, exceeded.response.failure?.limit, limit)
                        tx.rollbackTo(mark)
                        assertEquals(1, tx.transaction.operationCount, limit)
                        assertEquals(SqlValue.Text("one"), tx.query(get, key, readOptions = nextMode).rows.single()[0], limit)
                        tx.rollbackTo(mark)
                        assertEquals(0, tx.query(get, missing).rows.size, limit)
                    } finally {
                        tx.rollback()
                    }
                }
            }
        }
    }

    @Test
    fun transactionPayloadLimitsApplyToEachActualRequestAndResponse() = sqlTest {
        val large = "x".repeat(600 * 1024)
        val snapshot = SqlReadOptions(SqlConsistency.Snapshot)
        withLimitedHistory(limits = { it }) { sql ->
            val first = SqlTestModel.create { id with 3uL; category with large }
            val second = SqlTestModel.create { id with 4uL; category with large }
            sql.dataStore.execute(SqlTestModel.add(first, second))
            val firstKey = SqlTestModel.key(first)
            val secondKey = SqlTestModel.key(second)
            val keys = listOf(firstKey, secondKey).map { SqlValue.Key(SqlTestModel.Meta.name, it) }
            val get = "SELECT category FROM items WHERE __key = ?"
            for (firstMode in listOf(SqlReadOptions(), snapshot)) {
                val nextMode = if (firstMode == snapshot) SqlReadOptions() else snapshot
                val tx = sql.beginTransaction()
                val mark = tx.savepoint()
                try {
                    assertEquals(SqlValue.Text(large), tx.query(get, keys.take(1), readOptions = firstMode).rows.single()[0])
                    assertEquals(SqlValue.Text(large), tx.query(get, keys.drop(1), readOptions = nextMode).rows.single()[0])
                    tx.rollbackTo(mark)
                    val version = sql.dataStore.captureSnapshotVersion() - 1uL
                    val responseLimit = assertFailsWith<TransactionException> {
                        tx.transaction.executeCommittedRead(SqlTestModel.get(firstKey, secondKey, toVersion = version))
                    }
                    assertEquals("responseBytes", responseLimit.response.failure?.limit)
                    tx.rollbackTo(mark)
                    val requestLimit = assertFailsWith<TransactionException> {
                        tx.transaction.executeCommittedRead(SqlTestModel.get(firstKey, toVersion = version,
                            where = Equals(SqlTestModel.category.ref() with large + large)))
                    }
                    assertEquals("requestBytes", requestLimit.response.failure?.limit)
                } finally {
                    tx.rollback()
                }
            }
        }
    }

    @Test
    fun cancelledCommittedPreviewKeepsOuterTransactionAndSavepointUsable() = sqlTest {
        val entered = CompletableDeferred<Unit>()
        var pause = true
        withLimitedHistory(limits = { it }, afterPreview = { _, request ->
            if (pause && !request.commit && request.readOnly && request.requests.isNotEmpty()) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }) { sql ->
            val tx = sql.beginTransaction()
            tx.execute("UPDATE items SET category = 'staged' WHERE id = 1")
            val before = tx.transaction.operationCount
            coroutineScope {
                val historical = launch {
                    tx.transaction.savepoint {
                        tx.query("SELECT category FROM items WHERE id = 1", readOptions = SqlReadOptions(SqlConsistency.Snapshot))
                    }
                }
                entered.await()
                historical.cancelAndJoin()
            }
            pause = false
            assertEquals(before, tx.transaction.operationCount)
            assertEquals(SqlValue.Text("staged"), tx.query("SELECT category FROM items WHERE id = 1").rows.single()[0])
            assertEquals(TransactionStatus.Committed, tx.commit().status)
        }
    }

    @Test
    fun historicalPreviewHonorsSmallerAdvertisedPayloadLimits() = sqlTest {
        val text = "large".repeat(400)
        withLimitedHistory(limits = {
            it.copy(storage = it.storage.copy(maxRequestBytes = 512u, maxResponseBytes = 512u))
        }) { sql ->
            val model = SqlTestModel
            val values = model.create { id with 3uL; category with text }
            val key = model.key(values)
            sql.dataStore.execute(model.add(values))
            val tx = sql.beginTransaction()
            val mark = tx.savepoint()
            try {
                val version = sql.dataStore.captureSnapshotVersion() - 1uL
                val responseLimit = assertFailsWith<TransactionException> {
                    tx.transaction.executeCommittedRead(model.get(key, toVersion = version))
                }
                assertEquals("responseBytes", responseLimit.response.failure?.limit)
                assertEquals(512uL, responseLimit.response.failure?.maximum)
                tx.rollbackTo(mark)
                val requestLimit = assertFailsWith<TransactionException> {
                    tx.transaction.executeCommittedRead(model.get(key, toVersion = version,
                        where = Equals(model.category.ref() with text)))
                }
                assertEquals("requestBytes", requestLimit.response.failure?.limit)
                assertEquals(512uL, requestLimit.response.failure?.maximum)
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun committedPagesKeepOpeningRevisionWhenAWriterCommitsBetweenPages() = sqlTest {
        var written = false
        withLimitedHistory(limits = { it }, afterPreview = { store, request ->
            if (!written && request.readOnly && request.requests.singleOrNull() is ScanRequest<*>) {
                written = true
                store.execute(SqlTestModel.add(SqlTestModel.create { id with 3uL; category with "peer" }))
            }
        }) { sql ->
            val tx = sql.beginTransaction()
            try {
                val options = SqlReadOptions(SqlConsistency.Snapshot)
                val failure = assertFailsWith<TransactionException> { tx.query("SELECT COUNT(*) FROM items", readOptions = options) }
                assertTrue(written)
                assertEquals(AtomicFailureCode.Conflict, failure.response.failure?.code)
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun queriesMutationsAndReturningShareOneTransaction() = sqlTest {
        withSql { sql ->
            val tx = sql.beginTransaction()
            val insert = tx.execute("INSERT INTO items (id, category) VALUES (1, 'first'), (2, 'first') RETURNING id, __version")
            assertEquals(AtomicStatus.Staged, insert.response.status)
            assertTrue(sql.query("SELECT id FROM items").rows.isEmpty())
            assertEquals(2, tx.query("SELECT id FROM items").rows.size)
            assertEquals(2, tx.execute("UPDATE items SET category = 'second' WHERE category = 'first' RETURNING category").affectedRows)
            assertEquals(2, tx.execute("UPDATE items SET category = 'third' WHERE category = 'second'").affectedRows)
            assertEquals(SqlValue.Text("third"), tx.query("SELECT category FROM items WHERE id = 1").rows.single()[0])
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(2, sql.query("SELECT id FROM items WHERE category = 'third'").rows.size)
        }
    }

    @Test
    fun autocommitSupportsPredicateWritesHardDeleteAndDurableReturning() = sqlTest {
        withSql { sql ->
            val inserted = sql.execute("INSERT INTO items (id, category) VALUES (1, 'a'), (2, 'a') RETURNING id, __version")
            assertEquals(AtomicStatus.Committed, inserted.response.status)
            val actual = sql.query("SELECT id, __version FROM items ORDER BY id")
            assertEquals(actual.rows.map { it.values }, inserted.returning.single().rows.map { it.values })
            assertEquals(2, sql.execute("UPDATE items SET category = 'b' WHERE category = 'a'").affectedRows)
            assertEquals(2, sql.execute("DELETE HARD FROM items WHERE category = 'b'").affectedRows)
            assertTrue(sql.query("SELECT id FROM items").rows.isEmpty())
        }
    }

    @Test
    fun sqlControlCommandsRollbackSavepointsAndEntireTransactions() = sqlTest {
        withSql { sql ->
            val session = sql.session()
            session.execute("/* scope */ BEGIN TRANSACTION;")
            session.execute("INSERT INTO items (id, category) VALUES (1, 'keep')")
            session.execute("SAVEPOINT step")
            session.execute("UPDATE items SET category = 'discard' WHERE id = 1")
            session.execute("ROLLBACK TO SAVEPOINT step")
            val row = session.execute("SELECT category FROM items") as SqlSessionResult.Query
            assertEquals(SqlValue.Text("keep"), row.result.rows.single()[0])
            session.execute("RELEASE SAVEPOINT step")
            val commit = session.execute("COMMIT") as SqlSessionResult.Control
            assertEquals(TransactionStatus.Committed, commit.commit?.status)
            session.execute("START TRANSACTION")
            session.execute("DELETE HARD FROM items WHERE id = 1")
            session.execute("ROLLBACK")
            assertEquals(1, sql.query("SELECT id FROM items").rows.size)
            session.close()
        }
    }

    @Test
    fun classificationValidatesDiscardedTokensAndRetainsEscapedDelimiters() = sqlTest {
        withSql { sql ->
            val session = sql.session()
            try {
                assertEquals(SqlStatementKind.MUTATION, sqlStatementKind("/* SELECT */ INSERT INTO items (id) VALUES (1)"))
                for ((statement, code) in listOf(
                    "SELECT 12e+" to SqlErrorCode.SYNTAX,
                    "UPDATE items SET category = 'a''b" to SqlErrorCode.SYNTAX,
                    "SELECT 1 /*" to SqlErrorCode.SYNTAX,
                    "SELECT 1 " + "+1".repeat(8192) to SqlErrorCode.LIMIT,
                )) {
                    val classified = assertFailsWith<SqlException> { sqlStatementKind(statement) }
                    val executed = assertFailsWith<SqlException> { session.execute(statement) }
                    assertEquals(code, classified.code)
                    assertEquals(code, executed.code)
                    assertEquals(classified.position, executed.position)
                }
                val query = "SELECT 'a''b''''😃' AS \"x\"\"y\", 1 <= 2, 1 <> 2, 2 != 3, 5 >= 4, 'x' || 'y'"
                val row = (session.execute(query) as SqlSessionResult.Query).result.rows.single()
                assertEquals(SqlValue.Text("a'b''😃"), row["x\"y"])
                assertEquals(List(4) { SqlValue.Bool(true) }, row.values.subList(1, 5))
                assertEquals(SqlValue.Text("xy"), row[5])
            } finally { session.close() }
        }
    }

    @Test
    fun statementTerminatorsAreDistinctFromQuotedSemicolons() = sqlTest {
        withSql { sql ->
            val session = sql.session()
            try {
                session.execute("BEGIN;")
                session.execute("INSERT INTO items (id, category) VALUES (1, 'keep')")
                for (malformed in listOf("COMMIT ';'", "COMMIT \";\"", "ROLLBACK ';'")) {
                    assertEquals(SqlErrorCode.SYNTAX, assertFailsWith<SqlException> {
                        session.execute(malformed)
                    }.code)
                    assertTrue(sql.query("SELECT id FROM items").rows.isEmpty())
                }
                session.execute("SAVEPOINT \";\"")
                session.execute("UPDATE items SET category = 'discard' WHERE id = 1")
                session.execute("ROLLBACK TO \";\";")
                session.execute("RELEASE \";\"")
                val commit = session.execute("COMMIT;") as SqlSessionResult.Control
                assertEquals(TransactionStatus.Committed, commit.commit?.status)
                assertEquals(SqlValue.Text("keep"), sql.query("SELECT category FROM items").rows.single()[0])
                assertEquals(SqlValue.Text(";"), sql.query("SELECT ';';").rows.single()[0])
                assertEquals(SqlValue.Int64(1), sql.query(
                    "SELECT ROW_NUMBER() OVER \"(\" FROM items WINDOW \"(\" AS (ORDER BY id)"
                ).rows.single()[0])
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun statementFailureCanRecoverToASavepoint() = sqlTest {
        withSql { sql ->
            val tx = sql.beginTransaction()
            tx.execute("INSERT INTO items (id) VALUES (1)")
            val point = tx.savepoint()
            assertFailsWith<TransactionException> { tx.execute("INSERT INTO items (id) VALUES (1)") }
            tx.rollbackTo(point)
            tx.execute("INSERT INTO items (id) VALUES (2)")
            assertEquals(TransactionStatus.Committed, tx.commit().status)
            assertEquals(2, sql.query("SELECT id FROM items").rows.size)
        }
    }
    @Test
    fun retainedHistoryReadsWorkInsideTheTransaction() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel), keepAllVersions = true)
        try {
            val sql = MarykSql.create(store, SqlCatalog(listOf(SqlTable("items", SqlTestModel))), SqlOptions(allowTableScan = true))
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'original')")
            val version = (sql.query("SELECT __version FROM items").rows.single()[0] as SqlValue.UInt64).value
            val tx = sql.beginTransaction()
            tx.execute("UPDATE items SET category = 'staged' WHERE id = 1")
            assertEquals(SqlValue.Text("original"), tx.query("SELECT category FROM items", readOptions = SqlReadOptions(SqlConsistency.AtVersion(version))).rows.single()[0])
            assertEquals(SqlValue.Text("staged"), tx.query("SELECT category FROM items").rows.single()[0])
            assertEquals(TransactionStatus.Committed, tx.commit().status)
        } finally { store.close() }
    }

    @Test
    fun snapshotSessionPinsOneRevisionWithoutHoldingAWriterLockOrReplayingEarlierPages() = sqlTest {
        val requests = mutableListOf<TransactionRequest>()
        withLimitedHistory(limits = { it }, afterPreview = { _, request -> requests += request }) { sql ->
            requests.clear()
            val failure = assertFailsWith<SqlException> {
                sql.readSnapshot { view ->
                    val rows = view.query("SELECT id FROM items").rows
                    assertEquals(2, rows.size)
                    assertEquals(1, view.query("SELECT id FROM items WHERE id = 1").rows.size)
                    val key = SqlTestModel.key(SqlTestModel.create { id with 1uL })
                    sql.dataStore.execute(SqlTestModel.delete(key, hardDelete = true))
                    view.query("SELECT id FROM items")
                }
            }
            assertEquals(SqlErrorCode.CONSISTENCY, failure.code)
            assertTrue(requests.all { it.readOnly && !it.commit && it.requests.size <= 1 })
            assertEquals(1, requests.map { it.transactionId }.distinct().size)
            assertTrue(requests.drop(1).all { it.expectedRevision != null })
            assertEquals(1, sql.readSnapshot { it.query("SELECT id FROM items").rows.size })
        }
    }

    @Test
    fun snapshotSessionSupportsStoresWithoutHistoryAndClosesEscapedQueries() = sqlTest {
        withSql { sql ->
            sql.execute("INSERT INTO items (id, category) VALUES (1, 'one'), (2, 'two')")
            val escaped = sql.readSnapshot { view ->
                val prepared = view.prepare("SELECT id FROM items")
                val execution = prepared.execute()
                assertEquals(1, execution.rows.take(1).toList().size)
                assertEquals(SqlExecutionStatus.CANCELLED, execution.awaitCompletion().status)
                prepared.execute().rows.collect {
                    assertEquals(SqlValue.Int64(2), view.query("SELECT COUNT(*) FROM items").rows.single()[0])
                }
                assertEquals(2, prepared.execute().rows.toList().size)
                prepared
            }
            val closed = assertFailsWith<SqlException> { escaped.execute().rows.toList() }
            assertEquals(SqlErrorCode.EXECUTION_STATE, closed.code)
            assertEquals(2, sql.query("SELECT id FROM items").rows.size)
        }
    }

    @Test
    fun snapshotBudgetsAndCancellationLeaveFreshExecutionsAvailable() = sqlTest {
        withLimitedHistory(limits = { it.copy(maxOperations = 1u) }) { sql ->
            val prepared = sql.prepare("SELECT id FROM items")
            val options = SqlReadOptions(SqlConsistency.Snapshot)
            val cancelled = prepared.execute(options = options)
            assertEquals(1, cancelled.rows.take(1).toList().size)
            assertEquals(SqlExecutionStatus.CANCELLED, cancelled.awaitCompletion().status)
            assertEquals(SqlErrorCode.LIMIT, assertFailsWith<SqlException> {
                prepared.execute(options = options).rows.toList()
            }.code)
            assertEquals(2, prepared.execute().rows.toList().size)
        }
    }

    @Test
    fun snapshotStoreBudgetCountsTheRevisionCutoffAndFetchOnlyWhenNeeded() = sqlTest {
        withLimitedHistory(limits = { it }) { sql ->
            val options = SqlReadOptions(SqlConsistency.Snapshot)
            val zero = sql.prepare("SELECT id FROM items LIMIT 0").execute(options = options)
            assertTrue(zero.rows.toList().isEmpty())
            assertEquals(0, zero.awaitCompletion().storeRequests)
            val single = sql.prepare("SELECT id FROM items LIMIT 1").execute(options = options)
            assertEquals(1, single.rows.toList().size)
            assertEquals(3, single.awaitCompletion().storeRequests)
            val limited = MarykSql.create(sql.dataStore, sql.catalog, sql.options.copy(maxRequests = 2))
            val failure = assertFailsWith<SqlException> {
                limited.query("SELECT id FROM items LIMIT 1", readOptions = options)
            }
            assertEquals(SqlErrorCode.LIMIT, failure.code)
        }
    }

    @Test
    fun historicalPagesCannotSilentlyCrossAHardDelete() = sqlTest {
        for (mode in listOf("snapshot", "atVersion", "cutoff")) {
            withLimitedHistory(limits = { it }) { sql ->
                val prepared = sql.prepare("SELECT id FROM items")
                val version = sql.dataStore.captureSnapshotVersion() - 1uL
                val execution = when (mode) {
                    "snapshot" -> prepared.execute(options = SqlReadOptions(SqlConsistency.Snapshot))
                    "atVersion" -> prepared.execute(options = SqlReadOptions(SqlConsistency.AtVersion(version)))
                    else -> prepared.executeAtHistoricalCutoff(version)
                }
                val observed = mutableListOf<SqlValue>()
                val failure = assertFailsWith<SqlException> {
                    execution.rows.collect { row ->
                        observed += row[0]
                        val key = SqlTestModel.key(SqlTestModel.create { id with 2uL })
                        sql.dataStore.execute(SqlTestModel.delete(key, hardDelete = true))
                    }
                }
                assertEquals(SqlErrorCode.CONSISTENCY, failure.code)
                assertEquals(listOf<SqlValue>(SqlValue.UInt64(1uL)), observed)
                assertEquals(SqlExecutionStatus.FAILED, execution.awaitCompletion().status)
                assertEquals(1, sql.query("SELECT id FROM items").rows.size)
            }
        }
    }

    @Test
    fun snapshotReadExcludesWritesAtTheCapturedBoundary() = sqlTest {
        val model = SqlTestModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        try {
            val values = model.create { id with 1uL; category with "original" }
            val key = model.key(values)
            store.execute(model.add(values))
            val transport = object : SnapshotVersionProvider, IsDataStore by store {
                override suspend fun captureSnapshotVersion(): ULong {
                    val boundary = store.captureSnapshotVersion()
                    store.processUpdate(UpdateResponse(model, ChangeUpdate(
                        key, boundary, 0, listOf(Change(model.category.ref() with "after capture")),
                    )))
                    assertEquals(boundary, store.execute(model.get(key)).values.single().lastVersion)
                    return boundary
                }
            }
            val sql = MarykSql.create(transport, SqlCatalog(listOf(SqlTable("items", model))), SqlOptions(allowTableScan = true))
            val snapshot = sql.query("SELECT category FROM items", readOptions = SqlReadOptions(SqlConsistency.Snapshot))
            assertEquals(SqlValue.Text("original"), snapshot.rows.single()[0])
            val unsupported = assertFailsWith<SqlException> { sql.readSnapshot { it.query("SELECT 1") } }
            assertEquals(SqlErrorCode.CONSISTENCY, unsupported.code)
            assertEquals(SqlValue.Text("after capture"), sql.query("SELECT category FROM items").rows.single()[0])
        } finally {
            store.close()
        }
    }

    @Test
    fun atVersionRejectsTheExclusiveBoundary() = sqlTest {
        val model = SqlTestModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        try {
            val boundary = store.captureSnapshotVersion()
            val transport = object : SnapshotVersionProvider, IsDataStore by store {
                override suspend fun captureSnapshotVersion() = boundary
            }
            val sql = MarykSql.create(transport, SqlCatalog(listOf(SqlTable("items", model))), SqlOptions(allowTableScan = true))
            val error = assertFailsWith<SqlException> {
                sql.query("SELECT id FROM items", readOptions = SqlReadOptions(SqlConsistency.AtVersion(boundary)))
            }
            assertEquals(SqlErrorCode.CONSISTENCY, error.code)
            assertTrue(sql.query("SELECT id FROM items", readOptions = SqlReadOptions(SqlConsistency.AtVersion(boundary - 1uL))).rows.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun commitWaitsForTheWholePagedSqlQuery() = sqlTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var pause = false
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest) = store.executeTransaction(request).also {
                if (pause && !request.commit && request.requests.lastOrNull() is ScanRequest<*>) {
                    pause = false
                    entered.complete(Unit)
                    resume.await()
                }
            }
        }
        try {
            val sql = MarykSql.create(transport, SqlCatalog(listOf(SqlTable("items", SqlTestModel))), SqlOptions(allowTableScan = true, pageSize = 1))
            sql.execute("INSERT INTO items (id) VALUES (1), (2), (3)")
            val tx = sql.beginTransaction()
            pause = true
            coroutineScope {
                val query = async { tx.query("SELECT id FROM items ORDER BY id") }
                entered.await()
                val commit = async(start = CoroutineStart.UNDISPATCHED) { tx.commit() }
                assertTrue(!commit.isCompleted)
                resume.complete(Unit)
                assertEquals(3, query.await().rows.size)
                assertEquals(TransactionStatus.Committed, commit.await().status)
            }
        } finally { resume.complete(Unit); store.close() }
    }

    @Test
    fun emptyAtomicSqlJoinsTheScopeAndStillRejectsReadOnlyExecution() = sqlTest {
        withSql { sql ->
            val prepared = sql.prepareAtomic("no-targets", "UPDATE items SET category = 'none' WHERE id = 99")
            val staged = sql.transaction { assertEquals(AtomicStatus.Staged, prepared.execute().response.status) }
            assertEquals(TransactionStatus.Committed, staged.commit.status)
            val readonly = sql.transaction(readOnly = true) {
                assertFailsWith<SqlException> { prepared.execute() }
                assertFailsWith<SqlException> { sql.executeAtomic("readonly-no-targets", "DELETE FROM items WHERE id = 99") }
            }
            assertEquals(TransactionStatus.Committed, readonly.commit.status)
        }
    }

}
