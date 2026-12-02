package io.maryk.cli.commands

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import maryk.datastore.memory.InMemoryDataStore
import io.maryk.cli.BasicCliEnvironment
import io.maryk.cli.CliState
import io.maryk.cli.CommandLineParser
import io.maryk.cli.OneShotOptions
import io.maryk.cli.RocksDbStoreConnection
import io.maryk.cli.runOneShot
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.properties.types.Bytes
import maryk.datastore.shared.TransactionalDataStore
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.test.models.SimpleMarykModel
import maryk.file.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SqlCommandTest {
    @Test
    fun acceptsAnUtf8SqlFileWithABomAndEscapesUnicodeControlsInTsv() {
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", FakeDataStore())) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val path = "maryk-sql-bom-${Random.nextInt()}.sql"
        try {
            File.writeText(path, "\uFEFFSELECT 'left\u0085next\u2028line\u2029right' AS cell;")
            val result = SqlCommand().execute(context, listOf("--file", path))
            assertFalse(result.isError, result.lines.joinToString())
            assertEquals(listOf("cell", "\"left\\u0085next\\u2028line\\u2029right\""), result.lines)
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun rejectsMalformedUtf8InSqlFiles() {
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", FakeDataStore())) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val path = "maryk-sql-invalid-${Random.nextInt()}.sql"
        try {
            File.writeBytes(path, "SELECT '".encodeToByteArray() + byteArrayOf(0xc0.toByte()) + byteArrayOf(39))
            val result = SqlCommand().execute(context, listOf("--file", path))
            assertTrue(result.isError)
            assertTrue(result.lines.single().contains("Cannot read SQL file"))
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun explicitWritesPreserveSqlAndReportTransactionOutcomes() {
        var calls = 0
        val store = object : FakeDataStore(mapOf(1u to SimpleMarykModel)), TransactionalDataStore {
            override val transactionCapabilities = TransactionCapabilities(AtomicCapabilities())
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                if (request.requests.isEmpty()) return TransactionResponse(TransactionStatus.Staged, revision = Bytes(byteArrayOf(0)), version = 1uL)
                val add = assertIs<AddRequest<*>>(request.requests.single())
                assertEquals("ha'quoted", add.objects.first().original(1u))
                val key = SimpleMarykModel.key(add.keysForObjects!!.single().bytes)
                if (!request.commit) return TransactionResponse(TransactionStatus.Staged,
                    listOf(AddResponse(SimpleMarykModel, listOf(AddSuccess(key, 1uL, emptyList())))), version = 1uL)
                calls++
                return if (calls == 1) TransactionResponse(TransactionStatus.Committed,
                    listOf(AddResponse(SimpleMarykModel, listOf(AddSuccess(key, 1uL, emptyList())))), version = 1uL)
                else TransactionResponse(TransactionStatus.Aborted, message = "Already exists")
            }
        }
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val statement = "INSERT INTO SimpleMarykModel (value) VALUES ('ha''quoted')"
        assertTrue(SqlCommand().execute(context, listOf(statement)).isError)
        assertEquals(0, calls)
        val parsed = assertIs<CommandLineParser.ParseResult.Success>(CommandLineParser.parse("sql --write -- /* import */ $statement"))
        val success = SqlCommand().execute(context, parsed.tokens.drop(1))
        assertFalse(success.isError, success.lines.joinToString())
        assertEquals(listOf("Committed: 1 affected rows"), success.lines)
        val failure = SqlCommand().execute(context, listOf("--write", statement))
        assertTrue(failure.isError)
        assertEquals("Rejected: 0 affected rows", failure.lines.first())
        assertTrue(failure.lines.last().contains("Already exists"))
        for (option in listOf("--snapshot", "--include-deleted")) {
            assertTrue(SqlCommand().execute(context, listOf("--write", option, statement)).isError)
        }
        assertEquals(2, calls)
    }

    @Test
    fun endOfOptionsPreservesLeadingSqlCommentsAndOutputIsUniformTsv() {
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", FakeDataStore())) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val parsed = assertIs<CommandLineParser.ParseResult.Success>(CommandLineParser.parse("sql -- -- report\nSELECT 1 AS value, 'hello' AS message"))
        val result = SqlCommand().execute(context, parsed.tokens.drop(1))
        assertFalse(result.isError, result.lines.joinToString())
        assertEquals(listOf("value\tmessage", "1\t\"hello\""), result.lines)
    }

    @Test
    fun treatsTheRecoveryOptionAsSqlTextAfterTheEndOfOptions() {
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", FakeDataStore())) }
        val registry = CommandRegistry(state, BasicCliEnvironment).register(SqlCommand())
        val parsed = assertIs<CommandLineParser.ParseResult.Success>(CommandLineParser.parse("sql -- --resolve-commit"))
        val comment = registry.execute("sql", parsed.tokens.drop(1))
        assertTrue(comment.isError)
        assertTrue(comment.lines.single().startsWith("SQL failed"))
        for (arguments in listOf(listOf("--write", "--resolve-commit"), listOf("--resolve-commit", "--write"))) {
            assertTrue(registry.execute("sql", arguments).lines.single().contains("takes no SQL statement"))
        }
    }

    @Test
    fun rejectsConflictingAndRepeatedConsistencyOptions() {
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", FakeDataStore())) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        for (options in listOf(
            listOf("--snapshot", "--to-version", "7"),
            listOf("--to-version", "7", "--snapshot"),
            listOf("--snapshot", "--snapshot"),
            listOf("--to-version", "7", "--to-version", "8"),
        )) {
            val result = SqlCommand().execute(context, options + "SELECT 1")
            assertTrue(result.isError)
            assertTrue(result.lines.single().contains("one consistency"), result.lines.joinToString())
        }
    }

    @Test
    fun requiresAConnection() {
        val state = CliState()
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val result = SqlCommand().execute(context, listOf("SELECT 1"))
        assertTrue(result.isError)
        assertTrue(result.lines.first().contains("Not connected"))
    }

    @Test
    fun formatsQuotedStringsAndNullAndReportsErrors() {
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", FakeDataStore())) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val result = SqlCommand().execute(context, listOf("SELECT 'it''s  okay' AS message, NULL AS missing"))
        assertFalse(result.isError)
        assertTrue(result.lines.any { it.contains("message") && it.contains("missing") })
        assertTrue(result.lines.any { it.contains("it's  okay") && it.contains("NULL") })
        val error = SqlCommand().execute(context, listOf("DELETE FROM items"))
        assertTrue(error.isError)
        assertTrue(error.lines.first().contains("SQL"))
    }
    @Test
    fun retainsUncertainCommitAndBlocksFreshWritesUntilResolution() {
        val store = UncertainCommitStore()
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val command = SqlCommand()
        val statement = listOf("--write", "INSERT INTO SimpleMarykModel (value) VALUES ('haha-uncertain')")
        val result = command.execute(context, statement)
        assertTrue(result.isError)
        assertEquals("OutcomeUnknown: affected rows unconfirmed", result.lines.first())
        assertTrue(state.pendingSqlCommit != null)
        assertTrue(command.execute(context, statement).isError)
        assertEquals(1, store.submitted)
        val parsed = assertIs<CommandLineParser.ParseResult.Success>(CommandLineParser.parse("sql --resolve-commit"))
        val resolved = command.execute(context, parsed.tokens.drop(1))
        assertFalse(resolved.isError)
        assertTrue(resolved.lines.first().startsWith("Committed:"))
        assertEquals(null, state.pendingSqlCommit)
        assertEquals(2, store.submitted)
    }

    @Test
    fun cancelledExplicitCommitAndResolutionKeepTheSameRecoverableTransaction() {
        val store = UncertainCommitStore(listOf(
            CancellationException("Commit response interrupted"),
            CancellationException("Resolution response interrupted"),
        ))
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val registry = CommandRegistry(state, BasicCliEnvironment).registerAll(SqlCommand(), DisconnectCommand())
        val insert = "INSERT INTO SimpleMarykModel (value) VALUES ('haha-uncertain')"
        assertFalse(registry.execute("sql", listOf("--write", "BEGIN")).isError)
        assertFalse(registry.execute("sql", listOf("--write", insert)).isError)

        val interrupted = registry.execute("sql", listOf("--write", "COMMIT"))
        assertTrue(interrupted.isError)
        assertEquals("COMMIT: OutcomeUnknown", interrupted.lines.first())
        val pending = checkNotNull(state.pendingSqlCommit)
        assertTrue(interrupted.lines.any { pending.id in it })
        assertTrue(interrupted.lines.any { "--resolve-commit" in it })
        assertTrue(registry.execute("disconnect", emptyList()).isError)
        assertTrue(registry.execute("sql", listOf("--write", insert)).isError)
        assertTrue(registry.execute("sql", listOf("SELECT 1")).lines.any { "--resolve-commit" in it })
        assertEquals(1, store.submitted)

        val unresolved = registry.execute("sql", listOf("--resolve-commit"))
        assertTrue(unresolved.isError)
        assertEquals(pending, state.pendingSqlCommit)
        assertTrue(unresolved.lines.any { "Resolution response interrupted" in it })

        val resolved = registry.execute("sql", listOf("--resolve-commit"))
        assertFalse(resolved.isError)
        assertEquals(3, store.submitted)
        assertTrue(store.submittedRequests.all { it === store.submittedRequests.first() })
        assertEquals(pending.id, store.submittedRequests.first().transactionId)
        assertEquals(null, state.pendingSqlCommit)
        assertEquals(null, state.sqlSession?.activeTransaction)
        assertFalse(registry.execute("disconnect", emptyList()).isError)
    }

    @Test
    fun cancelledAutocommitReturnsRecoveryInstructionsInsteadOfCancellingTheCommand() {
        val store = UncertainCommitStore(listOf(CancellationException("Autocommit response interrupted")))
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val registry = CommandRegistry(state, BasicCliEnvironment).register(SqlCommand())
        val interrupted = registry.execute("sql", listOf("--write", "INSERT INTO SimpleMarykModel (value) VALUES ('haha-uncertain')"))
        assertTrue(interrupted.isError && interrupted.lines.any { "--resolve-commit" in it })
        assertTrue("Autocommit response interrupted" in interrupted.lines)
        val pending = checkNotNull(state.pendingSqlCommit)
        assertFalse(registry.execute("sql", listOf("--resolve-commit")).isError)
        assertEquals(2, store.submitted)
        assertTrue(store.submittedRequests.all { it === store.submittedRequests.first() })
        assertEquals(pending.id, store.submittedRequests.first().transactionId)
    }

    @Test
    fun explicitCommitShowsBackendConflictAndDoesNotRetainTheAbortedTransaction() {
        val store = UncertainCommitStore(
            commitFailures = emptyList(),
            finalResponse = TransactionResponse(
                TransactionStatus.Aborted,
                message = "Committed revision changed\nStart a new transaction",
                failure = AtomicFailure(AtomicFailureCode.Conflict),
            ),
        )
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val registry = CommandRegistry(state, BasicCliEnvironment).register(SqlCommand())
        assertFalse(registry.execute("sql", listOf("--write", "BEGIN")).isError)
        assertFalse(registry.execute("sql", listOf("--write", "INSERT INTO SimpleMarykModel (value) VALUES ('haha-conflict')")).isError)
        val result = registry.execute("sql", listOf("--write", "COMMIT"))
        assertTrue(result.isError)
        assertEquals("COMMIT: Aborted", result.lines.first())
        assertTrue(result.lines.any { it == "Committed revision changed\\nStart a new transaction" })
        assertTrue(result.lines.any { "Conflict" in it })
        assertEquals(null, state.pendingSqlCommit)
        assertEquals(null, state.sqlSession?.activeTransaction)
    }

    @Test
    fun oneShotClosesStoreWithoutResolvingAnUncertainCommit() {
        val store = UncertainCommitStore()
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val registry = CommandRegistry(state, BasicCliEnvironment).register(SqlCommand())
        val options = OneShotOptions(null, emptyList(), "sql --write INSERT INTO SimpleMarykModel (value) VALUES ('haha-uncertain')")
        assertEquals(1, runOneShot(registry, options))
        assertEquals(1, store.submitted)
        assertEquals(null, state.currentConnection)
        assertTrue(store.listenersClosed)
        assertTrue(store.closed)
    }

    @Test
    fun richerWindowsAndJoinedMutationsWorkThroughTheCommand() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val command = SqlCommand()
        fun run(text: String, write: Boolean = false) = command.execute(context, (if (write) listOf("--write") else emptyList()) + text)
        try {
            assertFalse(run("INSERT INTO SimpleMarykModel (value) VALUES ('haha-before')", true).isError)
            val update = run("UPDATE SimpleMarykModel AS s SET value = v.column2 FROM (VALUES ('haha-before', 'haha-after')) v WHERE s.value = v.column1 RETURNING s.value", true)
            assertFalse(update.isError, update.lines.joinToString())
            assertEquals("\"haha-after\"", update.lines.last())
            assertTrue(run("UPDATE SimpleMarykModel AS s SET value = v.column2 FROM (VALUES ('haha-after', 'haha-a'), ('haha-after', 'haha-b')) v WHERE s.value = v.column1", true).isError)
            assertEquals("\"haha-after\"", run("SELECT value FROM SimpleMarykModel").lines.last())
            val window = run("SELECT SUM(column1) OVER w AS total FROM (VALUES (1), (2), (3)) v WINDOW w AS (ORDER BY column1 ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) ORDER BY column1")
            assertFalse(window.isError, window.lines.joinToString())
            assertEquals(listOf("total", "1", "3", "5"), window.lines)
            assertFalse(run("DELETE FROM SimpleMarykModel AS s USING (VALUES ('haha-after')) v WHERE s.value = v.column1", true).isError)
            assertEquals("0", run("SELECT COUNT(*) FROM SimpleMarykModel").lines.last())
        } finally { state.clearConnection(); store.close() }
    }

    @Test
    fun activeTransactionsCannotBypassExplicitWriteMode() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val registry = CommandRegistry(state, BasicCliEnvironment).registerAll(GetCommand(), ChangesCommand(), ScanCommand(), ListCommand())
        val context = CommandContext(registry, state, BasicCliEnvironment)
        val command = SqlCommand()
        try {
            assertFalse(command.execute(context, listOf("--write", "BEGIN")).isError)
            for (recordCommand in listOf("get", "changes", "scan")) {
                val blocked = registry.execute(recordCommand, listOf("SimpleMarykModel"))
                assertTrue(blocked.isError && blocked.lines.single().contains("while a SQL transaction is active"))
            }
            assertFalse(registry.execute("list", emptyList()).isError)
            val blocked = command.execute(context, listOf("/* guarded */ INSERT INTO SimpleMarykModel (value) VALUES ('haha-blocked')"))
            assertTrue(blocked.isError)
            assertEquals("0", command.execute(context, listOf("SELECT COUNT(*) FROM SimpleMarykModel")).lines.last())
            assertFalse(command.execute(context, listOf("--write", "COMMIT")).isError)
            assertEquals("0", command.execute(context, listOf("SELECT COUNT(*) FROM SimpleMarykModel")).lines.last())
        } finally { state.clearConnection(); store.close() }
    }

    @Test
    fun interactiveSqlRetainsTransactionsAndRollsBackOnDisconnect() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val state = CliState().apply { replaceConnection(RocksDbStoreConnection("/test", store)) }
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val command = SqlCommand()
        fun write(text: String) = command.execute(context, listOf("--write", text)).also { assertFalse(it.isError, it.lines.joinToString()) }
        try {
            write("BEGIN")
            write("INSERT INTO SimpleMarykModel (value) VALUES ('haha-session')")
            assertEquals("1", command.execute(context, listOf("SELECT COUNT(*) FROM SimpleMarykModel")).lines.last())
            write("SAVEPOINT keep")
            write("UPDATE SimpleMarykModel SET value = 'haha-modified' WHERE TRUE")
            write("ROLLBACK TO keep")
            write("COMMIT")
            assertEquals("\"haha-session\"", command.execute(context, listOf("SELECT value FROM SimpleMarykModel")).lines.last())
            write("BEGIN")
            write("DELETE FROM SimpleMarykModel WHERE TRUE")
            state.clearConnection()
            state.replaceConnection(RocksDbStoreConnection("/test", store))
            assertEquals("1", command.execute(context, listOf("SELECT COUNT(*) FROM SimpleMarykModel")).lines.last())
        } finally { state.clearConnection(); store.close() }
    }

    private class UncertainCommitStore(
        private val commitFailures: List<Exception> = listOf(IllegalStateException("Lost response after commit")),
        private val finalResponse: TransactionResponse? = null,
    ) : FakeDataStore(mapOf(1u to SimpleMarykModel)), TransactionalDataStore {
        override val transactionCapabilities = TransactionCapabilities(AtomicCapabilities())
        val submittedRequests = mutableListOf<TransactionRequest>()
        val submitted get() = submittedRequests.size

        override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
            if (request.requests.isEmpty()) {
                return TransactionResponse(TransactionStatus.Staged, revision = Bytes(byteArrayOf(0)), version = 1uL)
            }
            val add = assertIs<AddRequest<*>>(request.requests.single())
            val key = SimpleMarykModel.key(checkNotNull(add.keysForObjects).single().bytes)
            val response = listOf(AddResponse(SimpleMarykModel, listOf(AddSuccess(key, 2uL, emptyList()))))
            if (!request.commit) return TransactionResponse(TransactionStatus.Staged, response, version = 2uL)
            submittedRequests += request
            commitFailures.getOrNull(submitted - 1)?.let { throw it }
            return finalResponse ?: TransactionResponse(TransactionStatus.Committed, response, version = 2uL)
        }
    }
}
