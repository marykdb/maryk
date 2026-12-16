package maryk.sql

import maryk.sql.syntax.SqlBoundKind
import maryk.sql.syntax.SqlFrameUnit
import maryk.sql.syntax.SqlWindowBound
import maryk.sql.syntax.SqlExpr
import maryk.sql.syntax.SqlWindowFrame

private data class WindowRow(val index: Int, val row: InputRow, val order: List<SqlValue>)

private fun SqlEvaluator.sameWindowOrder(left: SqlExpr.Window, right: SqlExpr.Window): Boolean {
    // The binder shares lists for a named window. For independent inline
    // specifications, require the same bound columns, including source identity.
    if (left.partitionBy === right.partitionBy && left.orderBy === right.orderBy) return true
    if (left.partitionBy.size != right.partitionBy.size || left.orderBy.size != right.orderBy.size) return false
    fun sameColumn(a: SqlExpr, b: SqlExpr) =
        a is SqlExpr.Column && b is SqlExpr.Column && columnBinding(a) === columnBinding(b)
    if (left.partitionBy.indices.any { !sameColumn(left.partitionBy[it], right.partitionBy[it]) }) return false
    return left.orderBy.indices.all {
        val a = left.orderBy[it]
        val b = right.orderBy[it]
        a.ascending == b.ascending && (a.nullsFirst ?: !a.ascending) == (b.nullsFirst ?: !b.ascending) &&
            sameColumn(a.expression, b.expression)
    }
}

// Sliding frames can revisit a departing row. Never issue another read, run
// a scratch-buffer operation or evaluate a skipped branch on its way out.
private fun repeatableWindowInput(expression: SqlExpr): Boolean =
    if (expression is SqlExpr.Case) children(expression).all(::repeatableWindowInput)
    else isSafeToReorder(expression)

private suspend fun SqlEvaluator.canSlide(call: SqlExpr.Call, rows: List<WindowRow>): Boolean {
    if (call.filter != null && !repeatableWindowInput(call.filter)) return false
    val argument = call.arguments.single()
    if (call.name.normalized == "count") return argument is SqlExpr.Star || repeatableWindowInput(argument)
    val column = argument as? SqlExpr.Column ?: return false
    val binding = columnBinding(column)
    val type = binding.column.type
    when (call.name.normalized) {
        "min", "max" -> return type != SqlType.ANY && !call.distinct
        "sum", "avg" -> if (type != SqlType.DECIMAL) return type == SqlType.INT64 || type == SqlType.UINT64
        else -> return false
    }

    // Subtraction must preserve the scale of a fresh sum. Check the stored
    // values without evaluating expressions outside the requested frames.
    // Ten spare digits cover the sum of up to Int.MAX_VALUE terms, including
    // intermediate totals which the ordinary aggregate checks for overflow.
    var scale: UInt? = null
    for (row in rows) {
        budget.step()
        val value = row.row[binding] ?: outerRow[binding] ?: continue
        if (value == SqlValue.Null) continue
        if (value !is SqlValue.Exact || value.value.toString().length > MAX_NUMERIC_DIGITS - 10) return false
        if (scale != null && scale != value.value.scale) return false
        scale = value.value.scale
    }
    return true
}

/** Constant offsets make both frame boundaries monotone within a sorted partition. */
private class SlidingWindow(
    private val rows: List<WindowRow>,
    private val call: SqlExpr.Call,
    private val evaluator: SqlEvaluator,
    private val state: SqlAggregateState,
) {
    private var first = 0
    private var next = 0
    private val minimum = call.name.normalized == "min"
    private val candidates = if (minimum || call.name.normalized == "max") ArrayDeque<Int>() else null

    private suspend fun value(index: Int) = evaluator.eval(call.arguments.single(), rows[index].row)

    suspend fun advance(start: Int, end: Int): SqlValue {
        if (candidates == null) {
            while (first < start && first < next) state.removeFromWindow(rows[first++].row)
            first = start
            next = maxOf(next, start)
            while (next <= end) state.add(rows[next++].row)
            return state.result()
        }

        // Retain only positions in the already buffered partition. Each one
        // enters and leaves the deque at most once. Keep the first equal value.
        while (candidates.isNotEmpty() && candidates.first() < start) {
            evaluator.budget.step()
            candidates.removeFirst()
            evaluator.budget.buffers.release(8L)
        }
        next = maxOf(next, start)
        while (next <= end) {
            val index = next++
            if (call.filter != null && evaluator.eval(call.filter, rows[index].row).truth() != true) continue
            val current = value(index)
            if (current == SqlValue.Null) continue
            while (candidates.isNotEmpty()) {
                val comparison = sqlCompare(current, value(candidates.last()))!!
                if (minimum && comparison >= 0 || !minimum && comparison <= 0) break
                candidates.removeLast()
                evaluator.budget.buffers.release(8L)
            }
            evaluator.budget.buffers.retain(8L)
            candidates.addLast(index)
        }
        return candidates.firstOrNull()?.let { value(it) } ?: SqlValue.Null
    }

    fun close() {
        if (candidates != null) evaluator.budget.buffers.release(8L * candidates.size)
    }
}

