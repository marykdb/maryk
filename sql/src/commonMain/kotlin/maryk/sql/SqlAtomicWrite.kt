package maryk.sql

import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.MAX_ATOMIC_OPERATIONS
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.asAtomicResponse
import maryk.datastore.shared.atomicCapabilities
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.supportsAtomicRequests
import maryk.sql.syntax.LiteralKind
import maryk.sql.syntax.SqlExpr
import maryk.sql.syntax.SqlMutation
import maryk.sql.syntax.SqlMutationKind
import maryk.sql.syntax.SqlName
import maryk.sql.syntax.SqlParseException
import maryk.sql.syntax.SqlParser
import maryk.sql.syntax.SqlQuery
import maryk.sql.syntax.SqlSelect
import maryk.sql.syntax.SqlTableSource

/** One independently parameterized statement in a prepared atomic change set. */
data class SqlWriteStatement(val statement: String, val parameters: List<SqlValue> = emptyList())

/** Returning results correspond to input statements. Staged results contain provisional versions. */
data class SqlAtomicWriteResult(
    val response: AtomicResponse,
    val affectedRows: Int,
    val returning: List<SqlResult>,
    val transaction: Transaction? = null,
)

/** Whether the backend can commit a SQL change set without partial writes. */
data class SqlAtomicCapabilities(val store: AtomicCapabilities, val maxStatements: UInt = MAX_ATOMIC_OPERATIONS)

val MarykSql.atomicWriteCapabilities: SqlAtomicCapabilities?
    get() = dataStore.atomicCapabilities?.let(::SqlAtomicCapabilities)

val MarykSql.supportsAtomicWrites: Boolean get() = dataStore.supportsAtomicRequests

/**
 * A prepared, bounded write set with stable keys and version guards. Execute this same object
 * again after an ambiguous outcome. Statements are planned against stored data, not each
 * other's staged results; a model/key may be mutated only once in the whole change set.
 */
class PreparedSqlAtomicWrite internal constructor(
    private val store: IsDataStore,
    val request: AtomicRequest?,
    private val projections: List<AtomicReturning>,
    private val rows: List<AtomicReturningRow>,
    private val transactionRequest: TransactionRequest? = null,
    private val executionMillis: Long = 30_000,
) {
    suspend fun execute(): SqlAtomicWriteResult = result(submit())

    internal suspend fun submit(): AtomicResponse {
        val ambient = currentTransaction(store)
        if (ambient?.readOnly == true || (store as? SqlTransactionStore)?.readOnly == true) {
            throw SqlException(SqlErrorCode.EXECUTION_STATE, "Read-only transactions cannot execute SQL mutations")
        }
        return if (transactionRequest != null) {
            val staged = withTimeoutOrNull(executionMillis) { store.executeTransaction(transactionRequest) }
                ?: throw SqlLimitException("executionMillis", executionMillis.toULong())
            staged.asAtomicResponse()
        }
        else if (request != null) store.executeAtomic(request)
        else if (ambient != null) ambient.executeBatch(emptyList()).asAtomicResponse()
        else if (store is SqlTransactionStore) store.executeTransaction(TransactionRequest("sql-noop")).asAtomicResponse()
        else AtomicResponse(if (store.supportsAtomicRequests) AtomicStatus.Committed else AtomicStatus.Unsupported)
    }

    internal fun result(response: AtomicResponse): SqlAtomicWriteResult {
        val committed = response.status == AtomicStatus.Committed || response.status == AtomicStatus.Staged
        val resultRows = List(projections.size) { mutableListOf<SqlRow>() }
        if (committed) rows.forEachIndexed { index, row ->
            val projection = projections[row.statement]
            if (projection.columns.isNotEmpty()) {
                val version = when (val member = response.responses[index]) {
                    is AddResponse<*> -> (member.statuses.single() as AddSuccess<*>).version
                    is ChangeResponse<*> -> (member.statuses.single() as ChangeSuccess<*>).version
                    is DeleteResponse<*> -> (member.statuses.single() as DeleteSuccess<*>).version
                    else -> throw SqlException(SqlErrorCode.EXECUTION_STATE, "Unexpected atomic member response")
                }
                val values = if (projection.versionColumns.isEmpty()) row.values else row.values.toMutableList().also { values ->
                    val durable = SqlValue.UInt64(version)
                    for (column in projection.versionColumns) values[column] = durable
                }
                resultRows[row.statement] += SqlRow(projection.schema, values)
            }
        }
        return SqlAtomicWriteResult(response, if (committed) rows.size else 0,
            projections.mapIndexed { index, projection -> SqlResult(projection.columns, resultRows[index].toList()) })
    }
}

