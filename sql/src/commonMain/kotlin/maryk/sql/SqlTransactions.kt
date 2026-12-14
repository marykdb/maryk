package maryk.sql

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.ConditionalSnapshotVersionProvider
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.TransactionException
import maryk.datastore.shared.TransactionResult
import maryk.datastore.shared.TransactionSavepoint
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.supportsSnapshotVersion
import maryk.datastore.shared.transaction
import maryk.sql.syntax.DEFAULT_MAX_SQL_TOKENS
import maryk.sql.syntax.SqlLexer
import maryk.sql.syntax.SqlToken
import maryk.sql.syntax.SqlParseException
import maryk.sql.syntax.SqlTokenKind

internal class SqlTransactionStore(
    private val delegate: IsDataStore,
    private val transaction: Transaction,
    val snapshotOnly: Boolean = false,
) :
    IsDataStore by delegate, AtomicDataStore, TransactionalDataStore, ConditionalSnapshotVersionProvider {
    val readOnly get() = transaction.readOnly
    override val supportsSnapshotVersion get() = delegate.supportsSnapshotVersion
    override suspend fun captureSnapshotVersion() = delegate.captureSnapshotVersion()
    override val atomicCapabilities get() = requireNotNull(transactionCapabilities).storage
    override val supportsAtomicRequests = true
    override val transactionCapabilities get() = (delegate as TransactionalDataStore).transactionCapabilities
    override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP =
        transaction.execute(request).response
    suspend fun <DM : IsRootDataModel, RP : ValuesResponse<DM>> executeCommittedRead(request: IsFetchRequest<DM, RP>): RP =
        if (snapshotOnly) transaction.snapshotFetch(request) else transaction.executeCommittedRead(request)
    override suspend fun executeAtomic(request: AtomicRequest) = transaction.executeAtomic(request)
    override suspend fun executeTransaction(request: TransactionRequest) = transaction.executeBatch(request.requests)
    // executeBatch returns only the new responses, in request order, after
    // evaluating them against the same staged journal as execute().
    @Suppress("UNCHECKED_CAST")
    suspend fun <DM : IsRootDataModel> scanBatch(requests: List<ScanRequest<DM>>): List<ValuesResponse<DM>> =
        transaction.executeBatch(requests).responses as List<ValuesResponse<DM>>
    override suspend fun close() { transaction.rollback() }
}

internal fun TransactionException.asSnapshotError(): SqlException {
    val code = when (response.failure?.code) {
        AtomicFailureCode.LimitExceeded, AtomicFailureCode.Expired -> SqlErrorCode.LIMIT
        else -> SqlErrorCode.CONSISTENCY
    }
    return SqlException(code, message ?: "The read snapshot is unavailable", cause = this)
}

internal suspend fun <DM : IsRootDataModel, RP : ValuesResponse<DM>> Transaction.snapshotFetch(
    request: IsFetchRequest<DM, RP>,
): RP = try {
    executeCommittedRead(request)
} catch (error: TransactionException) {
    throw error.asSnapshotError()
}

/** Queries in one read-only revision. Prepared queries must be collected inside [readSnapshot]. */
class SqlReadSnapshot internal constructor(private val sql: MarykSql, private val transaction: Transaction) {
    // Each fetch is serialized by Transaction. Holding the SQL writer lock across emit
    // would deadlock a collector that runs a second query on this read-only view.
    fun prepare(statement: String): PreparedSqlQuery = sql.prepare(statement).inScope(null, transaction::ensureSqlActive)

    suspend fun query(
        statement: String,
        parameters: List<SqlValue> = emptyList(),
        readOptions: SqlReadOptions = SqlReadOptions(),
    ): SqlResult {
        val owned = snapshotSqlParameters(parameters)
        transaction.ensureSqlActive()
        return sql.query(statement, owned, readOptions)
    }
}

/**
 * Pin one datastore revision for a report, including on stores without historical reads.
 * A changed revision fails the next fetch instead of combining pages from different views.
 * No physical transaction is held across caller suspensions and no commit receipt is written.
 */
suspend fun <T> MarykSql.readSnapshot(block: suspend (SqlReadSnapshot) -> T): T {
    if (dataStore is SqlTransactionStore || currentTransaction(dataStore) != null) {
        throw SqlException(SqlErrorCode.EXECUTION_STATE, "Use the existing transaction for reads inside its scope")
    }
    val transaction = try {
        dataStore.beginTransaction(readOnly = true)
    } catch (error: TransactionException) {
        throw error.asSnapshotError()
    }
    try {
        val view = MarykSql.create(SqlTransactionStore(dataStore, transaction, snapshotOnly = true), catalog, options)
        val snapshot = SqlReadSnapshot(view, transaction)
        return coroutineScope { block(snapshot) }
    } finally {
        withContext(NonCancellable) { transaction.rollback() }
    }
}

private suspend fun Transaction.ensureSqlActive() {
    try { ensureActive() }
    catch (error: TransactionException) {
        throw SqlException(SqlErrorCode.EXECUTION_STATE, error.message ?: "Transaction is unavailable", cause = error)
    }
}

