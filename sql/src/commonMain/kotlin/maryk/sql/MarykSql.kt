package maryk.sql

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.asAtomicResponse
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.transactionCapabilities
import maryk.datastore.shared.supportsSnapshotVersion
import maryk.sql.syntax.SqlParseException
import maryk.sql.syntax.SqlParser
import maryk.sql.syntax.SqlQuery

data class SqlOptions(
    val allowTableScan: Boolean = false,
    val pageSize: Int = 256,
    val maxFetchedRows: Long = 100_000,
    val maxResultRows: Long = 100_000,
    val maxBufferedBytes: Long = 16L * 1024 * 1024,
    val maxGroups: Int = 10_000,
    val maxRequests: Int = 1_000,
    val maxExecutionMillis: Long = 30_000,
    val maxExpressionSteps: Long = 10_000_000,
    val defaultSchema: String = "public",
) {
    init {
        require(pageSize in 1..100_000)
        require(maxFetchedRows > 0 && maxResultRows > 0 && maxBufferedBytes > 0)
        require(maxGroups > 0 && maxRequests > 0 && maxExecutionMillis > 0 && maxExpressionSteps > 0)
    }
}

sealed interface SqlConsistency {
    data object Current : SqlConsistency
    data object Snapshot : SqlConsistency
    data class AtVersion(val version: ULong) : SqlConsistency
}

data class SqlReadOptions(
    val consistency: SqlConsistency = SqlConsistency.Current,
    val filterSoftDeleted: Boolean = true,
)

data class SqlResult(val columns: List<SqlColumn>, val rows: List<SqlRow>)

data class SqlCapabilities(
    /** Historical SQL requires both retained versions and a store-authoritative watermark provider. */
    val historicalReads: Boolean,
    val correlatedSubqueries: Boolean = true,
    val maxPlanNodes: Int = 256,
    val maxRelationDepth: Int = 64,
    val currentReadsAreWeaklyConsistent: Boolean = true,
    val serializableTransactions: Boolean = false,
    val windowFunctions: Boolean = true,
    val collectionExpansion: Boolean = true,
    val catalogMetadata: Boolean = true,
    val embeddedScalarWrites: Boolean = true,
    val transactionalUpsert: Boolean = false,
    val scalarReturningExpressions: Boolean = true,
    val complexCollectionExpansion: Boolean = true,
    val boundedWindowFrames: Boolean = true,
    val joinedMutations: Boolean = false,
)

