package maryk.sql

import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsValueDefinition
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.GreaterThanEquals
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.LessThanEquals
import maryk.core.query.pairs.with
import maryk.sql.syntax.LiteralKind
import maryk.sql.syntax.SqlExpr
import maryk.lib.exceptions.ParseException

/** Domain checking is comparison conversion, never model write validation. */
internal fun domainValue(value: SqlValue, column: CatalogColumn, code: SqlErrorCode): SqlValue {
    if (value == SqlValue.Null) return value
    try {
        return when (column.column.type) {
            SqlType.KEY -> {
                val key = when (value) {
                    is SqlValue.Text -> SqlValue.Key(column.domain!!, Bytes(value.value))
                    is SqlValue.Key -> value
                    else -> throw SqlException(code, "Expected a typed key or key text")
                }
                if (key.model != column.domain) throw SqlException(code, "Key belongs to a different model")
                val model = column.keyModel ?: throw SqlException(code, "Key model definition is unavailable")
                if (key.value.size != model.Meta.keyByteSize) throw SqlException(code, "Key byte length does not match model '${model.Meta.name}'")
                key
            }
            SqlType.ENUM -> {
                val definition = column.enumDefinition ?: throw SqlException(code, "Enum definition is unavailable")
                when (value) {
                    is SqlValue.Text -> definition.enum.resolve(value.value)?.let { SqlValue.Enum(column.domain!!, it.index, it.name) }
                        ?: throw SqlException(code, "Unknown enum value '${value.value}'")
                    is SqlValue.Enum -> {
                        if (value.domain != column.domain) throw SqlException(code, "Enum belongs to a different definition")
                        if (!definition.matchesSqlEnum(value)) throw SqlException(code, "Enum name and index do not match its definition")
                        value
                    }
                    else -> throw SqlException(code, "Expected a typed enum or enum text")
                }
            }
            else -> value
        }
    } catch (error: IllegalArgumentException) {
        if (error is SqlException) throw error
        throw SqlException(code, "Invalid ${column.column.type} comparison value", cause = error)
    } catch (error: ParseException) {
        throw SqlException(code, "Invalid ${column.column.type} comparison value", cause = error)
    }
}

private fun EnumDefinition<*>.matchesSqlEnum(value: SqlValue.Enum): Boolean {
    val canonical = enum.resolve(value.index) ?: return false
    if (canonical.name == value.name || enum.resolve(value.name)?.index == value.index) return true

    // Forward-compatible text may carry the original name of a case absent from
    // this schema. Match that name using its explicit transport index.
    return enum.cases().none { it.index == value.index } &&
        enum.resolve("${value.name}(${value.index})")?.index == value.index
}

internal data class NativeAccess(val keyExpressions: List<SqlExpr>?, val filters: List<NativePredicate>)
internal data class NativePredicate(val column: CatalogColumn, val operator: String, val expression: SqlExpr)

private val noNativePredicates = NativeAccess(null, emptyList())
private val reorderableBinary = setOf("AND", "OR", "=", "!=", "<>", "<", "<=", ">", ">=", "IS DISTINCT FROM", "IS NOT DISTINCT FROM")
internal val nativeComparisonOperators = setOf("=", "<", "<=", ">", ">=")

// Optimized filters and joins must not discard rows before an earlier computed
// predicate can report its error. Bound scalar comparisons and boolean tests are safe.
internal fun isSafeToReorder(expression: SqlExpr): Boolean = when (expression) {
    is SqlExpr.Literal, is SqlExpr.Parameter, is SqlExpr.Column -> true
    is SqlExpr.Binary -> expression.operator in reorderableBinary &&
        isSafeToReorder(expression.left) && isSafeToReorder(expression.right)
    is SqlExpr.Unary -> expression.operator == "NOT" && isSafeToReorder(expression.operand)
    is SqlExpr.Is -> isSafeToReorder(expression.operand)
    is SqlExpr.In -> isSafeToReorder(expression.operand) && expression.values.all(::isSafeToReorder)
    is SqlExpr.Between -> isSafeToReorder(expression.operand) && isSafeToReorder(expression.lower) && isSafeToReorder(expression.upper)
    else -> false
}

internal fun visitPrunableConjuncts(
    expression: SqlExpr,
    canReorder: (SqlExpr) -> Boolean = ::isSafeToReorder,
    preserveUnknown: Boolean = false,
    visit: (SqlExpr, Boolean) -> Unit,
) {
    if (expression is SqlExpr.Binary && expression.operator == "AND") {
        // UNKNOWN still evaluates the right side. Pruning it can hide that error.
        visitPrunableConjuncts(expression.left, canReorder, preserveUnknown || !canReorder(expression.right), visit)
        // Pruning with the right side must preserve errors on the left.
        if (canReorder(expression.left)) visitPrunableConjuncts(expression.right, canReorder, preserveUnknown, visit)
    } else {
        visit(expression, preserveUnknown)
    }
}