internal class AtomicReturning(
    columns: List<SqlColumn>,
    bindings: List<CatalogColumn?>,
    val plan: BoundQuery? = null,
    val inputs: List<CatalogColumn> = emptyList(),
) {
    val schema = SqlRowSchema(columns)
    val versionColumns = bindings.indices.filter { bindings[it]?.isVersion == true }
    val columns get() = schema.columns
}
internal data class AtomicReturningRow(val statement: Int, val values: List<SqlValue>)

private typealias SqlRecord = ValuesWithMetaData<IsRootDataModel>

internal class SqlAtomicWriter(private val sql: MarykSql) {
    private val writer = SqlWriter(sql)
    private val budget = writer.budget
    private val members = mutableListOf<IsStoreRequest<*, *>>()
    private val returningRows = mutableListOf<AtomicReturningRow>()

    suspend fun prepareAtomic(changeSetId: String, statements: List<SqlWriteStatement>): PreparedSqlAtomicWrite =
        prepare(changeSetId, statements, transactional = false)

    suspend fun prepareTransaction(changeSetId: String, statement: String, ownedParameters: List<SqlValue>, plan: BoundMutation?): PreparedSqlAtomicWrite =
        prepare(changeSetId, listOf(SqlWriteStatement(statement, ownedParameters)), transactional = true, plan = plan)