private suspend fun SqlEvaluator.frameOffset(bound: SqlWindowBound, unit: SqlFrameUnit): SqlValue? {
    val value = eval(bound.offset ?: return null)
    if (unit == SqlFrameUnit.ROWS) return SqlValue.Int64(nonNegative(value, "windowFrameOffset"))
    val zero = if (value is SqlValue.Float64) SqlValue.Float64(0.0) else SqlValue.Int64(0)
    if (!value.type.isNumeric || sqlCompare(value, zero)!! < 0) {
        throw SqlException(SqlErrorCode.TYPE, "RANGE offset must be a nonnegative number")
    }
    return value
}

/** Keep common integral RANGE bounds exact without creating a Decimal per row.
 * Beyond either integer domain the ordinary arbitrary-precision path applies. */
private fun integralBoundary(value: SqlValue, offset: SqlValue, subtract: Boolean): SqlValue? {
    val distance = (offset as? SqlValue.Int64)?.value ?: return null
    return when (value) {
        is SqlValue.Int64 -> when {
            subtract && value.value >= Long.MIN_VALUE + distance -> SqlValue.Int64(value.value - distance)
            !subtract && value.value <= Long.MAX_VALUE - distance -> SqlValue.Int64(value.value + distance)
            else -> null
        }
        is SqlValue.UInt64 -> when {
            subtract && value.value >= distance.toULong() -> SqlValue.UInt64(value.value - distance.toULong())
            subtract -> SqlValue.Int64(value.value.toLong() - distance)
            value.value <= ULong.MAX_VALUE - distance.toULong() -> SqlValue.UInt64(value.value + distance.toULong())
            else -> null
        }
        else -> null
    }
}

private suspend fun SqlEvaluator.positionArgument(window: SqlExpr.Window): Long {
    val arguments = window.call.arguments
    return when (window.call.name.normalized) {
        "ntile" -> nonNegative(eval(arguments.single()), "windowBuckets").also {
            if (it == 0L) throw SqlException(SqlErrorCode.TYPE, "NTILE requires a positive bucket count")
        }
        "nth_value" -> nonNegative(eval(arguments[1]), "windowNth").also {
            if (it == 0L) throw SqlException(SqlErrorCode.TYPE, "NTH_VALUE requires a positive index")
        }
        "lag", "lead" -> arguments.getOrNull(1)?.let { nonNegative(eval(it), "windowOffset") } ?: 1L
        else -> 1L
    }
}

