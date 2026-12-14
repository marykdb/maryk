package maryk.sql

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Decimal
import maryk.sql.syntax.SqlExpr
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.round

internal typealias InputRow = Map<CatalogColumn, SqlValue>

internal inline fun List<CatalogColumn>.inputRow(read: (CatalogColumn) -> SqlValue): InputRow = when (size) {
    0 -> emptyMap()
    1 -> mapOf(first() to read(first()))
    else -> associateWith(read)
}
internal const val MAX_NUMERIC_DIGITS = 1024

private val decimalZero = Decimal.fromUnscaled(0L, 0u)
private val decimalOne = Decimal.fromUnscaled(1L, 0u)
private const val MAX_CACHED_PREDICATES_PER_KIND = 8

internal class SqlBudget(val options: SqlOptions) {
    var steps = 0L
    var fetched = 0L
    var returned = 0L
    var requests = 0
    // Optional accelerators must yield to mandatory buffers and planner decisions.
    // Charge their combined peak, but keep retainedBytes available to the planner.
    private var memberships: MutableList<MembershipSite>? = null
    private var patterns: MutableList<LikePattern>? = null
    private var optionalBytes = 0L

    fun clearPredicates() {
        memberships?.forEach { it.index = null }
        memberships = null
        patterns = null
        optionalBytes = 0L
    }

    fun indexMembership(site: MembershipSite, size: Int): MembershipIndex? {
        val bytes = 64L + size * 64L
        if (bytes > options.maxBufferedBytes - retainedBytes - optionalBytes) return null
        val entries = memberships ?: mutableListOf<MembershipSite>().also { memberships = it }
        if (entries.size >= MAX_CACHED_PREDICATES_PER_KIND) return null
        val index = MembershipIndex()
        site.index = index
        entries.add(site)
        optionalBytes += bytes
        peakBytes = maxOf(peakBytes, retainedBytes + optionalBytes)
        return index
    }

    fun findPattern(pattern: String, escape: String?): LikePattern? =
        patterns?.firstOrNull { pattern === it.pattern && escape === it.escape }

    /** Transfer an already charged scratch buffer to the optional cache. */
    fun keepPattern(compiled: LikePattern) {
        val entries = patterns ?: mutableListOf<LikePattern>().also { patterns = it }
        if (entries.size < MAX_CACHED_PREDICATES_PER_KIND) {
            entries.add(compiled)
            optionalBytes += compiled.bytes
        }
    }

    var retainedBytes = 0L
    var peakBytes = 0L
    var snapshotVersion: ULong? = null
    val accesses = linkedMapOf<Triple<String, SqlAccessPath, String?>, SqlAccessSummary>()
    fun accessed(table: String, path: SqlAccessPath, index: String?, rows: Int) {
        val key = Triple(table, path, index)
        val previous = accesses[key]
        accesses[key] = SqlAccessSummary(table, path, index, (previous?.requests ?: 0) + 1, (previous?.fetchedRows ?: 0) + rows)
    }
    suspend fun step() {
        if (++steps > options.maxExpressionSteps) exceeded("expressionSteps", options.maxExpressionSteps, steps)
        if (steps % 1024L == 0L) yield()
    }
    suspend fun checkpoint() = coroutineContext.ensureActive()
    fun request() { if (++requests > options.maxRequests) exceeded("requests", options.maxRequests.toLong(), requests.toLong()) }
    fun fetched(count: Int) { fetched += count; if (fetched > options.maxFetchedRows) exceeded("fetchedRows", options.maxFetchedRows, fetched) }
    fun returned() { if (++returned > options.maxResultRows) exceeded("resultRows", options.maxResultRows, returned) }
    fun retain(bytes: Long) {
        if (bytes > options.maxBufferedBytes - retainedBytes) exceeded("bufferedBytes", options.maxBufferedBytes, retainedBytes + bytes)
        retainedBytes += bytes
        if (optionalBytes > options.maxBufferedBytes - retainedBytes) clearPredicates()
        peakBytes = maxOf(peakBytes, retainedBytes + optionalBytes)
    }
    fun release(bytes: Long) { retainedBytes = maxOf(0, retainedBytes - bytes) }
    fun checkValue(value: SqlValue): SqlValue {
        val bytes = if (value is SqlValue.Exact) {
            32L + exactBytes(value, this)
        } else valueBytes(value)
        if (bytes > options.maxBufferedBytes) exceeded("scalarBytes", options.maxBufferedBytes, bytes)
        return value
    }
    fun exceeded(subject: String, maximum: Long? = null, actual: Long? = null): Nothing {
        if (maximum != null) throw SqlLimitException(subject, maximum.toULong(), actual?.toULong())
        throw SqlException(SqlErrorCode.LIMIT, "$subject exceeds configured SQL budget")
    }
}