    private suspend fun prepare(
        changeSetId: String,
        statements: List<SqlWriteStatement>,
        transactional: Boolean,
        plan: BoundMutation? = null,
    ): PreparedSqlAtomicWrite {
        if ((sql.dataStore as? SqlTransactionStore)?.readOnly == true || currentTransaction(sql.dataStore)?.readOnly == true) {
            throw SqlException(SqlErrorCode.EXECUTION_STATE, "Read-only transactions cannot execute SQL mutations")
        }
        if (!sql.supportsAtomicWrites) throw SqlException(SqlErrorCode.UNSUPPORTED, "This datastore does not support atomic SQL writes")
        if (changeSetId.isBlank() || changeSetId.length > 128) throw SqlException(SqlErrorCode.PARAMETER, "changeSetId must contain 1 to 128 characters")
        if (statements.isEmpty()) throw SqlException(SqlErrorCode.PARAMETER, "Atomic SQL requires at least one statement")
        if (statements.size > MAX_ATOMIC_OPERATIONS.toInt()) budget.exceeded("statements", MAX_ATOMIC_OPERATIONS.toLong(), statements.size.toLong())
        // Transactional callers already own the single statement's parameters.
        val submitted = if (transactional) statements else statements.map { it.copy(parameters = snapshotSqlParameters(it.parameters)) }
        return withTimeoutOrNull(sql.options.maxExecutionMillis) {
            val parsed = submitted.map { statement ->
                val mutation = plan?.syntax ?: try { SqlParser(statement.statement).parseMutation() }
                catch (error: SqlParseException) { throw error.toSqlException() }
                if (plan == null) writer.validateExpressions(mutation)
                if (!transactional && mutation.conflict != null) throw SqlException(SqlErrorCode.UNSUPPORTED, "ON CONFLICT requires serializable SQL execution")
                if (!transactional && mutation.joinedSource != null) throw SqlException(SqlErrorCode.UNSUPPORTED, "Joined mutations require serializable SQL execution")
                if (!transactional && mutation.kind == SqlMutationKind.HARD_DELETE) throw SqlException(SqlErrorCode.UNSUPPORTED, "Atomic SQL does not support hard deletion")
                mutation
            }
            val projections = parsed.mapIndexed { index, mutation ->
                budget.checkpoint()
                val table = writer.table(mutation.table)
                val projection = plan?.returning ?: bindReturning(table, mutation)
                val supplied = submitted[index].parameters
                // Standalone RETURNING has its own bound expression domains.
                // Validate them even when the write will match no rows.
                val parameters = if (plan == null && projection.plan != null) {
                    PreparedSqlQuery(sql, projection.plan).bindParameters(supplied)
                } else supplied
                if (mutation.kind == SqlMutationKind.INSERT) {
                    val conflict = if (plan == null) writer.bindConflictAssignments(table, mutation) else plan.conflict
                    val bound = if (plan == null && conflict != null) PreparedSqlQuery(sql, conflict).bindParameters(parameters) else parameters
                    insert(index, table, mutation, bound, projection, conflict, plan?.literals)
                } else mutate(index, table, mutation, parameters, projection)
                projection
            }
            budget.checkpoint()
            // Account for the eventual commit in the same request budget as planning reads.
            if (members.isNotEmpty()) budget.request()
            val request = try { if (transactional || members.isEmpty()) null else AtomicRequest(changeSetId, members) }
            catch (error: RequestException) { throw SqlException(SqlErrorCode.UNSUPPORTED, error.message ?: "Invalid atomic change set", cause = error) }
            PreparedSqlAtomicWrite(sql.dataStore, request, projections, returningRows.toList(),
                if (transactional) TransactionRequest(changeSetId, members.toList(), commit = true) else null, sql.options.maxExecutionMillis)
        } ?: budget.exceeded("planningMillis", sql.options.maxExecutionMillis)
    }

    internal fun bindReturning(table: SqlTable, mutation: SqlMutation, state: BindingState = BindingState()): AtomicReturning {
        if (mutation.returning.isEmpty()) return AtomicReturning(emptyList(), emptyList())
        val plan = sql.prepare(query(mutation.returning, mutation.parameterCount).copy(from = writer.mutationSource(table, mutation, joined = false)), state).plan
        val bindings = plan.query.select.map { selection -> (selection.expression as? SqlExpr.Column)?.let { plan.references[it] } }
        for (selection in plan.query.select) {
            fun usesVersion(expression: SqlExpr): Boolean = expression is SqlExpr.Column && plan.references[expression]?.isVersion == true || children(expression).any(::usesVersion)
            if (selection.expression !is SqlExpr.Column && usesVersion(selection.expression)) throw SqlException(SqlErrorCode.UNSUPPORTED, "RETURNING __version must be a direct column because its durable value is assigned at commit")
        }
        return AtomicReturning(plan.columns, bindings, plan, plan.inputs)
    }

    private suspend fun insertValues(
        mutation: SqlMutation, parameters: List<SqlValue>, literals: Map<SqlExpr.Literal, SqlValue>?,
    ): List<List<SqlValue>> {
        if (parameters.size != mutation.parameterCount) {
            throw SqlException(SqlErrorCode.PARAMETER, "Expected ${mutation.parameterCount} parameters, received ${parameters.size}")
        }
        val rows = mutation.rows
        if (rows.any { row -> row.any { it !is SqlExpr.Literal && it !is SqlExpr.Parameter } }) {
            val expressions = rows.flatMap { row -> row.map { SqlSelect(it, null) } }
            val evaluated = writer.evaluate(query(expressions, mutation.parameterCount), parameters).single()
            val width = mutation.columns.size
            return rows.indices.map { row -> evaluated.subList(row * width, (row + 1) * width) }
        }
        // Plain VALUES needs no synthetic SELECT with a bound output per cell.
        // Preserve the single projection's steps, result count and byte charge.
        budget.step()
        var bytes = 64L
        val result = rows.map { row ->
            row.map { expression ->
                budget.step()
                val value = when (expression) {
                    is SqlExpr.Parameter -> parameters[expression.index]
                    is SqlExpr.Literal -> literals?.get(expression) ?: literalValue(expression)
                    else -> error("Expected a literal or parameter")
                }
                if (value is SqlValue.Collection) throw SqlException(SqlErrorCode.UNSUPPORTED, "Collections must be expanded with UNNEST", expression.position)
                budget.checkValue(value)
                bytes += valueBytes(value)
                value
            }
        }
        budget.step()
        budget.returned()
        budget.buffers.retain(bytes)
        return result
    }