internal fun hasDynamicOperand(expression: SqlExpr, plan: BoundQuery): Boolean {
    val type = when (expression) {
        is SqlExpr.Column -> plan.references[expression]?.column?.type
        is SqlExpr.Parameter -> plan.parameters.getOrNull(expression.index)?.type
        else -> plan.expressionTypes[expression]?.type
    }
    return type == SqlType.ANY || type == SqlType.COLLECTION ||
        children(expression).any { hasDynamicOperand(it, plan) }
}

/** Only conjunctions imply individual predicates. OR, NOT and nullable tests remain local. */
internal fun planNativeAccess(plan: BoundQuery): NativeAccess {
    // A WHERE predicate on a LEFT JOIN cannot be moved to its nullable input.
    val source = plan.sources.singleOrNull() ?: return noNativePredicates
    if (source.table == null || plan.joins.isNotEmpty()) return noNativePredicates
    val where = plan.query.where ?: return noNativePredicates
    var keys: List<SqlExpr>? = null
    val filters = mutableListOf<NativePredicate>()
    // A row-independent expression may still fail. Candidate construction runs even with no rows.
    fun candidateOperand(expression: SqlExpr) = when (expression) {
        is SqlExpr.Literal, is SqlExpr.Parameter -> true
        is SqlExpr.Column -> plan.sources.none { it.id == plan.references[expression]?.sourceId }
        else -> false
    }
    fun nonNullLiteral(expression: SqlExpr) = expression is SqlExpr.Literal && expression.kind != LiteralKind.NULL
    fun visit(expression: SqlExpr, preserveUnknown: Boolean) {
        if (expression is SqlExpr.In && !expression.negated) {
            val column = (expression.operand as? SqlExpr.Column)?.let { plan.references[it] }
            // IN stops at its first match, so every later candidate is conditional
            // even when the IN expression itself is the first WHERE predicate.
            if (column?.sourceId == source.id && column.isKey && column.outputIndex == null &&
                expression.values.all { candidateOperand(it) && (!preserveUnknown || nonNullLiteral(it)) }
            ) keys = expression.values
        }
        if (expression !is SqlExpr.Binary || expression.operator !in nativeComparisonOperators) return
        val left = (expression.left as? SqlExpr.Column)?.let { plan.references[it] }
        val right = (expression.right as? SqlExpr.Column)?.let { plan.references[it] }
        val predicate = when {
            left?.sourceId == source.id && candidateOperand(expression.right) ->
                NativePredicate(column = left, operator = expression.operator, expression = expression.right)
            right?.sourceId == source.id && candidateOperand(expression.left) -> {
                val reversed = when (expression.operator) {
                    "<" -> ">"
                    "<=" -> ">="
                    ">" -> "<"
                    ">=" -> "<="
                    else -> "="
                }
                NativePredicate(column = right, operator = reversed, expression = expression.left)
            }
            else -> return
        }
        (val column, val operator, val value = expression) = predicate
        if (preserveUnknown && (column.column.nullable || !nonNullLiteral(value))) return
        if (column.isKey && column.outputIndex == null) {
            if (operator == "=") keys = listOf(value)
        } else filters += predicate
    }
    visitPrunableConjuncts(where, canReorder = { expression ->
        isSafeToReorder(expression) && !hasDynamicOperand(expression, plan)
    }, visit = ::visit)
    return NativeAccess(keys, filters)
}

/** A candidate is pushed only when the model's representation round-trips with SQL equality. */
@Suppress("UNCHECKED_CAST")
internal suspend fun NativeAccess.filter(evaluator: SqlEvaluator): IsFilter? {
    if (filters.isEmpty()) return null
    val pushed = mutableListOf<IsFilter>()
    for (predicate in filters) {
        // Keep text ranges local until the SQL adapter supports native text-range planning
        // across its access paths. Text equality can still use native predicates.
        if (predicate.column.column.type == SqlType.TEXT && predicate.operator != "=") continue
        val value = evaluator.eval(predicate.expression)
        if (value == SqlValue.Null) continue
        // Native floating comparisons can distinguish -0.0 from +0.0. SQL cannot, so
        // preserve both representations for equality and inclusive range boundaries.
        if (value is SqlValue.Float64 && value.value == 0.0) continue
        val definition = predicate.column.wrapper?.definition as? IsValueDefinition<Any, IsPropertyContext> ?: continue
        val native = try {
            when (value) {
                is SqlValue.Key -> Key<IsRootDataModel>(value.value.bytes)
                is SqlValue.Enum -> (predicate.column.wrapper.definition as EnumDefinition<*>).enum.resolve(value.index)
                else -> definition.fromString(value.display())
            }
        } catch (_: IllegalArgumentException) { null } catch (_: ParseException) { null } ?: continue
        if (!predicate.column.roundTrips(value, native)) continue
        val reference = predicate.column.reference as? IsPropertyReference<Any, IsValueDefinitionWrapper<Any, *, IsPropertyContext, *>, *> ?: continue
        val pair = reference with native
        pushed += when (predicate.operator) {
            "=" -> Equals(pair)
            "<" -> LessThan(pair)
            "<=" -> LessThanEquals(pair)
            ">" -> GreaterThan(pair)
            else -> GreaterThanEquals(pair)
        }
    }
    return when (pushed.size) { 0 -> null; 1 -> pushed.single(); else -> And(pushed) }
}