class MarykSql private constructor(
    internal val dataStore: IsDataStore,
    val catalog: SqlCatalog,
    val options: SqlOptions,
) {
    val capabilities = SqlCapabilities(dataStore.keepAllVersions && dataStore.supportsSnapshotVersion,
        currentReadsAreWeaklyConsistent = dataStore !is SqlTransactionStore,
        serializableTransactions = dataStore.transactionCapabilities != null,
        transactionalUpsert = dataStore.transactionCapabilities != null,
        joinedMutations = dataStore.transactionCapabilities != null,
        embeddedScalarWrites = supportsAtomicWrites || dataStore.transactionCapabilities != null,
        scalarReturningExpressions = supportsAtomicWrites || dataStore.transactionCapabilities != null)

    /** Parse and bind without reading records. A prepared query can be executed repeatedly. */
    fun prepare(statement: String): PreparedSqlQuery {
        val parsed = try { SqlParser(statement).parse() } catch (error: SqlParseException) { throw error.toSqlException() }
        return prepare(parsed)
    }

    internal fun prepare(parsed: SqlQuery, state: BindingState = BindingState()): PreparedSqlQuery {
        val bound = SqlBinder(catalog, options, state).bind(parsed)
        val seen = mutableSetOf<BoundQuery>()
        fun checkTables(query: BoundQuery) {
            if (!seen.add(query)) return
            query.sources.mapNotNull { it.table }.forEach { table ->
                if (dataStore.dataModelsById.values.none { it === table.model }) throw SqlException(SqlErrorCode.BINDING, "Table '${table.name}' is not registered in this data store")
            }
            query.children.forEach(::checkTables)
        }
        checkTables(bound)
        return PreparedSqlQuery(this, bound)
    }

    /** Collect a bounded result. For incremental consumption use prepare(...).execute().rows. */
    suspend fun query(statement: String, parameters: List<SqlValue> = emptyList(), readOptions: SqlReadOptions = SqlReadOptions()): SqlResult {
        val execution = prepare(statement).execute(parameters, readOptions)
        val rows = mutableListOf<SqlRow>()
        execution.rows.collect { row ->
            execution.retainCollectedRow(row)
            rows += row
        }
        return SqlResult(execution.columns, rows)
    }

    /** Execute a bounded single-table INSERT, UPDATE, DELETE, UNDELETE, or DELETE HARD statement. */
    suspend fun execute(statement: String, parameters: List<SqlValue> = emptyList()): SqlAtomicWriteResult =
        executeWithOwnedParameters(statement, snapshotSqlParameters(parameters))

    /**
     * Execute a write and expose its autocommit transaction before staging begins.
     * The observer may retain the transaction to resolve an uncertain commit. It must not operate on it during execution.
     */
    suspend fun execute(
        statement: String,
        parameters: List<SqlValue>,
        onAutocommitStarted: (Transaction) -> Unit,
    ): SqlAtomicWriteResult = executeWithOwnedParameters(statement, snapshotSqlParameters(parameters), onAutocommitStarted = onAutocommitStarted)

    internal suspend fun executeWithOwnedParameters(
        statement: String,
        parameters: List<SqlValue>,
        parsed: BoundMutation? = null,
        onAutocommitStarted: ((Transaction) -> Unit)? = null,
    ): SqlAtomicWriteResult {
        if (dataStore.transactionCapabilities == null) throw SqlException(SqlErrorCode.UNSUPPORTED, "This datastore does not support transactional SQL writes")
        val ambient = currentTransaction(dataStore)
        if (ambient != null) return SqlAtomicWriter(MarykSql.create(SqlTransactionStore(dataStore, ambient), catalog, options))
            .prepareTransaction(ambient.id, statement, parameters, parsed).execute()
        if (dataStore is SqlTransactionStore) return SqlAtomicWriter(this).prepareTransaction("sql", statement, parameters, parsed).execute()
        val outcome = transaction { tx ->
            onAutocommitStarted?.invoke(tx.transaction)
            val prepared = tx.prepareOwnedMutation(statement, parameters, parsed)
            // The transaction validates the preview. Only the commit response
            // supplies the durable versions exposed by autocommit RETURNING.
            prepared.submit()
            prepared
        }
        return (outcome.value?.result(outcome.commit.asAtomicResponse()) ?: SqlAtomicWriteResult(outcome.commit.asAtomicResponse(), 0, emptyList()))
            .copy(transaction = outcome.transaction)
    }

    /** Prepare one bounded change set. Retain it for retries; planning may read current records. */
    suspend fun prepareAtomic(changeSetId: String, statements: List<SqlWriteStatement>): PreparedSqlAtomicWrite =
        SqlAtomicWriter(this).prepareAtomic(changeSetId, statements)

    suspend fun prepareAtomic(changeSetId: String, statement: String, parameters: List<SqlValue> = emptyList()): PreparedSqlAtomicWrite =
        prepareAtomic(changeSetId, listOf(SqlWriteStatement(statement, parameters)))

    /** Execute once. For an ambiguous outcome, retry the retained prepared operation instead. */
    suspend fun executeAtomic(changeSetId: String, statements: List<SqlWriteStatement>): SqlAtomicWriteResult =
        prepareAtomic(changeSetId, statements).execute()

    suspend fun executeAtomic(changeSetId: String, statement: String, parameters: List<SqlValue> = emptyList()): SqlAtomicWriteResult =
        prepareAtomic(changeSetId, statement, parameters).execute()

    companion object {
        fun create(dataStore: IsDataStore, catalog: SqlCatalog = SqlCatalog.from(dataStore), options: SqlOptions = SqlOptions()): MarykSql =
            MarykSql(dataStore, catalog, options)
    }
}

class PreparedSqlQuery internal constructor(private val sql: MarykSql, internal val plan: BoundQuery, private val scope: Mutex? = null, private val validateScope: (suspend () -> Unit)? = null) {
    internal fun inScope(lock: Mutex?, validate: suspend () -> Unit) = PreparedSqlQuery(sql, plan, lock, validate)
    private val schema = SqlRowSchema(if (plan.query.explain) listOf(SqlColumn("plan", SqlType.TEXT, false)) else plan.columns)
    val columns: List<SqlColumn> = schema.columns
    val parameters: List<SqlParameter> = List(plan.query.parameterCount) { SqlParameter(it, plan.bindingState.parameterTypes[it] ?: SqlType.ANY) }

    fun explainPlan(): SqlQueryPlan = describeSqlPlan(plan, sql.capabilities.currentReadsAreWeaklyConsistent)

    fun explain(): String = explain(SqlReadOptions())