    private suspend fun insert(
        index: Int, table: SqlTable, mutation: SqlMutation, parameters: List<SqlValue>,
        projection: AtomicReturning, update: BoundQuery?, literals: Map<SqlExpr.Literal, SqlValue>?,
    ) {
        val columns = writer.columns(table, mutation.columns)
        val target = mutation.conflict?.let { writer.conflictTarget(table, it) }
        val values = if (mutation.sourceQuery != null) {
            val source = sql.prepare(mutation.sourceQuery)
            if (source.columns.size != columns.size) throw SqlException(SqlErrorCode.SYNTAX, "INSERT query width does not match column list")
            writer.evaluate(source, parameters)
        } else {
            if (mutation.rows.any { it.size != columns.size }) throw SqlException(SqlErrorCode.SYNTAX, "INSERT VALUES width does not match column list")
            ensureCount(mutation.rows.size)
            insertValues(mutation, parameters, literals)
        }
        ensureCount(values.size)
        val returning = projection.plan?.let { SqlEvaluator(it, parameters, budget) }
        suspend fun incoming(row: List<SqlValue>): SqlRecord {
            budget.step()
            val record = writer.insertRecord(table, columns, row)
            return ValuesWithMetaData(table.model.key(record), record, 0uL, 0uL, false)
        }
        suspend fun insertRow(row: SqlRecord) {
            val input = projection.inputs.inputRow { it.read(row) }
            add(index, table.model.add(row.key to row.values), returned(projection, returning, input))
        }
        if (target == null) {
            for (row in values) insertRow(incoming(row))
            return
        }

        val assignments = writer.columns(table, requireNotNull(mutation.conflict).assignments.map { it.first })
        val flat = assignments.all { it.indices.size == 1 }
        val returningAssignments = projection.inputs.map { input -> assignments.indexOfFirst { it.indices == input.indices } }
        val evaluator = update?.let { SqlEvaluator(it, parameters, budget) }
        matchConflicts(table, target, update != null, values.size, { incoming(values[it]) }) { row, stored ->
            if (stored == null) {
                insertRow(row)
                return@matchConflicts
            }
            if (update == null || evaluator == null) return@matchConflicts
            val input = update.inputs.inputRow { binding ->
                budget.checkValue(binding.read(if (binding.sourceId == EXCLUDED_SOURCE_ID) row else stored))
            }
            val changed = update.query.select.map {
                val expression = it.expression
                if (expression is SqlExpr.Parameter) {
                    // The write converter checks exact signed/unsigned range and precision.
                    budget.step()
                    budget.checkValue(parameters[expression.index])
                } else evaluator.eval(expression, input)
            }
            val pairs = writer.mutationPairs(table, assignments, changed, stored.values)
            val member = table.model.change(stored.key.change(Change(*pairs.toTypedArray()), lastVersion = stored.lastVersion))
            var column = 0
            val output = projection.inputs.inputRow { binding ->
                val assignment = returningAssignments[column++]
                if (assignment < 0) budget.checkValue(binding.read(stored))
                else if (flat) binding.fromNative(pairs[assignment].value)
                else binding.fromNative(writer.nativeValue(assignments[assignment], changed[assignment]))
            }
            add(index, member, returned(projection, returning, output))
        }
    }