/** Window operators share the normal execution, expression and logical memory budgets. */
internal suspend fun calculateWindows(
    windows: List<SqlExpr.Window>, rows: List<InputRow>, evaluator: SqlEvaluator, budget: SqlBudget, memory: SqlMemory,
): Map<SqlExpr.Window, MutableList<SqlValue>> {
    val results = linkedMapOf<SqlExpr.Window, MutableList<SqlValue>>()
    val scratch = SqlMemory(budget)
    val partitions = linkedMapOf<Any, MutableList<WindowRow>>()
    var reuse = false
    try {
        for ((position, window) in windows.withIndex()) {
            // Frames, offsets, aggregate state and result buffers stay per function.
            val nextWindow = windows.getOrNull(position + 1)
            val keepOrder = nextWindow != null && evaluator.sameWindowOrder(window, nextWindow)
            // These arguments are constant for the entire window, even when no rows match.
            val name = window.call.name.normalized
            val startOffset = evaluator.frameOffset(window.frame.start, window.frame.unit)
            val endOffset = evaluator.frameOffset(window.frame.end, window.frame.unit)
            val positionArgument = evaluator.positionArgument(window)
            memory.retain(rows.size * 8L)
            val values = MutableList<SqlValue>(rows.size) { SqlValue.Null }
            if (!reuse) for ((index, row) in rows.withIndex()) {
                budget.step()
                val partitionValues = when (window.partitionBy.size) {
                    0 -> emptyList()
                    1 -> listOf(evaluator.eval(window.partitionBy.single(), row))
                    else -> window.partitionBy.map { evaluator.eval(it, row) }
                }
                val key = partitionValues.sqlRowKey()
                val partition = partitions.getOrPut(key) {
                    if (partitions.size >= budget.options.maxGroups) budget.exceeded("windowPartitions", budget.options.maxGroups.toLong(), partitions.size.toLong() + 1)
                    scratch.retain(96L + partitionValues.sumOf(::valueBytes))
                    mutableListOf()
                }
                val order = window.orderBy.map { evaluator.eval(it.expression, row) }
                scratch.retain(64L + order.sumOf(::valueBytes))
                partition += WindowRow(index, row, order)
            }
            suspend fun assign(row: WindowRow, value: SqlValue) {
                budget.step()
                memory.retain(valueBytes(value))
                values[row.index] = budget.checkValue(value)
            }
            for (ordered in partitions.values) {
                if (!reuse && window.orderBy.isNotEmpty()) sqlStableSort(ordered, budget) { a, b ->
                    compareOrderValues(a.order, b.order, window.orderBy)
                }
                var rangeStart = 0
                var rangeEnd = 0
                suspend fun boundary(index: Int, bound: SqlWindowBound, offset: SqlValue?, start: Boolean): Int {
                    when (bound.kind) {
                        SqlBoundKind.UNBOUNDED_PRECEDING -> return 0
                        SqlBoundKind.UNBOUNDED_FOLLOWING -> return ordered.lastIndex
                        else -> Unit
                    }
                    if (window.frame.unit == SqlFrameUnit.ROWS) {
                        val distance = (offset as SqlValue.Int64?)?.value?.coerceAtMost(ordered.size.toLong() + 1) ?: 0L
                        val target = index.toLong() + if (bound.kind == SqlBoundKind.PRECEDING) -distance else distance
                        return target.coerceIn(if (start) 0L else -1L, if (start) ordered.size.toLong() else ordered.lastIndex.toLong()).toInt()
                    }
                    val order = ordered[index].order
                    var threshold = order
                    var beyondFiniteRange: Int? = null
                    if (offset != null && order.single() != SqlValue.Null) {
                        val value = order.single()
                        val amount = if (value is SqlValue.Float64 && offset !is SqlValue.Float64) {
                            val floating = offset.decimal().toString().toDouble()
                            if (!floating.isFinite()) throw SqlException(SqlErrorCode.ARITHMETIC, "RANGE offset exceeds floating numeric range", window.position)
                            SqlValue.Float64(floating)
                        } else offset
                        val subtract = (bound.kind == SqlBoundKind.PRECEDING) == window.orderBy.single().ascending
                        if (value is SqlValue.Float64 && amount is SqlValue.Float64) {
                            val boundValue = if (subtract) value.value - amount.value else value.value + amount.value
                            if (boundValue.isInfinite()) {
                                // Every finite value precedes +infinity in ascending order.
                                beyondFiniteRange = if (subtract == window.orderBy.single().ascending) 1 else -1
                            } else {
                                threshold = listOf(SqlValue.Float64(boundValue))
                            }
                        } else {
                            threshold = listOf(try {
                                integralBoundary(value, amount, subtract)
                                    ?: budget.checkValue(evaluator.arithmetic(if (subtract) "-" else "+", value, amount))
                            } catch (error: ArithmeticException) {
                                throw SqlException(SqlErrorCode.ARITHMETIC, error.message ?: "RANGE boundary overflow", window.position, error)
                            })
                        }
                    }
                    // Offsets are constant, so each threshold moves in sort
                    // order. Keep the two cursors independent for empty frames.
                    var cursor = if (start) rangeStart else rangeEnd
                    while (cursor < ordered.size) {
                        budget.step()
                        val candidate = ordered[cursor].order
                        val comparison = if (beyondFiniteRange != null && candidate.single() != SqlValue.Null) {
                            beyondFiniteRange
                        } else compareOrderValues(candidate, threshold, window.orderBy)
                        if (comparison > 0 || start && comparison == 0) break
                        cursor++
                    }
                    if (start) rangeStart = cursor else rangeEnd = cursor
                    return if (start) cursor else cursor - 1
                }
                when (name) {
                    "row_number", "rank", "dense_rank" -> {
                        var rank = 1L
                        var dense = 1L
                        for ((index, row) in ordered.withIndex()) {
                            if (index > 0 && compareOrderValues(ordered[index - 1].order, row.order, window.orderBy) != 0) { rank = index.toLong() + 1; dense++ }
                            assign(row, SqlValue.Int64(when (name) { "row_number" -> index.toLong() + 1; "rank" -> rank; else -> dense }))
                        }
                    }
                    "ntile" -> {
                        val buckets = positionArgument
                        val count = ordered.size.toLong()
                        val width = count / buckets
                        val larger = count % buckets
                        val split = (width + 1) * larger
                        for ((index, row) in ordered.withIndex()) {
                            val bucket = if (index < split) index / (width + 1) + 1 else (index - split) / width + larger + 1
                            assign(row, SqlValue.Int64(bucket))
                        }
                    }
                    "first_value", "last_value", "nth_value" -> {
                        val nth = positionArgument
                        for ((index, row) in ordered.withIndex()) {
                            val start = boundary(index, window.frame.start, startOffset, true)
                            val end = boundary(index, window.frame.end, endOffset, false)
                            val target = if (name == "last_value") end.toLong() else if (nth > ordered.size) ordered.size.toLong() else start.toLong() + nth - 1
                            assign(row, if (target >= start && target <= end && target in 0L until ordered.size.toLong()) evaluator.eval(window.call.arguments[0], ordered[target.toInt()].row) else SqlValue.Null)
                        }
                    }
                    "lag", "lead" -> {
                        val offset = positionArgument
                        for ((index, row) in ordered.withIndex()) {
                            val target = if (name == "lag") index.toLong() - offset else if (offset > Long.MAX_VALUE - index) Long.MAX_VALUE else index + offset
                            val value = if (target in 0L until ordered.size.toLong()) evaluator.eval(window.call.arguments[0], ordered[target.toInt()].row)
                            else window.call.arguments.getOrNull(2)?.let { evaluator.eval(it, row.row) } ?: SqlValue.Null
                            assign(row, value)
                        }
                    }
                    else -> {
                        val whole = window.frame.start.kind == SqlBoundKind.UNBOUNDED_PRECEDING &&
                            window.frame.end.kind == SqlBoundKind.UNBOUNDED_FOLLOWING ||
                            window.frame == SqlWindowFrame.DEFAULT && window.orderBy.isEmpty()
                        val running = window.frame == SqlWindowFrame.DEFAULT || window.frame == SqlWindowFrame.RUNNING_ROWS
                        val countRows = name == "count" && window.call.filter == null && window.call.arguments.single() is SqlExpr.Star
                        val slide = !whole && !running && !countRows && evaluator.canSlide(window.call, ordered)
                        val state = SqlAggregateState(window.call, evaluator, budget, moving = slide)
                        try {
                            if (whole) {
                                for (row in ordered) state.add(row.row)
                                val value = state.result()
                                for (row in ordered) assign(row, value)
                            } else if (running) {
                                var start = 0
                                while (start < ordered.size) {
                                    var end = start + 1
                                    if (window.frame == SqlWindowFrame.DEFAULT) while (end < ordered.size && compareOrderValues(ordered[start].order, ordered[end].order, window.orderBy) == 0) { budget.step(); end++ }
                                    for (index in start until end) state.add(ordered[index].row)
                                    val value = state.result()
                                    for (index in start until end) assign(ordered[index], value)
                                    start = end
                                }
                            } else if (countRows) {
                                // Every row in the frame contributes, including nulls. The binder
                                // rejects DISTINCT *, so no expression or predicate is skipped.
                                for ((index, row) in ordered.withIndex()) {
                                    val start = boundary(index, window.frame.start, startOffset, true)
                                    val end = boundary(index, window.frame.end, endOffset, false)
                                    assign(row, SqlValue.Int64(maxOf(0L, end.toLong() - start + 1)))
                                }
                            } else if (slide) {
                                val sliding = SlidingWindow(ordered, window.call, evaluator, state)
                                try {
                                    for ((index, row) in ordered.withIndex()) {
                                        val start = boundary(index, window.frame.start, startOffset, true)
                                        val end = boundary(index, window.frame.end, endOffset, false)
                                        assign(row, sliding.advance(start, end))
                                    }
                                } finally { sliding.close() }
                            } else {
                                // General frames use the same aggregate contract, with every visited row charged to the work budget.
                                for ((index, row) in ordered.withIndex()) {
                                    val start = boundary(index, window.frame.start, startOffset, true)
                                    val end = boundary(index, window.frame.end, endOffset, false)
                                    val frame = SqlAggregateState(window.call, evaluator, budget)
                                    try {
                                        for (target in start..end) frame.add(ordered[target].row)
                                        assign(row, frame.result())
                                    } finally { frame.close() }
                                }
                            }
                        } finally { state.close() }
                    }
                }
            }
            results[window] = values
            reuse = keepOrder
            if (!keepOrder) {
                partitions.clear()
                scratch.close()
            }
        }
    } finally { scratch.close() }
    return results
}
