package io.maryk.app.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.properties.types.Decimal
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.DISPATCHER as storeDispatcher
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.TransactionCancellationException
import maryk.datastore.shared.TransactionState
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal
import maryk.sql.SqlSession
import maryk.sql.SqlSessionResult
import maryk.sql.SqlStatementKind
import maryk.sql.prepareMutation
import maryk.sql.sqlStatementKind
import maryk.sql.session
import maryk.sql.MarykSql
import maryk.sql.SqlCatalog
import maryk.sql.SqlColumn
import maryk.sql.SqlConsistency
import maryk.sql.SqlErrorCode
import maryk.sql.SqlException
import maryk.sql.SqlExecutionSummary
import maryk.sql.SqlOptions
import maryk.sql.SqlQueryPlan
import maryk.sql.SqlReadOptions
import maryk.sql.SqlRow
import maryk.sql.SqlType
import maryk.sql.SqlValue

internal enum class SqlParameterKind { TEXT, INTEGER, UNSIGNED, DECIMAL, FLOAT, BOOLEAN, DATE, TIME, TIMESTAMP, NULL }

internal data class SqlParameterInput(val kind: SqlParameterKind = SqlParameterKind.TEXT, val text: String = "") {
    fun value(): SqlValue = when (kind) {
        SqlParameterKind.TEXT -> SqlValue.Text(text)
        SqlParameterKind.INTEGER -> SqlValue.Int64(text.toLong())
        SqlParameterKind.UNSIGNED -> SqlValue.UInt64(text.toULong())
        SqlParameterKind.DECIMAL -> SqlValue.Exact(Decimal.parse(text))
        SqlParameterKind.FLOAT -> SqlValue.Float64(text.toDouble())
        SqlParameterKind.BOOLEAN -> SqlValue.Bool(when (text.lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("Use true or false")
        })
        SqlParameterKind.DATE -> SqlValue.Date(LocalDate.parse(text))
        SqlParameterKind.TIME -> SqlValue.Time(LocalTime.parse(text))
        SqlParameterKind.TIMESTAMP -> SqlValue.Timestamp(LocalDateTime.parse(text.replace(' ', 'T')))
        SqlParameterKind.NULL -> SqlValue.Null
    }
}

/** One console per browser connection. Reopening the modal retains the draft and results. */
class SqlConsoleState(private val scope: CoroutineScope) {
    internal var onStoreChanged: () -> Unit = {}

    var editor by mutableStateOf(TextFieldValue("SELECT 1"))
        private set
    internal var editRejected by mutableStateOf(false)
        private set
    private var editorRevision = 0L
    internal var parameters by mutableStateOf<List<SqlParameterInput>>(emptyList())
        private set
    private var suppliedParameters by mutableStateOf<Set<Int>>(emptySet())
    var writeMode by mutableStateOf(false)
    var snapshot by mutableStateOf(false)
    var includeDeleted by mutableStateOf(false)
    var pendingCommit by mutableStateOf<Transaction?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var writeInFlight by mutableStateOf(false)
        private set
    var columns by mutableStateOf<List<SqlColumn>>(emptyList())
        private set
    var rows by mutableStateOf<List<SqlRow>>(emptyList())
        private set
    var summary by mutableStateOf<SqlExecutionSummary?>(null)
        private set
    internal var queryPlan by mutableStateOf<SqlQueryPlan?>(null)
        private set
    var message by mutableStateOf("Run a query against the connected store.")
        private set
    private var executedDraft by mutableStateOf<SqlDraft?>(null)
    internal val hasExecution get() = executedDraft != null
    internal val showingEarlierExecution: Boolean
        get() = executedDraft?.let { previous ->
            // Explain prepares the SQL without binding parameter values or executing a read.
            if (queryPlan != null) previous.statement != editor.text else previous != snapshotDraft()
        } == true
    var error by mutableStateOf<String?>(null)
        private set
    var errorPosition by mutableStateOf<Int?>(null)
        private set
    var catalog by mutableStateOf<SqlCatalog?>(null)
        private set
    var supportsSnapshot by mutableStateOf(false)
        private set
    var transactionActive by mutableStateOf(false)
        private set
    private var session: SqlSession? = null
    private var sql: MarykSql? = null
    private var job: Job? = null
    private var generation = 0
    private var readContextGeneration = 0
    private var lastRunWasRead = false