    private class PendingInsert(val row: SqlRecord, var lookupKey: Key<IsRootDataModel>?, val claim: SqlValue)

    // One transaction preview per page prevents replaying the growing journal
    // for every claim. Keep the ordinary evaluator for non-native comparisons.
    private suspend fun resolveClaims(
        table: SqlTable, column: CatalogColumn, lookup: PreparedSqlQuery, page: List<PendingInsert>,
        pageMemory: SqlMemory,
    ) {
        val claims = page.filter { it.claim != SqlValue.Null }
        if (claims.isEmpty()) return
        fun PendingInsert.resolve(key: Key<IsRootDataModel>) {
            if (lookupKey != null) throw SqlException(SqlErrorCode.TYPE, "Conflict target matched more than one record")
            pageMemory.retain(64L + key.size)
            lookupKey = key
        }
        val store = sql.dataStore
        if (store is SqlTransactionStore && claims.size > 1 && column.column.type == SqlType.TEXT && column.indices.size == 1) {
            val select = table.model.graph { listOf(this[column.indices.single()]!!) }
            val requests = claims.mapNotNull { candidate ->
                val evaluator = SqlEvaluator(lookup.plan, listOf(candidate.claim), budget)
                val where = lookup.plan.access.filter(evaluator) ?: return@mapNotNull null
                table.model.scan(select = select, where = where, limit = 2u, allowTableScan = sql.options.allowTableScan)
            }
            if (requests.size == claims.size) {
                budget.checkpoint()
                repeat(requests.size) { budget.request() }
                val responses = store.scanBatch(requests)
                for ((i, candidate) in claims.withIndex()) {
                    val records = responses[i].values
                    budget.fetched(records.size)
                    for (record in records) {
                        budget.step()
                        if (budget.checkValue(column.read(record)) != candidate.claim) continue
                        budget.returned()
                        candidate.resolve(record.key)
                    }
                }
                return
            }
        }
        for (candidate in claims) {
            writer.forEachRow(lookup, listOf(candidate.claim)) { row ->
                candidate.resolve(Key((row.single() as SqlValue.Key).value.bytes))
            }
        }
    }

    private suspend fun matchConflicts(
        table: SqlTable, target: SqlConflictTarget, updating: Boolean, count: Int,
        incoming: suspend (Int) -> SqlRecord,
        consume: suspend (SqlRecord, SqlRecord?) -> Unit,
    ) {
        // A conflict target is either the complete model key or one unique property.
        // Keep duplicate detection across pages and preserve input order in RETURNING.
        val column = target.column
        val conflicts = mutableSetOf<Any>()
        val uniqueLookup = if (target.primaryKey) null else {
            val predicate = SqlExpr.Binary("=", SqlExpr.Column(listOf(SqlName(column.column.name, true)), 0), SqlExpr.Parameter(0, 0), 0)
            sql.prepare(query(listOf(system("__key")), 1).copy(from = source(table), where = predicate, limit = SqlExpr.Literal("2", LiteralKind.NUMBER, 0)))
        }
        val select = if (!updating) table.model.graph { emptyList() } else null
        val memory = SqlMemory(budget)
        try {
            var offset = 0
            while (offset < count) {
                val end = minOf(count, offset + sql.options.pageSize)
                val page = ArrayList<PendingInsert>(end - offset)
                val keys = ArrayList<Key<IsRootDataModel>>(end - offset)
                val pageMemory = SqlMemory(budget)
                try {
                    while (offset < end) {
                        val row = incoming(offset++)
                        val value = budget.checkValue(column.read(row))
                        if (value != SqlValue.Null) {
                            if (!conflicts.add(sqlKey(value))) {
                                if (!updating) continue
                                throw SqlException(SqlErrorCode.TYPE, "ON CONFLICT DO UPDATE cannot target one record twice within a statement")
                            }
                            memory.retain(64L + valueBytes(value))
                        }
                        pageMemory.retain(128L + row.key.size)
                        page += PendingInsert(row, if (target.primaryKey) row.key else null, value)
                    }
                    if (uniqueLookup != null) resolveClaims(table, column, uniqueLookup, page, pageMemory)
                    if (target.primaryKey || updating) {
                        page.mapNotNullTo(keys) { it.lookupKey }
                    }
                    val found = if (keys.isEmpty()) emptyMap() else {
                        budget.checkpoint()
                        budget.request()
                        // The serializable transaction guards both present and absent keys.
                        // Updates fetch full records for version guards and embedded changes.
                        val request = table.model.get(*keys.toTypedArray(), select = select, filterSoftDeleted = !target.primaryKey)
                        val records = sql.dataStore.execute(request).checkedGet(request).values
                        budget.fetched(records.size)
                        pageMemory.retain(records.size * 96L)
                        records.associateBy { it.key }
                    }
                    for (candidate in page) {
                        budget.step()
                        if (!target.primaryKey && !updating && candidate.lookupKey != null) continue
                        val stored = candidate.lookupKey?.let(found::get)
                        if (stored != null) budget.returned()
                        else if (!target.primaryKey && candidate.lookupKey != null) {
                            throw SqlException(SqlErrorCode.CONSISTENCY, "Conflict target disappeared")
                        }
                        consume(candidate.row, stored)
                    }
                } finally { pageMemory.close() }
            }
        } finally { memory.close() }
    }