    private fun explain(options: SqlReadOptions): String = buildString {
        val seen = mutableSetOf<BoundQuery>()
        fun describe(query: BoundQuery, depth: Int) {
            val prefix = "  ".repeat(depth)
            if (!seen.add(query)) { append(prefix).append("Reuse bounded materialized relation\n"); return }
            when {
                query.query.values != null -> append(prefix).append("VALUES; rows=${query.query.values.size}\n")
                query.setOperands != null -> append(prefix).append("Local ${query.query.setOperation!!.operator}${if (query.query.setOperation.all) " ALL" else " DISTINCT"}\n")
                query.sources.isEmpty() -> append(prefix).append("Constant row\n")
                else -> query.sources.forEach { source ->
                    val table = source.table
                    if (table != null) {
                        val access = query.access
                        append(prefix).append(if (access.keyExpressions != null) "Get" else "Scan").append(" ${table.schema}.${table.name} AS ${source.qualifier.text}")
                        if (access.filters.isNotEmpty()) append("; exact scalar pushdown when values round-trip; store chooses indexed/key path")
                        append("; table scans ${if (sql.options.allowTableScan) "allowed" else "disabled"}; projected inputs=${query.inputs.filter { it.sourceId == source.id }.joinToString { it.column.name }}\n")
                    } else if (source.unnest != null) append(prefix).append("Bounded lateral UNNEST AS ${source.qualifier.text}\n")
                    else append(prefix).append("Bounded materialized relation AS ${source.qualifier.text}\n")
                }
            }
            query.joins.forEach { append(prefix).append("Local ${it.type} JOIN; bounded hash equijoin when fitting, otherwise nested loop; full ON residual\n") }
            if (query.query.where != null) append(prefix).append("SQL filter (three-valued logic)\n")
            if (query.aggregate) append(prefix).append("Local aggregate; simple projections use incremental state; group keys=${query.query.groupBy.size}\n")
            if (query.query.distinct) append(prefix).append("Local DISTINCT\n")
            if (nativeSqlOrder(query, options.filterSoftDeleted) != null) append(prefix).append("Native compatible key/index order\n")
            else if (query.query.orderBy.isNotEmpty()) append(prefix).append("Local sort; finite LIMIT/OFFSET without DISTINCT uses bounded top-N; keys=${query.query.orderBy.size}\n")
            query.children.forEach { describe(it, depth + 1) }
        }
        describe(plan, 0)
        append("Offset/limit after SQL operators; shared bounded execution; ")
        append(if (sql.capabilities.currentReadsAreWeaklyConsistent) "Current reads are weakly consistent" else "Serializable transaction view")
    }

    /** Values are checked before any store call. SQL NULL is valid even for required model fields. */
    fun execute(parameters: List<SqlValue> = emptyList(), options: SqlReadOptions = SqlReadOptions()): SqlExecution {
        val boundParameters = bindParameters(parameters)
        return execution(boundParameters, options)
    }

    /**
     * Read retained data at an explicit inclusive cutoff. A store without a snapshot provider
     * applies the cutoff without an authoritative upper boundary. Transaction-capable
     * stores still check the opening revision on each fetch.
     */
    fun executeAtHistoricalCutoff(
        version: ULong,
        parameters: List<SqlValue> = emptyList(),
        filterSoftDeleted: Boolean = true,
    ): SqlExecution = execution(bindParameters(parameters), SqlReadOptions(SqlConsistency.AtVersion(version), filterSoftDeleted),
        allowCutoffWithoutSnapshot = true)

    internal fun bindParameters(parameters: List<SqlValue>): List<SqlValue> {
        if (parameters.size != this.parameters.size) throw SqlException(SqlErrorCode.PARAMETER, "Expected ${this.parameters.size} parameters, received ${parameters.size}")
        val converted = parameters.mapIndexed { index, value -> plan.bindingState.parameterDomains[index]?.let { domainValue(value, it, SqlErrorCode.PARAMETER) } ?: value }
        this.parameters.forEachIndexed { index, metadata ->
            val value = converted[index]
            if (metadata.index in plan.bindingState.numericParameters && value != SqlValue.Null && !value.type.isNumeric) {
                throw SqlException(SqlErrorCode.PARAMETER, "Parameter ${metadata.index + 1} requires a numeric value")
            }
            if (value != SqlValue.Null && metadata.type != SqlType.ANY && value.type != metadata.type && !(metadata.type.isNumeric && value.type.isNumeric && metadata.type != SqlType.FLOAT64 && value.type != SqlType.FLOAT64)) {
                throw SqlException(SqlErrorCode.PARAMETER, "Parameter ${metadata.index + 1} expects ${metadata.type}, found ${value.type}")
            }
        }
        return converted
    }

    private fun execution(
        boundParameters: List<SqlValue>,
        options: SqlReadOptions,
        allowCutoffWithoutSnapshot: Boolean = false,
    ): SqlExecution {
        return SqlExecution(columns, sql.options) { budget, emit ->
            suspend fun perform() {
            validateScope?.invoke()
            if (plan.query.explain && !plan.query.analyze) {
                budget.returned()
                emit(SqlRow(schema, listOf(SqlValue.Text(explain(options)))))
            } else {
                SqlRuntime(sql, boundParameters, options, budget, allowCutoffWithoutSnapshot).execute(plan) { values ->
                    if (!plan.query.explain) emit(SqlRow(schema, values))
                }
                if (plan.query.explain) emit(SqlRow(schema, listOf(SqlValue.Text(explain(options) + "\nActual: requests=${budget.requests}, fetched=${budget.fetched}, rows=${budget.returned}; accesses=${budget.accesses.values}"))))
            }
            }
            if (scope == null) perform() else scope.withLock { perform() }
        }
    }
}

internal fun SqlParseException.toSqlException(): SqlException {
    val message = message ?: "Invalid SQL"
    val limit = listOf("Token limit of", "AST depth limit of", "AST node limit of", "Parameter limit of", "Nesting depth limit of", "SQL text exceeds").any(message::startsWith)
    return SqlException(if (limit) SqlErrorCode.LIMIT else SqlErrorCode.SYNTAX, message, position, this)
}
