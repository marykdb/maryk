package maryk.sql

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** Reusable plans contain neither parameter values nor a transaction or an evaluator. */
internal class BoundMutation(
    val syntax: SqlMutation,
    val returning: AtomicReturning,
    val conflict: BoundQuery?,
    val literals: Map<SqlExpr.Literal, SqlValue>,
)

/** Binding reads no records. Each execution starts a new autocommit or joins its owning scope. */
class PreparedSqlMutation internal constructor(private val sql: MarykSql, private val statement: String, private val plan: BoundMutation, private val binding: PreparedSqlQuery, private val lock: Mutex? = null, private val validateScope: (suspend () -> Unit)? = null) {
    val parameters get() = binding.parameters
    internal fun inScope(lock: Mutex, validate: suspend () -> Unit) = PreparedSqlMutation(sql, statement, plan, binding, lock, validate)
    suspend fun execute(parameters: List<SqlValue> = emptyList()): SqlAtomicWriteResult {
        val bound = binding.bindParameters(parameters)
        return if (lock == null) sql.executeWithOwnedParameters(statement, bound, plan) else lock.withLock {
            validateScope?.invoke()
            sql.executeWithOwnedParameters(statement, bound, plan)
        }
    }
}

fun MarykSql.prepareMutation(statement: String): PreparedSqlMutation {
    val mutation = try { SqlParser(statement).parseMutation() } catch (error: SqlParseException) { throw error.toSqlException() }
    val writer = SqlWriter(this)
    writer.validateExpressions(mutation)
    val table = writer.table(mutation.table)
    val columns = writer.columns(table, mutation.columns)
    val assignmentColumns = writer.columns(table, mutation.assignments.map { it.first })
    mutation.conflict?.let { writer.conflictTarget(table, it) }
    val source = writer.mutationSource(table, mutation)
    fun query(select: List<SqlSelect>, from: SqlTableSource? = null, where: SqlExpr? = null) = SqlQuery(select, from, where, emptyList(), null, emptyList(), null, null, false, mutation.parameterCount)
    val state = BindingState()
    var last: BoundQuery? = null
    fun bind(query: SqlQuery): BoundQuery = SqlBinder(catalog, options, state).bind(query).also { last = it }
    var literals = emptyMap<SqlExpr.Literal, SqlValue>()
    mutation.assignments.forEachIndexed { i, assignment -> state.bindWriteParameter(assignmentColumns[i], assignment.second) }
    if (mutation.kind == SqlMutationKind.INSERT) {
        if (mutation.rows.any { it.size != mutation.columns.size }) throw SqlException(SqlErrorCode.SYNTAX, "INSERT width does not match columns")
        if (mutation.rows.isNotEmpty()) {
            // A parameter-only VALUES list has no expressions to resolve. Bind
            // every destination domain but keep just one output for the plan.
            val parametersOnly = mutation.rows.all { row -> row.all { it is SqlExpr.Parameter } }
            val selections = mutableListOf<SqlSelect>()
            for (row in mutation.rows) row.forEachIndexed { i, expression ->
                state.bindWriteParameter(columns[i], expression)
                if (!parametersOnly || selections.isEmpty()) selections += SqlSelect(expression, null)
            }
            literals = bind(query(selections)).literals
        }
        mutation.sourceQuery?.let { if (bind(it).columns.size != mutation.columns.size) throw SqlException(SqlErrorCode.SYNTAX, "INSERT width does not match columns") }
    } else bind(query(mutation.assignments.map { SqlSelect(it.second, null) }.ifEmpty { listOf(SqlSelect(SqlExpr.Literal("1", LiteralKind.NUMBER, 0), null)) }, source, mutation.where))
    val returning = SqlAtomicWriter(this).bindReturning(table, mutation, state)
    val conflict = writer.bindConflictAssignments(table, mutation, state)
    val plan = BoundMutation(mutation, returning, conflict, literals)
    return PreparedSqlMutation(this, statement, plan, PreparedSqlQuery(this, conflict ?: returning.plan ?: requireNotNull(last)))
}