    private suspend fun mutate(
        index: Int,
        table: SqlTable,
        mutation: SqlMutation,
        parameters: List<SqlValue>,
        projection: AtomicReturning,
        includeDeleted: Boolean = mutation.kind == SqlMutationKind.UNDELETE || mutation.kind == SqlMutationKind.HARD_DELETE,
    ) {
        val assignments = writer.columns(table, mutation.assignments.map { it.first })
        val qualifier = mutation.alias ?: mutation.table.last()
        fun target(name: String) = SqlSelect(SqlExpr.Column(listOf(qualifier, SqlName(name, true)), 0), null)
        // Reuse the version guard, key and converted assignments for RETURNING.
        // Only unchanged columns need another preimage expression.
        val selection = mutableListOf(target("__key"), target("__version"))
        mutation.assignments.mapTo(selection) { SqlSelect(it.second, null) }
        val returningSlots = IntArray(projection.inputs.size) { i ->
            val input = projection.inputs[i]
            when {
                input.isKey -> 0
                input.isVersion -> 1
                else -> {
                    val assignment = assignments.indexOfFirst { it.indices == input.indices }
                    if (assignment >= 0) assignment + 2 else {
                        selection += target(input.column.name)
                        selection.lastIndex
                    }
                }
            }
        }
        val query = query(selection, mutation.parameterCount).copy(from = writer.mutationSource(table, mutation), where = mutation.where,
            limit = SqlExpr.Literal((remainingMutations() + 1).toString(), LiteralKind.NUMBER, 0))
        val rows = writer.evaluate(query, parameters, SqlReadOptions(filterSoftDeleted = !includeDeleted))
        ensureCount(rows.size)
        if (mutation.joinedSource != null && rows.map { it[0] }.distinct().size != rows.size) {
            throw SqlException(SqlErrorCode.BINDING, "Joined mutation matches a target more than once")
        }
        val returning = projection.plan?.let { SqlEvaluator(it, parameters, budget) }
        val nested = assignments.any { it.indices.size > 1 }
        // Embedded updates need the original parent, including unselected siblings.
        // Fetch one page at a time and correlate by key, never by response order.
        fun keyOf(row: List<SqlValue>) = Key<IsRootDataModel>((row[0] as SqlValue.Key).value.bytes)
        var originals = emptyMap<Key<IsRootDataModel>, SqlRecord>()
        val originalMemory = SqlMemory(budget)
        try {
            for ((position, row) in rows.withIndex()) {
                budget.step()
                val key = keyOf(row)
                val version = (row[1] as SqlValue.UInt64).value
                val original = if (nested) {
                    if (position % sql.options.pageSize == 0) {
                        originalMemory.close()
                        budget.checkpoint()
                        budget.request()
                        val keys = Array(minOf(sql.options.pageSize, rows.size - position)) { keyOf(rows[position + it]) }
                        val request = table.model.get(*keys, filterSoftDeleted = !includeDeleted)
                        val fetched = sql.dataStore.execute(request).checkedGet(request)
                        budget.fetched(fetched.values.size)
                        originalMemory.retain(fetched.values.size * 96L)
                        originals = fetched.values.associateBy { it.key }
                    }
                    originals[key]?.values ?: throw SqlException(SqlErrorCode.CONSISTENCY, "Mutation target disappeared")
                } else null
                val pairs = when {
                    assignments.isEmpty() -> emptyList()
                    assignments.size == 1 && !nested -> listOf(writer.pair(assignments[0], row[2]))
                    else -> writer.mutationPairs(table, assignments, row.subList(2, 2 + assignments.size), original)
                }
                val member = when (mutation.kind) {
                    SqlMutationKind.DELETE, SqlMutationKind.HARD_DELETE ->
                        table.model.delete(key, hardDelete = mutation.kind == SqlMutationKind.HARD_DELETE, lastVersion = version)
                    SqlMutationKind.UNDELETE -> table.model.change(key.change(ObjectSoftDeleteChange(false), lastVersion = version))
                    else -> {
                        val change = if (pairs.size == 1) Change(pairs[0]) else Change(*pairs.toTypedArray())
                        table.model.change(key.change(change, lastVersion = version))
                    }
                }
                var column = 0
                val input = projection.inputs.inputRow { definition ->
                    val slot = returningSlots[column++]
                    val assignment = slot - 2
                    when {
                        assignment !in assignments.indices -> row[slot]
                        !nested -> definition.fromNative(pairs[assignment].value)
                        else -> definition.fromNative(writer.nativeValue(assignments[assignment], row[slot]))
                    }
                }
                add(index, member, returned(projection, returning, input))
            }
        } finally { originalMemory.close() }
    }