/** Traverse shared collections once per occurrence, with bounded depth and no per-cell work queue. */
internal fun valueBytes(value: SqlValue): Long {
    if (value !is SqlValue.Collection) return 32L + scalarBytes(value)
    var visited = 0L
    fun sizeOf(current: SqlValue, depth: Int): Long {
        if (depth > 32) throw SqlLimitException("collectionDepth", 32uL, depth.toULong())
        if (++visited > 100_000) throw SqlLimitException("collectionValues", 100_000uL, visited.toULong())
        if (current !is SqlValue.Collection) return 32L + scalarBytes(current)
        var bytes = 32L
        for (entry in current.entries) {
            bytes += 64L + sizeOf(entry.key, depth + 1) + sizeOf(entry.value, depth + 1)
            for ((name, field) in entry.fields) {
                bytes += 32L + name.length * 2L + sizeOf(field, depth + 1)
            }
        }
        return bytes
    }
    return sizeOf(value, 0)
}

private fun exactBytes(value: SqlValue.Exact, budget: SqlBudget? = null): Long {
    value.value.compactInteger()?.let { return signedLength(it) * 2L }
    val text = value.value.toString()
    if (budget != null && text.length > MAX_NUMERIC_DIGITS) {
        val digits = text.count { it in '0'..'9' }
        if (digits > MAX_NUMERIC_DIGITS) budget.exceeded("numericDigits", MAX_NUMERIC_DIGITS.toLong(), digits.toLong())
    }
    return text.length * 2L
}

private fun scalarBytes(value: SqlValue): Long = when (value) {
    is SqlValue.Text -> value.value.length.toLong() * 2
    is SqlValue.Binary -> value.value.size.toLong()
    is SqlValue.Key -> value.value.size.toLong() + value.model.length * 2L
    is SqlValue.Enum -> value.domain.length * 2L + value.name.length * 2L
    is SqlValue.Exact -> exactBytes(value)
    else -> 16L
}

/** Sites belong to one evaluator so bound parameters never cross executions or statements. */
internal class MembershipSite(val expression: SqlExpr) {
    var index: MembershipIndex? = null
}

/** Only index the constant prefix reached by normal left-to-right evaluation. */
internal class MembershipIndex {
    private var sample: SqlValue? = null
    val keys = HashSet<SqlValue>()
    var count = 0
    var hasNull = false
    var complete = false

    // A NULL probe can reach candidates of different domains. A later ANY
    // probe must still compare the first incompatible value and raise TYPE.
    fun accepts(key: SqlValue): Boolean {
        val first = sample ?: return true
        if (key == SqlValue.Null) return true
        return when (first) {
            is SqlValue.Int64, is SqlValue.UInt64 -> key is SqlValue.Int64 || key is SqlValue.UInt64
            is SqlValue.Key -> key is SqlValue.Key && first.model == key.model
            is SqlValue.Enum -> key is SqlValue.Enum && first.domain == key.domain
            else -> first.type == key.type
        }
    }

    fun record(value: SqlValue?) {
        val key = value?.membershipKey()
        when {
            key == SqlValue.Null -> hasNull = true
            key == null || !accepts(key) -> complete = true
            else -> {
                if (sample == null) sample = key
                keys.add(key)
            }
        }
        if (!complete) count++
    }
}

// Scalar keys reuse existing payloads. Exact numbers enter the index only
// when they have the same fixed-size key as a signed or unsigned integer.
private fun SqlValue.membershipKey(): SqlValue? = when (this) {
    is SqlValue.Collection -> null
    is SqlValue.Enum -> copy(name = "") // SQL equality uses domain and index.
    else -> sqlKey(this) as? SqlValue
}

