package maryk.sql

import maryk.core.properties.types.Decimal
import maryk.lib.CompensatedDoubleSum
import maryk.sql.syntax.SqlExpr

private val starValue = SqlValue.Int64(1)
private class Occurrences(val bytes: Long, var count: Int = 1)

/** One bounded accumulator per group and aggregate; input records are never retained. */
internal class SqlAggregateState(
    private val call: SqlExpr.Call,
    private val evaluator: SqlEvaluator,
    private val budget: SqlBudget,
    moving: Boolean = false,
) {
    private val memory = SqlMemory(budget)
    private val seen = if (call.distinct && !moving) mutableSetOf<Any>() else null
    private val occurrences = if (call.distinct && moving) mutableMapOf<Any, Occurrences>() else null
    private var count = 0L
    private var value: SqlValue = SqlValue.Null
    private var sum: SqlValue = SqlValue.Null
    private var integerSum = 0L
    private var compact = false
    private var floatingSum: CompensatedDoubleSum? = null
    private var stateBytes = 0L

    suspend fun add(row: InputRow) {
        budget.step()
        if (call.filter != null && evaluator.eval(call.filter, row).truth() != true) return
        val argument = call.arguments.single()
        val current = if (argument is SqlExpr.Star) starValue else evaluator.eval(argument, row)
        if (current == SqlValue.Null) return
        if (seen != null) {
            if (!seen.add(sqlKey(current))) return
            memory.retain(64L + valueBytes(current))
        }
        if (occurrences != null) {
            val key = sqlKey(current)
            val existing = occurrences[key]
            if (existing != null) {
                existing.count++
                return
            }
            val bytes = 64L + valueBytes(current)
            memory.retain(bytes)
            occurrences[key] = Occurrences(bytes)
        }
        count++
        when (call.name.normalized) {
            "count" -> if (count > 1L) return
            "sum", "avg" -> addToSum(current)
            "min" -> if (value == SqlValue.Null || sqlCompare(current, value)!! < 0) value = current else return
            "max" -> if (value == SqlValue.Null || sqlCompare(current, value)!! > 0) value = current else return
        }
        accountState()
    }

    /** Inverse of add for counts and fixed-scale exact sums and averages. */
    suspend fun removeFromWindow(row: InputRow) {
        budget.step()
        if (call.filter != null && evaluator.eval(call.filter, row).truth() != true) return
        val argument = call.arguments.single()
        val current = if (argument is SqlExpr.Star) starValue else evaluator.eval(argument, row)
        if (current == SqlValue.Null) return
        if (occurrences != null) {
            val key = sqlKey(current)
            val existing = occurrences.getValue(key)
            if (--existing.count > 0) return
            occurrences.remove(key)
            memory.release(existing.bytes)
        }
        count--
        if (count > 0L && call.name.normalized == "count") return
        if (count == 0L) {
            sum = SqlValue.Null
            compact = false
            integerSum = 0L
        } else if (compact || sum != SqlValue.Null) {
            if (!compact || !accumulateInteger(current, subtract = true)) {
                promoteSum()
                sum = budget.checkValue(evaluator.arithmetic("-", sum, current))
            }
        }
        accountState()
    }

    private fun accountState() {
        // Charge the same logical size as the corresponding scale-zero Decimal.
        val sumBytes = if (compact) 32L + 2L * signedLength(integerSum) else valueBytes(sum)
        val bytes = if (count == 0L) 0L else 64L + valueBytes(value) + sumBytes + if (floatingSum != null) 48L else 0L
        if (bytes > stateBytes) memory.retain(bytes - stateBytes)
        if (bytes < stateBytes) memory.release(stateBytes - bytes)
        stateBytes = bytes
    }

    // Keep exact integral inputs unboxed until the sum needs more than 64 bits.
    // Overflow leaves the old total intact so the operation can be retried exactly.
    private fun accumulateInteger(current: SqlValue, subtract: Boolean): Boolean {
        val term = when (current) {
            is SqlValue.Int64 -> current.value
            is SqlValue.UInt64 -> if (current.value <= Long.MAX_VALUE.toULong()) current.value.toLong() else return false
            else -> return false
        }
        val total = if (subtract) integerSum - term else integerSum + term
        val overflow = if (subtract) (integerSum xor term) and (integerSum xor total)
            else (integerSum xor total) and (term xor total)
        if (overflow < 0L) return false
        integerSum = total
        compact = true
        return true
    }

    private fun exactSum(): SqlValue =
        if (compact) SqlValue.Exact(Decimal.fromUnscaled(integerSum, 0u)) else sum

    private fun promoteSum() {
        if (compact) {
            sum = exactSum()
            compact = false
        }
    }

    private fun addToSum(current: SqlValue) {
        if (sum == SqlValue.Null && floatingSum == null && accumulateInteger(current, subtract = false)) return
        promoteSum()
        if (current is SqlValue.Float64 && sum == SqlValue.Null) {
            val accumulator = floatingSum
            if (accumulator == null) floatingSum = CompensatedDoubleSum(current.value)
            else accumulator.add(current.value)
            return
        }
        if (floatingSum != null) throw SqlException(SqlErrorCode.TYPE, "Aggregate mixes exact and floating values", call.position)
        sum = if (sum == SqlValue.Null) SqlValue.Exact(current.decimal()) else try {
            budget.checkValue(evaluator.arithmetic("+", sum, current))
        } catch (error: ArithmeticException) {
            throw SqlException(SqlErrorCode.ARITHMETIC, error.message ?: "Aggregate overflow", call.position, error)
        }
    }

    private fun floatingResult(value: Double): SqlValue {
        if (!value.isFinite()) throw SqlException(SqlErrorCode.ARITHMETIC, "Floating aggregate overflow", call.position)
        return SqlValue.Float64(value)
    }

    fun result(): SqlValue = when (call.name.normalized) {
        "count" -> SqlValue.Int64(count)
        "sum" -> floatingSum?.let { floatingResult(it.sum()) } ?: exactSum()
        "avg" -> floatingSum?.let { floatingResult(it.average(count)) } ?: when (val total = exactSum()) {
            SqlValue.Null -> SqlValue.Null
            else -> {
                val decimal = total.decimal()
                SqlValue.Exact(decimal.divideRounded(Decimal.fromUnscaled(count, 0u), maxOf(6u, decimal.scale)))
            }
        }
        else -> value
    }

    fun close() = memory.close()
}