    private suspend fun returned(projection: AtomicReturning, evaluator: SqlEvaluator?, row: InputRow): List<SqlValue> {
        if (evaluator == null) return emptyList()
        return projection.plan!!.query.select.map { evaluator.eval(it.expression, row) }
    }

    private fun remainingMutations(): Long = minOf(MAX_ATOMIC_OPERATIONS.toLong(), sql.dataStore.atomicCapabilities!!.maxMutations.toLong(), sql.options.maxResultRows) - members.size

    private fun ensureCount(count: Int) {
        if (count > remainingMutations()) {
            budget.exceeded("mutations", minOf(MAX_ATOMIC_OPERATIONS.toLong(), sql.dataStore.atomicCapabilities!!.maxMutations.toLong(), sql.options.maxResultRows), count.toLong() + members.size)
        }
    }

    private fun add(index: Int, member: IsStoreRequest<*, *>, returned: List<SqlValue>) {
        budget.buffers.retain(128L + returned.sumOf(::valueBytes))
        members += member
        returningRows += AtomicReturningRow(index, returned)
    }

    private fun source(table: SqlTable) = SqlTableSource(listOf(SqlName(table.schema, true), SqlName(table.name, true)), null)
    private fun system(name: String) = SqlSelect(SqlExpr.Column(listOf(SqlName(name)), 0), null)
    private fun query(selection: List<SqlSelect>, parameterCount: Int) = SqlQuery(
        select = selection, from = null, where = null, groupBy = emptyList(), having = null, orderBy = emptyList(),
        limit = null, offset = null, distinct = false, parameterCount = parameterCount,
    )
}