internal class SqlEvaluator(
    private val plan: BoundQuery,
    private val parameters: List<SqlValue>,
    val budget: SqlBudget,
    private val subquery: suspend (BoundQuery, InputRow) -> SqlSubqueryRows = { _, _ -> throw SqlException(SqlErrorCode.UNSUPPORTED, "Subqueries require a query runtime") },
    private val exists: suspend (BoundQuery, InputRow) -> Boolean = { plan, row -> val result = subquery(plan, row); try { result.values.isNotEmpty() } finally { result.close() } },
    val outerRow: InputRow = emptyMap(),
) {
    var windowResults: Map<SqlExpr.Window, List<SqlValue>> = emptyMap()
    var windowRow = 0
    var aggregateResults: Map<SqlExpr.Call, SqlValue>? = null

    private var membershipSites: MutableList<MembershipSite>? = null

    fun columnBinding(column: SqlExpr.Column): CatalogColumn = plan.references.getValue(column)

    suspend fun eval(expression: SqlExpr, row: InputRow = emptyMap(), group: List<InputRow>? = null): SqlValue {
        budget.step()
        val result = try {
            when (expression) {
                is SqlExpr.Literal -> plan.literals[expression] ?: literalValue(expression)
                is SqlExpr.Parameter -> parameters[expression.index]
                is SqlExpr.Column -> columnBinding(expression).let { row[it] ?: outerRow[it] ?: SqlValue.Null }
                is SqlExpr.Star -> throw SqlException(SqlErrorCode.BINDING, "Unexpected wildcard", expression.position)
                is SqlExpr.Unary -> {
                    val value = eval(expression.operand, row, group)
                    when {
                        expression.operator == "NOT" -> sqlNot(value)
                        value == SqlValue.Null -> value
                        value is SqlValue.Float64 -> SqlValue.Float64(if (expression.operator == "-") -value.value else value.value)
                        else -> SqlValue.Exact(if (expression.operator == "-") -value.decimal() else value.decimal())
                    }
                }
                is SqlExpr.Binary -> binary(expression, row, group)
                is SqlExpr.Is -> {
                    val value = eval(expression.operand, row, group)
                    val matches = when (expression.test) {
                        "NULL", "UNKNOWN" -> value == SqlValue.Null
                        "TRUE" -> value.truth() == true
                        "FALSE" -> value.truth() == false
                        else -> throw SqlException(SqlErrorCode.BINDING, "Unknown IS predicate")
                    }
                    SqlValue.Bool(matches != expression.negated)
                }
                is SqlExpr.In -> listMembership(expression, row, group)
                is SqlExpr.Between -> {
                    val value = eval(expression.operand, row, group)
                    val lower = sqlCompare(value, eval(expression.lower, row, group))?.let { it >= 0 }
                    val upper = sqlCompare(value, eval(expression.upper, row, group))?.let { it <= 0 }
                    sqlAnd(truthValue(lower), truthValue(upper)).let { if (expression.negated) sqlNot(it) else it }
                }
                is SqlExpr.Like -> {
                    val value = eval(expression.operand, row, group)
                    val pattern = eval(expression.pattern, row, group)
                    val escape = expression.escape?.let { eval(it, row, group) }
                    if (value == SqlValue.Null || pattern == SqlValue.Null || escape == SqlValue.Null) SqlValue.Null else {
                        val reusable = (expression.pattern is SqlExpr.Literal || expression.pattern is SqlExpr.Parameter) &&
                            (expression.escape == null || expression.escape is SqlExpr.Literal || expression.escape is SqlExpr.Parameter)
                        val matched = like(value.text(), pattern.text(), escape?.text(), budget, reusable)
                        SqlValue.Bool(matched != expression.negated)
                    }
                }
                is SqlExpr.Call -> if (expression.name.normalized in aggregateNames) aggregateResults?.get(expression) ?: aggregate(expression, group ?: error("Missing aggregate group")) else function(expression, row, group)
                is SqlExpr.Window -> windowResults[expression]?.get(windowRow) ?: throw SqlException(SqlErrorCode.EXECUTION_STATE, "Missing window result", expression.position)
                is SqlExpr.Cast -> cast(eval(expression.operand, row, group), expression)
                is SqlExpr.Case -> {
                    val operand = expression.operand?.let { eval(it, row, group) }
                    var selected: SqlExpr? = expression.otherwise
                    for ((condition, value) in expression.branches) {
                        val conditionValue = eval(condition, row, group)
                        if (if (expression.operand == null) conditionValue.truth() == true else sqlCompare(operand!!, conditionValue) == 0) {
                            selected = value
                            break
                        }
                    }
                    selected?.let { eval(it, row, group) } ?: SqlValue.Null
                }
                is SqlExpr.Subquery -> {
                    val child = plan.subqueries.getValue(expression)
                    val result = subquery(child, scopeFor(child, row))
                    try {
                        if (result.values.size > 1) throw SqlException(SqlErrorCode.TYPE, "Scalar subquery returned more than one row", expression.position)
                        result.values.singleOrNull()?.single() ?: SqlValue.Null
                    } finally { result.close() }
                }
                is SqlExpr.Exists -> {
                    val child = plan.subqueries.getValue(expression)
                    SqlValue.Bool(exists(child, scopeFor(child, row)) != expression.negated)
                }
                is SqlExpr.InQuery -> queryMembership(expression, row, group)
            }
        } catch (error: ArithmeticException) {
            throw SqlException(SqlErrorCode.ARITHMETIC, error.message ?: "SQL arithmetic failed", expression.position, error)
        } catch (error: IllegalArgumentException) {
            if (error is SqlException) throw error
            throw SqlException(SqlErrorCode.TYPE, error.message ?: "Invalid SQL value", expression.position, error)
        }
        if (result is SqlValue.Collection && plan.expressionTypes[expression]?.type != SqlType.COLLECTION) throw SqlException(SqlErrorCode.UNSUPPORTED, "Collections must be expanded with UNNEST", expression.position)
        return budget.checkValue(coerceSqlValue(result, plan.expressionTypes[expression]?.type ?: result.type))
    }

    private suspend fun listMembership(expression: SqlExpr.In, row: InputRow, group: List<InputRow>?): SqlValue {
        val value = eval(expression.operand, row, group)
        val terms = expression.values
        val first = terms.firstOrNull()
        val reusable = first is SqlExpr.Literal || first is SqlExpr.Parameter
        return membership(expression, value, terms.size, expression.negated, reusable) { i, index ->
            val candidate = terms[i]
            val other = eval(candidate, row, group)
            if (index != null && !index.complete) {
                index.record(when (candidate) {
                    is SqlExpr.Parameter -> parameters[candidate.index]
                    is SqlExpr.Literal -> other
                    else -> null
                })
            }
            other
        }
    }

    private suspend fun queryMembership(expression: SqlExpr.InQuery, row: InputRow, group: List<InputRow>?): SqlValue {
        val value = eval(expression.operand, row, group)
        val child = plan.subqueries.getValue(expression)
        val rows = subquery(child, scopeFor(child, row))
        return try {
            membership(expression, value, rows.values.size, expression.negated, child.externalColumns.isEmpty()) { i, index ->
                budget.step()
                val other = rows.values[i].single()
                if (index != null && !index.complete) index.record(other)
                other
            }
        } finally { rows.close() }
    }

    private fun scopeFor(child: BoundQuery, row: InputRow): InputRow = when {
        child.externalColumns.isEmpty() -> emptyMap()
        outerRow.isEmpty() -> row
        row.isEmpty() -> outerRow
        else -> outerRow + row
    }

    private fun membershipIndex(expression: SqlExpr, size: Int, key: SqlValue): MembershipIndex? {
        val sites = membershipSites ?: mutableListOf<MembershipSite>().also { membershipSites = it }
        val site = sites.firstOrNull { it.expression === expression }
        if (site == null) {
            // Keep the first visit linear so single-use predicates do not build a set.
            if (sites.size < MAX_CACHED_PREDICATES_PER_KIND) sites.add(MembershipSite(expression))
            return null
        }
        val index = site.index ?: budget.indexMembership(site, size)
        return index?.takeIf { it.accepts(key) }
    }

    private inline fun membership(
        expression: SqlExpr, value: SqlValue, size: Int, negated: Boolean, reusable: Boolean,
        candidate: (Int, MembershipIndex?) -> SqlValue,
    ): SqlValue {
        val key = if (reusable && size >= 16) value.membershipKey() else null
        val index = key?.let { membershipIndex(expression, size, it) }
        if (index != null && key in index.keys) return SqlValue.Bool(!negated)
        var unknown = index?.hasNull == true || (value == SqlValue.Null && size > 0)
        for (i in (index?.count ?: 0) until size) {
            val comparison = sqlCompare(value, candidate(i, index))
            if (comparison == 0) return SqlValue.Bool(!negated)
            if (comparison == null) unknown = true
        }
        return if (unknown) SqlValue.Null else SqlValue.Bool(negated)
    }

    private suspend fun binary(expression: SqlExpr.Binary, row: InputRow, group: List<InputRow>?): SqlValue {
        val left = eval(expression.left, row, group)
        if (expression.operator == "AND" && left.truth() == false) return SqlValue.Bool(false)
        if (expression.operator == "OR" && left.truth() == true) return SqlValue.Bool(true)
        val right = eval(expression.right, row, group)
        return when (expression.operator) {
            "AND" -> sqlAnd(left, right)
            "OR" -> sqlOr(left, right)
            "IS DISTINCT FROM", "IS NOT DISTINCT FROM" -> {
                val same = if (left == SqlValue.Null || right == SqlValue.Null) left == right else sqlCompare(left, right) == 0
                SqlValue.Bool(same == (expression.operator == "IS NOT DISTINCT FROM"))
            }
            "=", "!=", "<>", "<", "<=", ">", ">=" -> truthValue(sqlCompare(left, right)?.let {
                when (expression.operator) { "=" -> it == 0; "!=", "<>" -> it != 0; "<" -> it < 0; "<=" -> it <= 0; ">" -> it > 0; else -> it >= 0 }
            })
            "||" -> if (left == SqlValue.Null || right == SqlValue.Null) SqlValue.Null else {
                checkStringSize(left.text().length.toLong() + right.text().length)
                SqlValue.Text(left.text() + right.text())
            }
            else -> arithmetic(expression.operator, left, right)
        }
    }

    internal fun arithmetic(operator: String, left: SqlValue, right: SqlValue): SqlValue {
        if (left == SqlValue.Null || right == SqlValue.Null) return SqlValue.Null
        if (left is SqlValue.Float64 && right is SqlValue.Float64) {
            if (right.value == 0.0 && (operator == "/" || operator == "%")) throw ArithmeticException("Division by zero")
            val result = when (operator) { "+" -> left.value + right.value; "-" -> left.value - right.value; "*" -> left.value * right.value; "/" -> left.value / right.value; "%" -> left.value % right.value; else -> error("Unknown arithmetic operator") }
            if (!result.isFinite()) throw ArithmeticException("Floating arithmetic overflow")
            return SqlValue.Float64(result)
        }
        val l = left.decimal()
        val r = right.decimal()
        if ((operator == "/" || operator == "%") && r.compareTo(decimalZero) == 0) throw ArithmeticException("Division by zero")
        return SqlValue.Exact(when (operator) {
            "+" -> l + r
            "-" -> l - r
            "*" -> l.multiplyRounded(r, minOf(18u, l.scale + r.scale))
            "/" -> l.divideRounded(r, maxOf(6u, l.scale, r.scale))
            "%" -> l % r
            else -> throw SqlException(SqlErrorCode.UNSUPPORTED, "Unsupported arithmetic operator '$operator'")
        })
    }

    private suspend fun aggregate(call: SqlExpr.Call, group: List<InputRow>): SqlValue {
        val state = SqlAggregateState(call, this, budget)
        try {
            for (row in group) state.add(row)
            return state.result()
        } finally {
            state.close()
        }
    }

    private suspend fun function(call: SqlExpr.Call, row: InputRow, group: List<InputRow>?): SqlValue {
        val name = call.name.normalized
        if (name == "coalesce") {
            for (argument in call.arguments) eval(argument, row, group).let { if (it != SqlValue.Null) return it }
            return SqlValue.Null
        }
        if (name == "concat") {
            val arguments = call.arguments.map { eval(it, row, group) }
            if (arguments.any { it == SqlValue.Null }) return SqlValue.Null
            val length = arguments.sumOf { it.text().length.toLong() }
            checkStringSize(length)
            return SqlValue.Text(buildString(length.toInt()) { for (argument in arguments) append(argument.text()) })
        }
        // Fixed-arity functions are eager, including arguments after NULL.
        val first = eval(call.arguments[0], row, group)
        val second = call.arguments.getOrNull(1)?.let { eval(it, row, group) }
        val third = call.arguments.getOrNull(2)?.let { eval(it, row, group) }
        if (name == "nullif") return if (sqlCompare(first, requireNotNull(second)) == 0) SqlValue.Null else first
        if (first == SqlValue.Null || second == SqlValue.Null || third == SqlValue.Null) return SqlValue.Null
        return when (name) {
            "lower" -> SqlValue.Text(first.text().lowercase())
            "upper" -> SqlValue.Text(first.text().uppercase())
            "length", "char_length" -> {
                var count = 0L
                var index = 0
                val text = first.text()
                while (index < text.length) {
                    budget.step()
                    index += text.pointWidth(index)
                    count++
                }
                SqlValue.Int64(count)
            }
            "trim" -> SqlValue.Text(first.text().trim(' '))
            "ltrim" -> SqlValue.Text(first.text().trimStart(' '))
            "rtrim" -> SqlValue.Text(first.text().trimEnd(' '))
            "substring", "substr" -> {
                val start = exactLong(requireNotNull(second), "Substring start")
                val length = third?.let { exactLong(it, "Substring length") }
                if (length != null && length < 0) throw SqlException(SqlErrorCode.TYPE, "Substring length cannot be negative")
                SqlValue.Text(sqlSubstring(first.text(), start, length, budget))
            }
            "abs" -> if (first is SqlValue.Float64) SqlValue.Float64(abs(first.value)) else SqlValue.Exact(first.decimal().let { if (it < decimalZero) -it else it })
            "floor", "ceil", "ceiling" -> if (first is SqlValue.Float64) SqlValue.Float64(if (name == "floor") floor(first.value) else ceil(first.value)) else {
                val decimal = first.decimal()
                val rounded = decimal.rescaleRounded(0u)
                SqlValue.Exact(when {
                    name == "floor" && rounded > decimal -> rounded - decimalOne
                    name != "floor" && rounded < decimal -> rounded + decimalOne
                    else -> rounded
                })
            }
            "round" -> {
                val scale = second?.let { exactLong(it, "Rounding scale") } ?: 0L
                if (scale !in 0..18) throw SqlException(SqlErrorCode.TYPE, "ROUND scale must be 0..18")
                if (first is SqlValue.Float64) {
                    val factor = 10.0.pow(scale.toInt())
                    val scaled = first.value * factor
                    // At this magnitude no fractional digits are representable. Avoid an
                    // intermediate infinity when the original result is already rounded.
                    SqlValue.Float64(if (scaled.isFinite()) round(scaled) / factor else first.value)
                } else SqlValue.Exact(first.decimal().rescaleRounded(scale.toUInt()))
            }
            "date_part" -> datePart(first.text(), requireNotNull(second))
            else -> throw SqlException(SqlErrorCode.UNSUPPORTED, "Unsupported function '$name'")
        }
    }

    private fun cast(value: SqlValue, expression: SqlExpr.Cast): SqlValue {
        if (value == SqlValue.Null) return value
        val type = castType(expression.type.name, expression)
        if (type == value.type && type != SqlType.DECIMAL) return value
        if (value is SqlValue.Int64 && type == SqlType.UINT64 && value.value >= 0L) return SqlValue.UInt64(value.value.toULong())
        if (value is SqlValue.UInt64 && type == SqlType.INT64 && value.value <= Long.MAX_VALUE.toULong()) return SqlValue.Int64(value.value.toLong())
        return when (type) {
            SqlType.TEXT -> SqlValue.Text(value.display())
            SqlType.BOOLEAN -> when (value) {
                is SqlValue.Bool -> value
                is SqlValue.Text -> when (asciiLower(value.value)) { "true" -> SqlValue.Bool(true); "false" -> SqlValue.Bool(false); else -> throw SqlException(SqlErrorCode.TYPE, "Invalid BOOLEAN text") }
                else -> throw SqlException(SqlErrorCode.TYPE, "Cannot cast ${value.type} to BOOLEAN")
            }
            SqlType.INT64 -> SqlValue.Int64(if (value is SqlValue.Float64) {
                floatingInteger(value.value, Long.MIN_VALUE.toDouble(), -Long.MIN_VALUE.toDouble()).toLong()
            } else decimalForCast(value).rescaleExact(0u).toString().toLong())
            SqlType.UINT64 -> SqlValue.UInt64(if (value is SqlValue.Float64) {
                floatingInteger(value.value, 0.0, ULong.MAX_VALUE.toDouble()).toULong()
            } else decimalForCast(value).rescaleExact(0u).toString().toULong())
            SqlType.DECIMAL -> {
                val scale = expression.type.scale ?: if (expression.type.precision != null) 0 else null
                val decimal = decimalForCast(value).let {
                    when {
                        scale != null -> it.rescaleRounded(scale.toUInt())
                        it.scale == 0u -> it
                        else -> Decimal.parse(canonicalDecimal(it))
                    }
                }
                val precision = expression.type.precision
                if (precision != null) {
                    var digits = 0
                    for (character in decimal.toString()) {
                        if (character in '1'..'9' || character == '0' && digits > 0) digits++
                    }
                    if (digits > precision) throw ArithmeticException("DECIMAL precision overflow")
                }
                SqlValue.Exact(decimal)
            }
            SqlType.FLOAT64 -> when {
                value is SqlValue.Float64 -> value
                value is SqlValue.Text || value.type.isNumeric -> SqlValue.Float64(value.display().toDouble())
                else -> throw SqlException(SqlErrorCode.TYPE, "Cannot cast ${value.type} to FLOAT64")
            }
            SqlType.DATE -> if (value is SqlValue.Date) value else SqlValue.Date(LocalDate.parse(value.text()))
            SqlType.TIME -> if (value is SqlValue.Time) value else SqlValue.Time(LocalTime.parse(value.text()))
            SqlType.TIMESTAMP -> if (value is SqlValue.Timestamp) value else SqlValue.Timestamp(LocalDateTime.parse(value.text().replace(' ', 'T')))
            SqlType.BINARY -> if (value is SqlValue.Binary) value else SqlValue.Binary(Bytes(value.text()))
            else -> throw SqlException(SqlErrorCode.TYPE, "Unsupported conversion to $type")
        }
    }

    private fun floatingInteger(value: Double, minimum: Double, maximumExclusive: Double): Double {
        if (value < minimum || value >= maximumExclusive) throw ArithmeticException("Integer cast is outside the target range")
        if (floor(value) != value) throw ArithmeticException("Integer cast would lose the fractional part")
        return value
    }

    private fun decimalForCast(value: SqlValue): Decimal = when {
        value is SqlValue.Text -> Decimal.parse(value.value)
        value is SqlValue.Float64 -> Decimal.parse(expandScientific(value.value.toString()))
        value.type.isNumeric -> value.decimal()
        else -> throw SqlException(SqlErrorCode.TYPE, "Cannot cast ${value.type} to an exact number")
    }

    private fun checkStringSize(characters: Long) {
        val maximum = minOf(Int.MAX_VALUE.toLong(), (budget.options.maxBufferedBytes - 32) / 2)
        if (characters > maximum) budget.exceeded("stringCharacters", maxOf(0, maximum), characters)
    }
}