/** Current queries and RETURNING observe staged writes. Historical queries observe committed data. */
class SqlTransaction internal constructor(val transaction: Transaction, private val sql: MarykSql) {
    private val lock = Mutex()
    private suspend fun active() = transaction.ensureSqlActive()
    fun prepareMutation(statement: String): PreparedSqlMutation = sql.prepareMutation(statement).inScope(lock, ::active)
    fun prepare(statement: String): PreparedSqlQuery = sql.prepare(statement).inScope(lock, ::active)
    suspend fun query(statement: String, parameters: List<SqlValue> = emptyList(), readOptions: SqlReadOptions = SqlReadOptions()): SqlResult =
        queryWithOwnedParameters(statement, snapshotSqlParameters(parameters), readOptions)
    internal suspend fun queryWithOwnedParameters(statement: String, parameters: List<SqlValue>, readOptions: SqlReadOptions): SqlResult =
        lock.withLock { active(); sql.query(statement, parameters, readOptions) }
    internal suspend fun prepareOwnedMutation(statement: String, parameters: List<SqlValue>, parsed: BoundMutation? = null) =
        SqlAtomicWriter(sql).prepareTransaction(transaction.id, statement, parameters, parsed)
    suspend fun execute(statement: String, parameters: List<SqlValue> = emptyList()): SqlAtomicWriteResult =
        executeWithOwnedParameters(statement, snapshotSqlParameters(parameters))
    internal suspend fun executeWithOwnedParameters(statement: String, parameters: List<SqlValue>): SqlAtomicWriteResult =
        lock.withLock { active(); prepareOwnedMutation(statement, parameters).execute() }
    suspend fun savepoint(): TransactionSavepoint = lock.withLock { transaction.savepoint() }
    suspend fun rollbackTo(savepoint: TransactionSavepoint) = lock.withLock { transaction.rollbackTo(savepoint) }
    suspend fun release(savepoint: TransactionSavepoint) = lock.withLock { transaction.release(savepoint) }
    suspend fun commit(): TransactionResponse = lock.withLock { transaction.commit() }
    suspend fun rollback() = lock.withLock { transaction.rollback() }
}

suspend fun MarykSql.beginTransaction(readOnly: Boolean = false): SqlTransaction {
    val tx = dataStore.beginTransaction(readOnly = readOnly)
    return SqlTransaction(tx, MarykSql.create(SqlTransactionStore(dataStore, tx), catalog, options))
}

suspend fun <T> MarykSql.transaction(readOnly: Boolean = false, block: suspend (SqlTransaction) -> T): TransactionResult<T> = dataStore.transaction(readOnly) { tx ->
    block(SqlTransaction(tx, MarykSql.create(SqlTransactionStore(dataStore, tx), catalog, options)))
}

sealed interface SqlSessionResult {
    data class Query(val result: SqlResult) : SqlSessionResult
    data class Mutation(val result: SqlAtomicWriteResult) : SqlSessionResult
    data class Control(val command: String, val commit: TransactionResponse? = null) : SqlSessionResult
}

/** One sequential connection-style scope. Closing rolls back a transaction that has not submitted commit. */
class SqlSession internal constructor(private val sql: MarykSql) {
    private val lock = Mutex()
    private var current: SqlTransaction? = null
    private val savepoints = linkedMapOf<String, TransactionSavepoint>()
    val activeTransaction: SqlTransaction? get() = current

    suspend fun execute(statement: String, parameters: List<SqlValue> = emptyList(), readOptions: SqlReadOptions = SqlReadOptions()): SqlSessionResult {
        val ownedParameters = snapshotSqlParameters(parameters)
        return lock.withLock { executeLocked(statement, ownedParameters, readOptions) }
    }

