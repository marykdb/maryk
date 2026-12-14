package io.maryk.app.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.maryk.app.config.StoreConnector
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.data.DataExportFormat
import io.maryk.app.data.DataImportScope
import io.maryk.app.ui.sql.sqlResultsTsv
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionState
import maryk.datastore.shared.TransactionalDataStore
import maryk.sql.MarykSql
import maryk.sql.SqlExecutionStatus
import maryk.sql.SqlValue
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private object ConsoleItem : RootDataModel<ConsoleItem>(keyDefinition = { ConsoleItem.id.ref() }) {
    val id by number(1u, UInt64, final = true)
    val name by string(2u, required = false)
}

class SqlConsoleStateTest {
    private suspend fun SqlConsoleState.finished() = withTimeout(5000) { while (running) yield() }

    private class ConsoleUiQueue : CoroutineDispatcher() {
        private val callbacks = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            check(callbacks.trySend(block).isSuccess)
        }

        suspend fun nextCompletion(): Runnable = withTimeout(5000) { callbacks.receive() }

        suspend fun finish(state: SqlConsoleState) {
            // A store call can finish before withContext suspends the console coroutine.
            if (state.running) nextCompletion().run()
            assertFalse(state.running)
        }
    }

    private suspend fun withQueuedConsole(store: IsDataStore, block: suspend (SqlConsoleState, ConsoleUiQueue) -> Unit) {
        val queue = ConsoleUiQueue()
        val owner = SupervisorJob()
        val failure = AtomicReference<Throwable?>()
        val errors = CoroutineExceptionHandler { _, error -> failure.set(error) }
        val state = SqlConsoleState(CoroutineScope(owner + queue + errors))
        try {
            state.attach(store)
            state.writeMode = true
            block(state, queue)
            assertNull(failure.get())
        } finally {
            state.detach()
            owner.cancel()
        }
    }

    @Test fun resultContextMatchesTheExecutedStatementParametersAndReadOptions() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.updateEditor("SELECT ?")
            state.initializeParameters(1)
            state.run(1)
            assertFalse(state.running)
            assertEquals("Set the parameters for this statement before running the query.", state.error)
            state.updateParameter(0, SqlParameterInput(SqlParameterKind.TEXT, ""))
            state.run(1)
            state.finished()
            assertEquals(SqlValue.Text(""), state.rows.single()[0])

            state.updateParameter(0, SqlParameterInput(SqlParameterKind.TEXT, "first"))
            state.run(1)
            state.finished()
            assertFalse(state.showingEarlierExecution)
            assertEquals(SqlValue.Text("first"), state.rows.single()[0])

            state.updateParameter(0, SqlParameterInput(SqlParameterKind.TEXT, "second"))
            assertTrue(state.showingEarlierExecution)
            assertEquals(SqlValue.Text("first"), state.rows.single()[0])
            state.run(1)
            state.finished()
            assertFalse(state.showingEarlierExecution)
            assertEquals(SqlValue.Text("second"), state.rows.single()[0])

            state.includeDeleted = true
            assertTrue(state.showingEarlierExecution)
            state.updateEditor("SELECT 42")
            assertTrue(state.showingEarlierExecution)
            state.invalidateReadContext()
            assertFalse(state.showingEarlierExecution)
            assertTrue(state.rows.isEmpty())
        } finally { state.detach(); store.close() }
    }

    @Test fun timeTravelBlocksAllImportEntryPoints() = runBlocking {
        val browser = BrowserState(StoreConnector(), this)
        browser.updateTimeTravelEnabled(true)
        browser.requestImportDataDialog()
        assertNull(browser.dataImportDialog)
        assertEquals("Time travel mode active.", browser.lastActionMessage)
        browser.clearLastActionMessage()
        browser.startImportFromPath("must-not-be-read.json")
        assertFalse(browser.isWorking)
        assertEquals("Time travel mode active.", browser.lastActionMessage)
        browser.clearLastActionMessage()
        browser.importData(1u, DataExportFormat.JSON, DataImportScope.MULTIPLE, "must-not-be-read.json")
        assertFalse(browser.isWorking)
        assertEquals("Time travel mode active.", browser.lastActionMessage)
        browser.updateTimeTravelEnabled(false)
        browser.requestImportDataDialog()
        assertNotNull(browser.dataImportDialog)
    }

    @Test fun enteringTimeTravelClearsPersistedWriteMode() = runBlocking {
        val browser = BrowserState(StoreConnector(), this)
        browser.sqlConsole.updateEditor("SELECT 1")
        browser.sqlConsole.writeMode = true
        browser.sqlConsole.cancel() // Closing the modal retains its draft and mode.
        browser.updateTimeTravelEnabled(true)
        assertTrue(browser.timeTravelEnabled)
        assertFalse(browser.sqlConsole.writeMode)
        assertEquals("SELECT 1", browser.sqlConsole.editor.text)
        browser.updateTimeTravelEnabled(false)
        assertFalse(browser.sqlConsole.writeMode)
    }

    @Test fun aRejectedEditCannotRunTheOldStatementByAccident() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            val write = "INSERT INTO ConsoleItem (id, name) VALUES (1, 'Ada')"
            state.writeMode = true
            state.updateEditor(write)
            state.updateEditor("x".repeat(65_537))
            assertTrue(state.editRejected)
            assertEquals(write, state.editor.text)
            state.updateEditor(state.editor.copy(selection = TextRange.Zero))
            state.run(0)
            state.finished()
            assertFalse(state.hasExecution)
            state.keepCurrentStatement()
            state.run(0)
            state.finished()
            assertEquals("Affected rows: 1", state.message)
            state.updateEditor("x".repeat(65_537))
            state.updateEditor("SELECT 1".padEnd(65_536))
            assertFalse(state.editRejected)
            assertEquals(65_536, state.editor.text.length)
        } finally {
            state.detach()
            store.close()
        }
    }

    @Test fun plansFollowSqlTextAndClearOnExecutionOrContextChange() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            val query = "SELECT name FROM ConsoleItem WHERE id = ?"
            state.updateEditor(query)
            state.run(1, explain = true)
            state.finished()
            val plan = assertNotNull(state.queryPlan)
            assertTrue(plan.operators.any { it.table == "public.ConsoleItem" }, state.message)
            assertTrue(state.rows.isEmpty())
            state.initializeParameters(1)
            state.updateParameter(0, SqlParameterInput(SqlParameterKind.UNSIGNED, "1"))
            assertFalse(state.showingEarlierExecution)
            state.updateEditor("SELECT name FROM ConsoleItem")
            assertTrue(state.showingEarlierExecution)
            state.run(0)
            state.finished()
            assertNull(state.queryPlan)
            assertFalse(state.showingEarlierExecution)

            state.run(0, explain = true)
            state.finished()
            assertNotNull(state.queryPlan)
            state.invalidateReadContext()
            assertNull(state.queryPlan)
            state.run(0, explain = true)
            state.finished()
            assertNotNull(state.queryPlan)
            state.detach()
            assertNull(state.queryPlan)
        } finally {
            state.detach()
            store.close()
        }
    }

    @Test fun readsWritesParametersAndErrorsAreVisible() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.updateEditor("INSERT INTO ConsoleItem (id, name) VALUES (1, 'Ada')")
            state.run(0)
            state.finished()
            assertNotNull(state.error)
            state.writeMode = true
            state.run(0)
            state.finished()
            assertEquals("Affected rows: 1", state.message)
            state.writeMode = false
            state.updateEditor("SELECT name, NULL, 'NULL' FROM ConsoleItem WHERE id = ?")
            state.initializeParameters(1)
            assertEquals(SqlParameterKind.DECIMAL, state.parameters.single().kind)
            state.run(1, explain = true)
            state.finished()
            assertNull(state.error)
            assertTrue(state.rows.isEmpty())
            state.updateParameter(0, SqlParameterInput(SqlParameterKind.UNSIGNED, "1"))
            state.run(1)
            state.finished()
            assertEquals(null, state.error)
            assertEquals(SqlExecutionStatus.SUCCEEDED, state.summary?.status)
            assertEquals(SqlValue.Text("Ada"), state.rows.single()[0])
            assertTrue(sqlResultsTsv(state.columns.map { it.name }, state.rows).endsWith("'Ada'\tNULL\t'NULL'"))
            state.updateEditor("SELECT FROM")
            state.run(0)
            state.finished()
            assertNotNull(state.errorPosition)
            state.selectError()
            assertEquals(state.errorPosition, state.editor.selection.start)
            state.updateEditor(TextFieldValue("SELECT 1"))
            assertEquals(null, state.error)
            assertEquals(null, state.errorPosition)
        } finally { state.detach(); store.close() }
    }

    @Test fun richerWindowsAndJoinedWritesUseTheConsoleSession() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        suspend fun run(text: String, write: Boolean = false) {
            state.updateEditor(text); state.writeMode = write
            state.run(0); state.finished()
            assertEquals(null, state.error)
        }
        try {
            state.attach(store)
            run("INSERT INTO ConsoleItem (id, name) VALUES (1, 'before')", true)
            run("UPDATE ConsoleItem AS s SET name = v.column2 FROM (VALUES (1, 'after')) v WHERE s.id = v.column1 RETURNING s.name", true)
            assertEquals(SqlValue.Text("after"), state.rows.single()[0])
            run("SELECT COUNT(*) OVER w, LAST_VALUE(column1) OVER w FROM (VALUES (1), (2)) v WINDOW w AS (ORDER BY column1 ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) ORDER BY column1")
            assertEquals(listOf(SqlValue.Int64(1), SqlValue.Int64(2)), state.rows.map { it[0] })
            run("DELETE FROM ConsoleItem AS s USING (VALUES (1)) v WHERE s.id = v.column1 RETURNING s.id", true)
            assertEquals(SqlValue.UInt64(1uL), state.rows.single()[0])
        } finally { state.detach(); store.close() }
    }

    @Test fun mutationsInferTypedParametersBeforeExecution() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.updateEditor("INSERT INTO ConsoleItem (id, name) VALUES (?, ?)")
            state.initializeParameters(2)
            assertEquals(SqlParameterKind.UNSIGNED, state.parameters[0].kind)
            assertEquals(SqlParameterKind.TEXT, state.parameters[1].kind)
        } finally { state.detach(); store.close() }
    }

    @Test fun timeTravelDoesNotPresentEarlierSqlRowsAsHistoricalResults() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val readStarted = CompletableDeferred<Unit>()
        val readCancelled = CompletableDeferred<Unit>()
        val delayed = object : IsDataStore by store {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                if (request is ScanRequest<*>) {
                    readStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        readCancelled.complete(Unit)
                    }
                }
                return store.execute(request)
            }
        }
        val browser = BrowserState(StoreConnector(), this)
        val state = browser.sqlConsole
        try {
            state.attach(delayed)
            state.updateEditor("SELECT 1")
            browser.runSql(0)
            state.finished()
            assertEquals(1, state.rows.size)
            assertNotNull(state.summary)

            browser.updateTimeTravelEnabled(true)
            assertTrue(state.rows.isEmpty())
            assertTrue(state.columns.isEmpty())
            assertNull(state.summary)
            assertEquals("SELECT 1", state.editor.text)

            browser.updateTimeTravelEnabled(false)
            state.updateEditor("SELECT id FROM ConsoleItem")
            browser.runSql(0)
            withTimeout(5_000) { readStarted.await() }
            browser.updateTimeTravelEnabled(true)
            withTimeout(5_000) { readCancelled.await() }
            state.finished()
            assertTrue(state.rows.isEmpty())
            assertNull(state.summary)
            assertEquals("Run a query to refresh results.", state.message)
        } finally { state.detach(); store.close() }
    }

    @Test fun writeParameterTypeSelectionDoesNotSupplyAnEmptyValue() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.writeMode = true
            state.updateEditor("INSERT INTO ConsoleItem (id, name) VALUES (1, ?)")
            state.initializeParameters(1)
            state.updateParameterType(0, SqlParameterKind.TEXT)
            state.run(1)
            assertFalse(state.running)
            assertEquals("Set the parameters for this statement before running a write.", state.error)
            assertTrue(store.execute(ConsoleItem.scan(allowTableScan = true)).values.isEmpty())

            state.updateParameterType(0, SqlParameterKind.NULL)
            assertTrue(state.hasParameterValues(1))
            state.updateParameterType(0, SqlParameterKind.TEXT)
            assertFalse(state.hasParameterValues(1))

            state.updateParameter(0, SqlParameterInput(SqlParameterKind.TEXT, ""))
            state.run(1)
            state.finished()
            assertNull(state.error)

            state.updateEditor("INSERT INTO ConsoleItem (id, name) VALUES (2, ?)")
            state.updateParameterType(0, SqlParameterKind.NULL)
            state.run(1)
            state.finished()
            assertNull(state.error)

            val names = store.execute(ConsoleItem.scan(allowTableScan = true)).values.map { it.values { name } }
            assertEquals(listOf("", null), names)
        } finally { state.detach(); store.close() }
    }

    @Test fun aChangedWriteStatementDoesNotReuseEarlierParameterValues() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.writeMode = true
            val first = "INSERT INTO ConsoleItem (id, name) VALUES (1, ?)"
            val second = "INSERT INTO ConsoleItem (id, name) VALUES (2, ?)"
            state.updateEditor(first)
            state.updateParameter(0, SqlParameterInput(SqlParameterKind.TEXT, "first"))
            state.updateEditor(state.editor.copy(selection = TextRange.Zero))
            assertTrue(state.hasParameterValues(1))
            state.run(1)
            state.finished()
            assertNull(state.error)

            state.updateEditor(TextFieldValue(second))
            assertTrue(state.parameters.isEmpty())
            state.updateEditor(TextFieldValue(first))
            assertTrue(state.parameters.isEmpty())
            state.run(1)
            assertFalse(state.running)
            assertEquals("Set the parameters for this statement before running a write.", state.error)

            state.updateEditor(TextFieldValue(second))
            state.initializeParameters(1)
            state.run(1)
            assertFalse(state.running)
            assertEquals("Set the parameters for this statement before running a write.", state.error)
            assertEquals(1, store.execute(ConsoleItem.scan(allowTableScan = true)).values.size)

            state.updateParameter(0, SqlParameterInput(SqlParameterKind.TEXT, "second"))
            state.run(1)
            state.finished()
            assertNull(state.error)
            assertEquals(
                listOf("first", "second"),
                store.execute(ConsoleItem.scan(allowTableScan = true)).values.map { it.values { name } },
            )
        } finally { state.detach(); store.close() }
    }

    @Test fun timeTravelCannotRemoveTheConnectionGuardDuringAWrite() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val submitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest) = run {
                if (request.commit) { submitted.complete(Unit); release.await() }
                store.executeTransaction(request)
            }
        }
        val browser = BrowserState(StoreConnector(), this)
        val state = browser.sqlConsole
        try {
            state.attach(transport)
            state.writeMode = true
            state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1)")
            state.run(0)
            withTimeout(5000) { submitted.await() }
            browser.updateTimeTravelEnabled(true)
            assertFalse(state.writeMode)
            browser.disconnect()
            var closed = false
            browser.requestClose { closed = true }
            assertFalse(closed)
            assertTrue(state.running)
            assertNotNull(state.catalog)
            assertTrue(state.writeInFlight)
            release.complete(Unit)
            state.finished()
            assertEquals(null, state.error)
            assertFalse(state.writeInFlight)
            browser.requestClose { closed = true }
            assertTrue(closed)
            assertNull(state.catalog)
        } finally { release.complete(Unit); state.detach(); store.close() }
    }

    @Test fun windowCloseRetainsAnUncertainCommitUntilResolution() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        var loseResponse = true
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest) = store.executeTransaction(request).also {
                if (request.commit && loseResponse) { loseResponse = false; error("Lost response") }
            }
        }
        val browser = BrowserState(StoreConnector(), this)
        val state = browser.sqlConsole
        try {
            state.attach(transport)
            state.writeMode = true
            state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1)")
            state.run(0)
            state.finished()
            val retained = assertNotNull(state.pendingCommit)
            var closed = false
            browser.requestClose { closed = true }
            assertFalse(closed)
            assertTrue(browser.lastActionMessage.orEmpty().contains("Open SQL console"))
            assertSame(retained, state.pendingCommit)
            assertNotNull(state.catalog)
            state.resolveCommit()
            state.finished()
            assertNull(state.pendingCommit)
            browser.requestClose { closed = true }
            assertTrue(closed)
            assertNull(state.catalog)
        } finally { state.detach(); store.close() }
    }

    @Test fun windowCloseReleasesConnectionAndDiscardsStagedWritesBeforeItsScopeEnds() = runBlocking {
        val folder = Files.createTempDirectory("maryk-browser-close-")
        val owner = Job()
        val browser = BrowserState(StoreConnector(), CoroutineScope(coroutineContext + owner))
        try {
            RocksDBDataStore.open(relativePath = folder.toString(), dataModelsById = mapOf(1u to ConsoleItem)).close()
            browser.connect(StoreDefinition("close-test", "Close test", StoreKind.ROCKS_DB, folder.toString()))
            withTimeout(5000) { while (browser.isWorking) yield() }
            assertNotNull(browser.activeConnection, browser.lastActionMessage)
            val state = browser.sqlConsole
            state.writeMode = true
            for (sql in listOf("BEGIN", "INSERT INTO ConsoleItem (id) VALUES (1)")) {
                state.updateEditor(sql)
                state.run(0)
                state.finished()
                assertNull(state.error)
            }
            assertTrue(state.transactionActive)
            val closed = CompletableDeferred<Unit>()
            browser.requestClose { closed.complete(Unit); owner.cancel() }
            assertTrue(browser.isClosing)
            assertFalse(closed.isCompleted)
            browser.requestClose { error("Repeated close should share the current shutdown") }
            withTimeout(5000) { closed.await() }
            assertNull(browser.activeConnection)
            assertFalse(state.transactionActive)
            val reopened = RocksDBDataStore.open(relativePath = folder.toString(), dataModelsById = mapOf(1u to ConsoleItem))
            try {
                assertTrue(reopened.execute(ConsoleItem.scan(allowTableScan = true)).values.isEmpty())
            } finally { reopened.close() }
        } finally {
            browser.disconnect()
            owner.cancel()
            folder.toFile().deleteRecursively()
        }
    }

    @Test fun aggregateArithmeticInitializesFloatingParameters() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.updateEditor("SELECT SUM(?) + 1.0e0")
            state.initializeParameters(1)
            assertEquals(SqlParameterKind.FLOAT, state.parameters.single().kind)
        } finally { state.detach(); store.close() }
    }

    @Test fun cancellationBeforeDispatchAndDetachCannotLeaveRunningOrStaleResults() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val slow = object : IsDataStore by store {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                delay(1000)
                return store.execute(request)
            }
        }
        val owner = Job()
        val state = SqlConsoleState(CoroutineScope(coroutineContext + owner))
        try {
            state.attach(slow)
            state.updateEditor("SELECT id FROM ConsoleItem")
            state.run(0)
            state.cancel()
            state.finished()
            assertTrue(state.message.startsWith("Cancelled"))
            state.run(0)
            state.detach()
            owner.children.toList().forEach { it.join() }
            assertFalse(state.running)
            assertTrue(state.rows.isEmpty())
            assertEquals("Connect a store to run SQL.", state.message)
        } finally { owner.cancel(); state.detach(); store.close() }
    }

    @Test fun cancellationAfterAutocommitKeepsTheReceiptAndReturningRows() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val allowCommitResponse = CompletableDeferred<Unit>()
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                val response = store.executeTransaction(request)
                if (request.commit) allowCommitResponse.await()
                return response
            }
        }
        try {
            withQueuedConsole(transport) { state, ui ->
                var storeRefreshes = 0
                state.onStoreChanged = { storeRefreshes++ }
                state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1) RETURNING __version")
                state.run(0)
                allowCommitResponse.complete(Unit)
                val completion = ui.nextCompletion()
                val committed = store.execute(ConsoleItem.scan(allowTableScan = true)).values.single()

                state.cancel()
                completion.run()

                assertEquals("Affected rows: 1", state.message)
                assertEquals(SqlValue.UInt64(committed.lastVersion), state.rows.single()[0])
                assertNull(state.pendingCommit)
                assertFalse(state.writeInFlight)
                assertEquals(1, storeRefreshes)
            }
        } finally { store.close() }
    }

    @Test fun cancellationDuringStagingDoesNotSubmitACommit() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val staging = CompletableDeferred<Unit>()
        val commitSubmitted = CompletableDeferred<Unit>()
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                if (request.commit) commitSubmitted.complete(Unit)
                if (!request.commit && request.requests.isNotEmpty()) {
                    staging.complete(Unit)
                    awaitCancellation()
                }
                return store.executeTransaction(request)
            }
        }
        try {
            withQueuedConsole(transport) { state, ui ->
                state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1)")
                state.run(0)
                withTimeout(5000) { staging.await() }
                state.cancel()
                ui.nextCompletion().run()

                assertEquals("Write cancelled before commit.", state.message)
                assertFalse(commitSubmitted.isCompleted)
                assertTrue(store.execute(ConsoleItem.scan(allowTableScan = true)).values.isEmpty())
                assertNull(state.pendingCommit)
                assertFalse(state.writeInFlight)
            }
        } finally { store.close() }
    }

    @Test fun cancellationAfterCommitSubmissionRetainsTheSameAutocommitOrExplicitRequest() = runBlocking {
        for (explicit in listOf(false, true)) {
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
            val commits = mutableListOf<TransactionRequest>()
            val firstCommit = CompletableDeferred<Unit>()
            val allowResolvedResponse = CompletableDeferred<Unit>()
            val transport = object : IsDataStore by store, TransactionalDataStore by store {
                override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                    if (request.commit) commits += request
                    val result = store.executeTransaction(request)
                    if (request.commit && commits.size == 1) {
                        firstCommit.complete(Unit)
                        awaitCancellation()
                    }
                    if (request.commit) allowResolvedResponse.await()
                    return result
                }
            }
            try {
                withQueuedConsole(transport) { state, ui ->
                    if (explicit) {
                        state.updateEditor("BEGIN")
                        state.run(0)
                        ui.finish(state)
                    }
                    state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1)")
                    state.run(0)
                    if (explicit) {
                        ui.finish(state)
                        state.updateEditor("COMMIT")
                        state.run(0)
                    }
                    withTimeout(5000) { firstCommit.await() }
                    state.cancel()
                    ui.nextCompletion().run()

                    val retained = assertNotNull(state.pendingCommit)
                    assertEquals(TransactionState.OutcomeUnknown, retained.state)
                    assertTrue(state.message.startsWith("Commit outcome unknown."))
                    state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (2)")
                    state.run(0)
                    assertFalse(state.running)
                    assertEquals(1, commits.size)
                    state.resolveCommit()
                    allowResolvedResponse.complete(Unit)
                    val completion = ui.nextCompletion()
                    assertEquals(TransactionState.Committed, retained.state)
                    state.cancel()
                    completion.run()

                    assertEquals("Commit confirmed.", state.message)
                    assertNull(state.error)
                    assertNull(state.pendingCommit)
                    assertFalse(state.transactionActive)
                    assertEquals(2, commits.size)
                    assertSame(commits.first(), commits.last())
                    assertEquals(1, store.execute(ConsoleItem.scan(allowTableScan = true)).values.size)
                }
            } finally { store.close() }
        }
    }

    @Test fun cancelledCommitResolutionKeepsAnUnansweredRequestAndPublishesAConfirmedAbort() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val commits = mutableListOf<TransactionRequest>()
        val resolving = CompletableDeferred<Unit>()
        val allowAbortedResponse = CompletableDeferred<Unit>()
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                if (request.commit) {
                    commits += request
                    when (commits.size) {
                        1 -> error("Lost the first submission")
                        2 -> {
                            resolving.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
                val response = store.executeTransaction(request)
                if (request.commit && commits.size == 3) allowAbortedResponse.await()
                return response
            }
        }
        try {
            val independentSql = MarykSql.create(store)
            independentSql.execute("INSERT INTO ConsoleItem (id, name) VALUES (1, 'before')")
            withQueuedConsole(transport) { state, ui ->
                state.updateEditor("UPDATE ConsoleItem SET name = 'pending' WHERE id = 1")
                state.run(0)
                ui.finish(state)
                val retained = assertNotNull(state.pendingCommit)
                state.resolveCommit()
                withTimeout(5000) { resolving.await() }
                state.cancel()
                ui.nextCompletion().run()
                assertSame(retained, state.pendingCommit)
                assertTrue(state.message.startsWith("Commit outcome unknown."))

                independentSql.execute("UPDATE ConsoleItem SET name = 'other write' WHERE id = 1")
                state.resolveCommit()
                allowAbortedResponse.complete(Unit)
                val completion = ui.nextCompletion()
                assertEquals(TransactionState.Aborted, retained.state)
                state.cancel()
                completion.run()

                assertEquals("Commit Aborted.", state.message)
                assertNull(state.pendingCommit)
                state.resolveCommit()
                assertFalse(state.running)
                assertEquals(3, commits.size)
                commits.forEach { assertSame(commits.first(), it) }
                assertEquals("other write", store.execute(ConsoleItem.scan(allowTableScan = true)).values.single().values { name })
                state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (2)")
                state.run(0)
                ui.finish(state)
                assertEquals("Affected rows: 1", state.message)
            }
        } finally { store.close() }
    }

    @Test fun writesRejectReadConsistencyOptionsAndParametersAreStrict() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        try {
            state.attach(store)
            state.writeMode = true
            state.snapshot = true
            state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1)")
            state.run(0)
            assertFalse(state.running)
            assertTrue(state.error.orEmpty().contains("Turn off writes"))
            state.writeMode = false
            state.snapshot = false
            state.updateEditor("SELECT ?")
            state.updateParameter(0, SqlParameterInput(SqlParameterKind.BOOLEAN, "not-a-bool"))
            state.run(1)
            assertTrue(state.error.orEmpty().contains("Parameter 1"))
        } finally { state.detach(); store.close() }
    }
    @Test fun uncertainWritesMustResolveBeforeAnotherWrite() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        var lose = true
        val transport = object : IsDataStore by store, TransactionalDataStore by store {
            override suspend fun executeTransaction(request: TransactionRequest) = store.executeTransaction(request).also {
                if (request.commit && lose) { lose = false; error("Lost response") }
            }
        }
        val state = SqlConsoleState(this)
        try {
            state.attach(transport)
            state.writeMode = true
            state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (1) RETURNING id")
            state.run(0)
            state.finished()
            assertNotNull(state.pendingCommit)
            state.updateEditor("INSERT INTO ConsoleItem (id) VALUES (2)")
            state.run(0)
            assertFalse(state.running)
            assertTrue(state.error.orEmpty().contains("Resolve"))
            state.resolveCommit()
            state.finished()
            assertEquals(null, state.pendingCommit)
            assertEquals("Commit confirmed.", state.message)
            state.writeMode = false
            state.updateEditor("SELECT id FROM ConsoleItem")
            state.run(0)
            state.finished()
            assertEquals(listOf(SqlValue.UInt64(1u)), state.rows.map { it[0] })
        } finally { state.detach(); store.close() }
    }

    @Test
    fun consoleRetainsExplicitTransactionsAndRollsBackAtDetach() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to ConsoleItem))
        val state = SqlConsoleState(this)
        suspend fun run(text: String, write: Boolean) {
            state.updateEditor(text); state.writeMode = write; state.run(0); state.finished()
            assertEquals(null, state.error, state.message)
        }
        try {
            state.attach(store)
            run("BEGIN", true); assertTrue(state.transactionActive)
            run("INSERT INTO ConsoleItem (id, name) VALUES (1, 'Ada')", true)
            run("SELECT name FROM ConsoleItem", false); assertEquals(SqlValue.Text("Ada"), state.rows.single()[0])
            run("COMMIT", true); assertFalse(state.transactionActive)
            run("BEGIN", true)
            run("UPDATE ConsoleItem SET name = 'staged' WHERE id = 1", true)
            state.detach(); state.attach(store)
            run("SELECT name FROM ConsoleItem", false); assertEquals(SqlValue.Text("Ada"), state.rows.single()[0])
        } finally { state.detach(); store.close() }
    }

}