internal fun SqlValue.text(): String = (this as? SqlValue.Text)?.value ?: throw SqlException(SqlErrorCode.TYPE, "Expected TEXT, found $type")

internal fun exactLong(value: SqlValue, label: String): Long = try {
    if (value is SqlValue.Float64) throw SqlException(SqlErrorCode.TYPE, "$label requires an exact integer")
    if (value is SqlValue.Int64) value.value else value.decimal().rescaleExact(0u).unscaledValue
} catch (error: IllegalArgumentException) {
    if (error is SqlException) throw error
    throw SqlException(SqlErrorCode.TYPE, "$label is outside the signed integer range", cause = error)
} catch (error: ArithmeticException) {
    throw SqlException(SqlErrorCode.TYPE, "$label requires an integer", cause = error)
}

private fun datePart(part: String, value: SqlValue): SqlValue {
    val date = when (value) { is SqlValue.Date -> value.value; is SqlValue.Timestamp -> value.value.date; else -> null }
    val time = when (value) { is SqlValue.Time -> value.value; is SqlValue.Timestamp -> value.value.time; else -> null }
    val result = when (asciiLower(part)) {
        "year" -> date?.year
        "month" -> date?.month?.ordinal?.plus(1)
        "day" -> date?.day
        "hour" -> time?.hour
        "minute" -> time?.minute
        "second" -> time?.second
        else -> throw SqlException(SqlErrorCode.UNSUPPORTED, "Unknown date part '$part'")
    } ?: throw SqlException(SqlErrorCode.TYPE, "Date part '$part' does not apply to ${value.type}")
    return SqlValue.Int64(result.toLong())
}