    private suspend fun executeLocked(statement: String, parameters: List<SqlValue>, readOptions: SqlReadOptions): SqlSessionResult {
        val scanned = try { SqlLexer(statement, DEFAULT_MAX_SQL_TOKENS).tokenize { it.statementKind() == SqlStatementKind.CONTROL } }
        catch (error: SqlParseException) { throw error.toSqlException() }
        val end = scanned.lastIndex
        val tokens = scanned.subList(0, if (scanned.getOrNull(end - 1)?.isSymbol(";") == true) end - 1 else end)
        val first = tokens.firstOrNull() ?: throw SqlException(SqlErrorCode.SYNTAX, "Empty SQL statement")
        fun syntax(): Nothing = throw SqlException(SqlErrorCode.SYNTAX, "Invalid transaction command", first.position)
        fun tx() = current ?: throw SqlException(SqlErrorCode.EXECUTION_STATE, "No transaction is active")
        fun name(index: Int): String {
            val token = tokens.getOrNull(index) ?: syntax()
            if (token.kind != SqlTokenKind.IDENTIFIER && token.kind != SqlTokenKind.QUOTED_IDENTIFIER) syntax()
            return if (token.kind == SqlTokenKind.QUOTED_IDENTIFIER) token.text else asciiLower(token.text)
        }
        val kind = first.statementKind()
        if (kind == SqlStatementKind.CONTROL && parameters.isNotEmpty()) throw SqlException(SqlErrorCode.PARAMETER, "Transaction commands do not accept parameters")
        when {
            first.isKeyword("BEGIN") || first.isKeyword("START") -> {
                var offset = 1
                if (tokens.getOrNull(offset)?.isKeyword("TRANSACTION") == true) offset++
                else if (first.isKeyword("START")) syntax()
                var readOnly = false
                if (tokens.getOrNull(offset)?.isKeyword("READ") == true) {
                    val mode = tokens.getOrNull(offset + 1) ?: syntax()
                    if (!mode.isKeyword("ONLY") && !mode.isKeyword("WRITE")) syntax()
                    readOnly = mode.isKeyword("ONLY")
                    offset += 2
                }
                if (offset != tokens.size) syntax()
                if (current != null) throw SqlException(SqlErrorCode.EXECUTION_STATE, "A transaction is already active")
                current = sql.beginTransaction(readOnly)
                return SqlSessionResult.Control("BEGIN")
            }
            first.isKeyword("COMMIT") -> {
                if (tokens.size != 1 && !(tokens.size == 2 && tokens[1].isKeyword("WORK"))) syntax()
                val result = tx().commit()
                if (result.status != TransactionStatus.OutcomeUnknown) { current = null; savepoints.clear() }
                return SqlSessionResult.Control("COMMIT", result)
            }
            first.isKeyword("ROLLBACK") -> {
                if (tokens.size == 1 || tokens.size == 2 && tokens[1].isKeyword("WORK")) {
                    tx().rollback(); current = null; savepoints.clear()
                    return SqlSessionResult.Control("ROLLBACK")
                }
                if (!tokens.getOrNull(1).let { it?.isKeyword("TO") == true }) syntax()
                val index = if (tokens.getOrNull(2)?.isKeyword("SAVEPOINT") == true) 3 else 2
                if (tokens.size != index + 1) syntax()
                val selected = name(index)
                tx().rollbackTo(savepoints[selected] ?: throw SqlException(SqlErrorCode.EXECUTION_STATE, "Unknown savepoint '$selected'"))
                val after = savepoints.keys.dropWhile { it != selected }.drop(1)
                after.forEach(savepoints::remove)
                return SqlSessionResult.Control("ROLLBACK TO")
            }
            first.isKeyword("SAVEPOINT") -> {
                if (tokens.size != 2) syntax()
                val selected = name(1)
                if (selected in savepoints) throw SqlException(SqlErrorCode.EXECUTION_STATE, "Savepoint '$selected' already exists")
                savepoints[selected] = tx().savepoint()
                return SqlSessionResult.Control("SAVEPOINT")
            }
            first.isKeyword("RELEASE") -> {
                val index = if (tokens.getOrNull(1)?.isKeyword("SAVEPOINT") == true) 2 else 1
                if (tokens.size != index + 1) syntax()
                val selected = name(index)
                tx().release(savepoints[selected] ?: throw SqlException(SqlErrorCode.EXECUTION_STATE, "Unknown savepoint '$selected'"))
                savepoints.keys.dropWhile { it != selected }.toList().forEach(savepoints::remove)
                return SqlSessionResult.Control("RELEASE")
            }
        }
        if (kind == SqlStatementKind.MUTATION) {
            val result = current?.executeWithOwnedParameters(statement, parameters)
                ?: sql.executeWithOwnedParameters(statement, parameters)
            return SqlSessionResult.Mutation(result)
        }
        val result = current?.queryWithOwnedParameters(statement, parameters, readOptions)
            ?: sql.query(statement, parameters, readOptions)
        return SqlSessionResult.Query(result)
    }

    suspend fun resolveCommit(): TransactionResponse = lock.withLock {
        val tx = current ?: throw SqlException(SqlErrorCode.EXECUTION_STATE, "No transaction is active")
        val result = tx.transaction.resolveCommit()
        if (result.status != TransactionStatus.OutcomeUnknown) { current = null; savepoints.clear() }
        result
    }

    suspend fun close() = lock.withLock {
        current?.rollback()
        current = null
        savepoints.clear()
    }
}

fun MarykSql.session(): SqlSession = SqlSession(this)


/** Classification uses the same lexer as execution, including leading comments. */
enum class SqlStatementKind { QUERY, MUTATION, CONTROL }

private fun SqlToken.statementKind(): SqlStatementKind = when {
    isKeyword("BEGIN") || isKeyword("START") || isKeyword("COMMIT") || isKeyword("ROLLBACK") ||
        isKeyword("SAVEPOINT") || isKeyword("RELEASE") -> SqlStatementKind.CONTROL
    isKeyword("INSERT") || isKeyword("UPDATE") || isKeyword("DELETE") || isKeyword("UNDELETE") -> SqlStatementKind.MUTATION
    else -> SqlStatementKind.QUERY
}

fun sqlStatementKind(statement: String): SqlStatementKind {
    val first = try { SqlLexer(statement, DEFAULT_MAX_SQL_TOKENS).tokenize { false }.first() }
    catch (error: SqlParseException) { throw error.toSqlException() }
    return first.statementKind()
}
