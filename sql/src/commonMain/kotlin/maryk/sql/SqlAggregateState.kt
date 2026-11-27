package maryk.sql

import maryk.core.properties.types.Decimal
import maryk.lib.CompensatedDoubleSum
import maryk.sql.syntax.SqlExpr

/** One bounded accumulator per group and aggregate; input records are never retained. */
internal class SqlAggregateState(private val call: SqlExpr.Call, private val evaluator: SqlEvaluator, private val budget: SqlBudget) {
    private val memory = SqlMemory(budget)
    private val seen = if (call.distinct) mutableSetOf<Any>() else null
    private var count = 0L
    private var value: SqlValue = SqlValue.Null
    private var sum: SqlValue = SqlValue.Null
    private var floatingSum: CompensatedDoubleSum? = null
    private var stateBytes = 0L

    suspend fun add(row: InputRow) {
        budget.step()
        if (call.filter != null && evaluator.eval(call.filter, row).truth() != true) return
        val argument = call.arguments.single()
        val current = if (argument is SqlExpr.Star) SqlValue.Int64(1) else evaluator.eval(argument, row)
        if (current == SqlValue.Null) return
        if (seen != null) {
            if (!seen.add(sqlKey(current))) return
            memory.retain(64L + valueBytes(current))
        }
        count++
        when (call.name.normalized) {
            "sum", "avg" -> addToSum(current)
            "min" -> if (value == SqlValue.Null || sqlCompare(current, value)!! < 0) value = current
            "max" -> if (value == SqlValue.Null || sqlCompare(current, value)!! > 0) value = current
        }
        memory.release(stateBytes)
        stateBytes = 64L + valueBytes(value) + valueBytes(sum) + if (floatingSum != null) 48L else 0L
        memory.retain(stateBytes)
    }

    private fun addToSum(current: SqlValue) {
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
        "sum" -> floatingSum?.let { floatingResult(it.sum()) } ?: sum
        "avg" -> floatingSum?.let { floatingResult(it.average(count)) } ?: when (val total = sum) {
            SqlValue.Null -> SqlValue.Null
            else -> {
                val decimal = total.decimal()
                SqlValue.Exact(decimal.divideRounded(Decimal.parse(count.toString()), maxOf(6u, decimal.scale)))
            }
        }
        else -> value
    }

    fun close() = memory.close()
}