    fun attach(store: IsDataStore) {
        detach()
        try {
            val facade = MarykSql.create(store, options = SqlOptions(
                allowTableScan = true, maxResultRows = 10_000, maxBufferedBytes = RESULT_BYTES,
            ))
            sql = facade
            session = facade.session()
            catalog = facade.catalog
            supportsSnapshot = facade.capabilities.historicalReads
            message = "Ready. Results are limited to 10,000 rows and 4 MiB."
        } catch (failure: Exception) {
            failure.rethrowIfFatal()
            error = failure.message ?: "Could not load the SQL catalog"
        }
    }

    fun detach() {
        generation++
        job?.cancel()
        val oldSession = session
        session = null
        transactionActive = false
        if (oldSession?.activeTransaction != null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try { oldSession.close() }
                catch (failure: IllegalStateException) {
                    val oldTransaction = oldSession.activeTransaction?.transaction
                    if (oldTransaction?.state == TransactionState.OutcomeUnknown) pendingCommit = oldTransaction else throw failure
                }
            }
        }
        job = null
        sql = null
        catalog = null
        running = false
        writeInFlight = false
        lastRunWasRead = false
        columns = emptyList()
        rows = emptyList()
        summary = null
        queryPlan = null
        executedDraft = null
        error = null
        errorPosition = null
        parameters = emptyList()
        suppliedParameters = emptySet()
        writeMode = false
        editRejected = false
        snapshot = false
        includeDeleted = false
        supportsSnapshot = false
        message = "Connect a store to run SQL."
    }

    internal suspend fun finishForWindowClose(): Result<Unit> {
        job?.cancelAndJoin()
        val current = session
        if (current?.activeTransaction == null) return Result.success(Unit)
        return runCatchingNonFatal {
            withContext(Dispatchers.IO + NonCancellable) { current.close() }
        }.onFailure {
            val transaction = current.activeTransaction?.transaction
            if (transaction?.state == TransactionState.OutcomeUnknown) pendingCommit = transaction
        }
    }

    internal fun updateParameter(index: Int, input: SqlParameterInput) {
        editParameter(index) { input }
        if (input.kind != SqlParameterKind.NULL) suppliedParameters = suppliedParameters + index
    }

    internal fun updateParameterType(index: Int, kind: SqlParameterKind) {
        editParameter(index) { it.copy(kind = kind) }
    }

    private fun editParameter(index: Int, transform: (SqlParameterInput) -> SqlParameterInput) {
        if (index >= parameters.size) initializeParameters(index + 1)
        val values = parameters.toMutableList()
        values[index] = transform(values[index])
        parameters = values
    }

    internal fun hasParameterValue(index: Int): Boolean {
        val input = parameters.getOrNull(index) ?: return false
        return index in suppliedParameters || input.kind == SqlParameterKind.NULL
    }

    internal fun hasParameterValues(count: Int): Boolean = (0 until count).all(::hasParameterValue)

    fun updateEditor(text: String, selection: TextRange = TextRange(text.length)) {
        updateEditor(TextFieldValue(text, selection))
    }

    internal fun updateEditor(value: TextFieldValue) {
        if (value.text.length > 65_536) {
            editRejected = true
            return
        }
        if (value.text != editor.text) {
            editRejected = false
            editorRevision++
            parameters = emptyList()
            suppliedParameters = emptySet()
            error = null
            errorPosition = null
        }
        editor = value
    }

    internal fun keepCurrentStatement() {
        editRejected = false
    }

    internal fun initializeParameters(count: Int) {
        val text = editor.text
        val current = parameters
        if (count == current.size) return
        val inferred = runCatchingNonFatal {
            if (sqlStatementKind(text) == SqlStatementKind.MUTATION) sql?.prepareMutation(text)?.parameters.orEmpty()
            else sql?.prepare(text)?.parameters.orEmpty()
        }.getOrElse { emptyList() }
        suppliedParameters = suppliedParameters.filterTo(mutableSetOf()) { it < count }
        parameters = List(count) { index -> current.getOrNull(index) ?: SqlParameterInput(when (inferred.getOrNull(index)?.type) {
            SqlType.BOOLEAN -> SqlParameterKind.BOOLEAN
            SqlType.INT64 -> SqlParameterKind.INTEGER
            SqlType.UINT64 -> SqlParameterKind.UNSIGNED
            SqlType.DECIMAL -> SqlParameterKind.DECIMAL
            SqlType.FLOAT64 -> SqlParameterKind.FLOAT
            SqlType.DATE -> SqlParameterKind.DATE
            SqlType.TIME -> SqlParameterKind.TIME
            SqlType.TIMESTAMP -> SqlParameterKind.TIMESTAMP
            else -> SqlParameterKind.TEXT
        }) }
    }

    fun selectError() {
        errorPosition?.coerceIn(0, editor.text.length)?.let { position ->
            updateEditor(editor.text, TextRange(position, (position + 1).coerceAtMost(editor.text.length)))
        }
    }

    fun cancel() { job?.cancel() }

    internal fun invalidateReadContext() {
        readContextGeneration += 1
        if (!lastRunWasRead) return
        if (running) job?.cancel()
        columns = emptyList()
        rows = emptyList()
        summary = null
        queryPlan = null
        executedDraft = null
        error = null
        errorPosition = null
        message = "Run a query to refresh results."
    }

    fun resolveCommit() {
        if (running) return
        val transaction = pendingCommit ?: return
        val currentSession = session?.takeIf { it.activeTransaction?.transaction === transaction }
        val ticket = generation
        if (lastRunWasRead) invalidateReadContext()
        lastRunWasRead = false
        running = true
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var receipt: TransactionResponse? = null
            var resolutionError: String? = null
            try {
                withContext(storeDispatcher) {
                    // Record the receipt before the cancellable handoff back to the UI.
                    receipt = currentSession?.resolveCommit() ?: transaction.resolveCommit()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.rethrowIfFatal()
                resolutionError = failure.message ?: "Could not resolve the commit."
            } finally {
                if (generation == ticket) {
                    val result = receipt
                    val committed = result?.status == TransactionStatus.Committed
                    message = when (result?.status) {
                        null, TransactionStatus.OutcomeUnknown -> UNCERTAIN_COMMIT
                        TransactionStatus.Committed -> "Commit confirmed."
                        else -> "Commit ${result.status.name}."
                    }
                    error = if (committed) null else resolutionError ?: result?.message ?: result?.failure?.toString()
                    if (result != null && result.status != TransactionStatus.OutcomeUnknown) pendingCommit = null
                    transactionActive = session?.activeTransaction != null
                    running = false
                    job = null
                    if (committed) onStoreChanged()
                }
            }
        }
    }

    fun run(parameterCount: Int, explain: Boolean = false, atVersion: ULong? = null) =
        runStatement(parameterCount, explain, atVersion, allowCutoffWithoutSnapshot = false)

    internal fun runAtHistoricalCutoff(parameterCount: Int, explain: Boolean, version: ULong) =
        runStatement(parameterCount, explain, version, allowCutoffWithoutSnapshot = true)

    private fun runStatement(parameterCount: Int, explain: Boolean, atVersion: ULong?, allowCutoffWithoutSnapshot: Boolean) {
        if (running || editRejected) return
        val facade = sql ?: return
        val currentSession = session
        val draft = snapshotDraft()
        val statement = draft.statement
        val writing = draft.writeMode
        if (writing && pendingCommit != null) {
            error = "Resolve the previous commit before running another write."
            return
        }
        if (writing && (explain || snapshot || includeDeleted || atVersion != null)) {
            error = "Turn off writes to use Explain, time travel, snapshots, or include deleted."
            return
        }
        if (!explain && !hasParameterValues(parameterCount)) {
            error = if (writing) "Set the parameters for this statement before running a write."
            else "Set the parameters for this statement before running the query."
            return
        }
        val values = if (explain) emptyList() else try {
            List(parameterCount) { index ->
                try {
                    draft.parameters[index].value()
                } catch (failure: IllegalArgumentException) {
                    throw IllegalArgumentException("Parameter ${index + 1}: ${failure.message}")
                }
            }
        } catch (failure: IllegalArgumentException) {
            error = failure.message
            return
        }
        val readOptions = SqlReadOptions(
            consistency = atVersion?.let(SqlConsistency::AtVersion) ?: if (snapshot) SqlConsistency.Snapshot else SqlConsistency.Current,
            filterSoftDeleted = !includeDeleted,
        )
        val ticket = ++generation
        val readContext = readContextGeneration
        val submittedEditorRevision = editorRevision
        lastRunWasRead = !writing
        running = true
        writeInFlight = writing
        error = null
        errorPosition = null
        rows = emptyList()
        columns = emptyList()
        summary = null
        queryPlan = null
        executedDraft = draft
        message = if (writing) "Writing…" else "Running…"
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val collected = mutableListOf<SqlRow>()
            var resultColumns = emptyList<SqlColumn>()
            var resultSummary: SqlExecutionSummary? = null
            var resultPlan: SqlQueryPlan? = null
            var resultMessage = "Completed"
            var resultError: String? = null
            var position: Int? = null
            var storeChanged = false
            var writeCompleted = false
            var autocommit: Transaction? = null
            var unresolvedTransaction: Transaction? = null
            try {
                // Autocommit uses the store dispatcher internally. Keep its result on that dispatcher
                // until we record it, so cancellation cannot discard a receipt between worker contexts.
                withContext(if (writing) storeDispatcher else Dispatchers.Default) {
                    if (writing && sqlStatementKind(statement) == SqlStatementKind.CONTROL) {
                        val control = checkNotNull(currentSession).execute(statement, values) as SqlSessionResult.Control
                        resultMessage = control.command + (control.commit?.let { ": ${it.status}" } ?: "")
                        storeChanged = control.commit?.status == TransactionStatus.Committed
                        if (control.commit?.status == TransactionStatus.OutcomeUnknown) unresolvedTransaction = currentSession.activeTransaction?.transaction
                        control.commit?.let { commit -> if (commit.status != TransactionStatus.Committed) resultError = commit.message ?: resultMessage }
                    } else if (writing) {
                        val result = currentSession?.activeTransaction?.execute(statement, values)
                            ?: facade.execute(statement, values) { autocommit = it }
                        storeChanged = result.response.status == AtomicStatus.Committed
                        if (result.response.status == AtomicStatus.OutcomeUnknown) unresolvedTransaction = result.transaction
                        resultMessage = if (result.response.status == AtomicStatus.Committed) "Affected rows: ${result.affectedRows}"
                            else if (result.response.status == AtomicStatus.Staged) "Staged: ${result.affectedRows} affected rows"
                            else result.response.status.name
                        resultError = if (result.response.status in setOf(AtomicStatus.Committed, AtomicStatus.Staged)) null
                            else "${result.response.status}: ${result.response.message ?: result.response.failure ?: "Write was not confirmed"}"
                        result.returning.singleOrNull()?.let { returned ->
                            resultColumns = returned.columns
                            collected.addAll(returned.rows)
                        }
                    } else {
                        val prepared = currentSession?.activeTransaction?.prepare(statement) ?: facade.prepare(statement)
                        if (explain) {
                            resultMessage = prepared.explain()
                            resultPlan = prepared.explainPlan()
                        } else {
                            resultColumns = prepared.columns
                            val execution = if (allowCutoffWithoutSnapshot && atVersion != null) {
                                prepared.executeAtHistoricalCutoff(atVersion, values, readOptions.filterSoftDeleted)
                            } else prepared.execute(values, readOptions)
                            var bytes = 0L
                            try {
                                execution.rows.collect { row ->
                                    val size = 64L + row.values.sumOf { 32L + sqlCellText(it).length * 2L }
                                    if (size > RESULT_BYTES - bytes) throw SqlException(SqlErrorCode.LIMIT, "Displayed results exceed 4 MiB")
                                    bytes += size
                                    collected += row
                                }
                            } finally { resultSummary = execution.awaitCompletion() }
                            resultMessage = if (collected.size == 1) "1 row" else "${collected.size} rows"
                        }
                    }
                    writeCompleted = writing
                }
            } catch (cancelled: CancellationException) {
                if (!writing) {
                    resultMessage = "Cancelled. ${collected.size} partial rows."
                } else if (!writeCompleted) {
                    val transaction = autocommit ?: currentSession?.activeTransaction?.transaction
                        ?: (cancelled as? TransactionCancellationException)?.transaction
                    when (transaction?.state) {
                        TransactionState.Committed -> {
                            storeChanged = true
                            resultMessage = "Commit confirmed."
                        }
                        TransactionState.OutcomeUnknown -> unresolvedTransaction = transaction
                        TransactionState.Aborted -> resultMessage = "Write cancelled. No changes were committed."
                        else -> resultMessage = "Write cancelled before commit."
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                failure.rethrowIfFatal()
                resultError = failure.message ?: "SQL failed"
                position = (failure as? SqlException)?.position
                resultMessage = "Failed. ${collected.size} partial rows."
            } finally {
                if (generation == ticket) {
                    if (unresolvedTransaction != null) pendingCommit = unresolvedTransaction
                    transactionActive = session?.activeTransaction != null
                    if (writing || readContext == readContextGeneration) {
                        rows = collected.toList()
                        columns = resultColumns
                        summary = resultSummary
                        queryPlan = resultPlan
                        message = if (unresolvedTransaction != null) UNCERTAIN_COMMIT else resultMessage
                        if (editorRevision == submittedEditorRevision) {
                            error = resultError
                            errorPosition = position
                        }
                    }
                    running = false
                    writeInFlight = false
                    job = null
                    if (storeChanged || unresolvedTransaction != null) onStoreChanged()
                }
            }
        }
    }

    private fun snapshotDraft() = SqlDraft(editor.text, parameters, writeMode, snapshot, includeDeleted)

    companion object {
        private const val RESULT_BYTES = 4L * 1024 * 1024
        private const val UNCERTAIN_COMMIT = "Commit outcome unknown. Resolve the retained transaction before retrying."
    }
}

private data class SqlDraft(
    val statement: String,
    val parameters: List<SqlParameterInput>,
    val writeMode: Boolean,
    val snapshot: Boolean,
    val includeDeleted: Boolean,
)

internal fun sqlCellText(value: SqlValue): String = when (value) {
    SqlValue.Null -> "NULL"
    is SqlValue.Text -> "'${value.value.replace("'", "''")}'"
    is SqlValue.Bool -> value.value.toString()
    is SqlValue.Int64 -> value.value.toString()
    is SqlValue.UInt64 -> value.value.toString()
    is SqlValue.Exact -> value.value.toString()
    is SqlValue.Float64 -> value.value.toString()
    is SqlValue.Binary -> value.value.toString()
    is SqlValue.Date -> value.value.toString()
    is SqlValue.Time -> value.value.toString()
    is SqlValue.Timestamp -> value.value.toString()
    is SqlValue.Key -> value.value.toString()
    is SqlValue.Collection -> value.toString()
    is SqlValue.Enum -> value.name
}