private fun String.pointWidth(index: Int): Int =
    if (this[index].isHighSurrogate() && index + 1 < length && this[index + 1].isLowSurrogate()) 2 else 1

/** SQL positions start at one. A start before one consumes part of the requested length. */
private suspend fun sqlSubstring(text: String, start: Long, length: Long?, budget: SqlBudget): String {
    val first = start.coerceAtLeast(1)
    val end = if (length == null || start > Long.MAX_VALUE - length) Long.MAX_VALUE else start + length
    if (end <= first || first > text.length) return ""
    var position = 1L
    var offset = 0
    while (offset < text.length && position < first) {
        budget.step()
        offset += text.pointWidth(offset)
        position++
    }
    val from = offset
    while (offset < text.length && position < end) {
        budget.step()
        offset += text.pointWidth(offset)
        position++
    }
    val bytes = 32L + (offset - from) * 2L
    budget.retain(bytes)
    return try { text.substring(from, offset) } finally { budget.release(bytes) }
}

private const val LikeMany = -1
private const val LikeOne = -2
private const val LikeEnd = -3

/** Compile only the pattern. Nonnegative tokens are offsets of literal code points. */
private suspend fun like(text: String, pattern: String, escape: String?, budget: SqlBudget, reusable: Boolean): Boolean {
    if (reusable) budget.findPattern(pattern, escape)?.let { return it.matches(text, budget) }
    if (escape != null && (escape.isEmpty() || escape.pointWidth(0) != escape.length)) {
        throw SqlException(SqlErrorCode.TYPE, "LIKE ESCAPE must contain one character")
    }
    val bytes = 32L + Int.SIZE_BYTES * pattern.length.toLong()
    budget.retain(bytes)
    try {
        val tokens = IntArray(pattern.length)
        var size = 0
        var index = 0
        while (index < pattern.length) {
            budget.step()
            val escaped = escape != null && pattern.startsWith(escape, index) && pattern.pointWidth(index) == escape.length
            if (escaped) {
                index += escape.length
                if (index == pattern.length) throw SqlException(SqlErrorCode.TYPE, "LIKE pattern ends with ESCAPE")
            }
            tokens[size++] = when {
                escaped -> index
                pattern[index] == '%' -> LikeMany
                pattern[index] == '_' -> LikeOne
                else -> index
            }
            index += pattern.pointWidth(index)
        }
        val compiled = LikePattern(pattern, escape, tokens, size, bytes)
        val result = compiled.matches(text, budget)
        if (reusable) budget.keepPattern(compiled)
        return result
    } finally { budget.release(bytes) }
}

internal class LikePattern(
    val pattern: String,
    val escape: String?,
    private val tokens: IntArray,
    private val size: Int,
    val bytes: Long,
) {
    suspend fun matches(text: String, budget: SqlBudget): Boolean {
        var input = 0
        var token = 0
        var wildcard = -1
        var retryInput = 0
        while (input < text.length) {
            budget.step()
            val current = if (token < size) tokens[token] else LikeEnd
            val width = text.pointWidth(input)
            when {
                current == LikeMany -> {
                    // A final unescaped '%' accepts the entire remaining suffix.
                    if (token == size - 1) return true
                    wildcard = token++
                    retryInput = input
                }
                current == LikeOne || current >= 0 && pattern.pointWidth(current) == width &&
                    text.regionMatches(input, pattern, current, width) -> {
                    input += width
                    token++
                }
                wildcard >= 0 -> {
                    token = wildcard + 1
                    retryInput += text.pointWidth(retryInput)
                    input = retryInput
                }
                else -> return false
            }
        }
        while (token < size && tokens[token] == LikeMany) {
            budget.step()
            token++
        }
        return token == size
    }
}


internal class SqlSubqueryRows(val values: List<List<SqlValue>>, private val release: () -> Unit = {}) {
    fun close() = release()
}
