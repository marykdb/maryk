package maryk.core.aggregations.metric

import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.IsArithmeticDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.lib.CompensatedDoubleSum

/** Integral/decimal sums stay exact, and finite floating sums retain headroom for averaging. */
internal class ArithmeticAccumulator<T : Comparable<T>>(private val definition: IsArithmeticDefinition<T>) {
    private val numericType = (definition as? NumberDefinition<*>)?.type
    private val floating = numericType == Float32 || numericType == Float64
    private val exact = definition is DecimalDefinition || definition is NumberDefinition<*> &&
        !floating
    private var exactSum: Decimal? = null
    private var floatingSum: CompensatedDoubleSum? = null
    private var sum: T? = null
    var count = 0L
        private set

    fun add(value: T) {
        if (count == Long.MAX_VALUE) throw ArithmeticException("Aggregation count exceeds Long.MAX_VALUE")
        if (exact) {
            val decimal = if (definition is DecimalDefinition) (value as Decimal).rescaleExact(definition.scale)
                else Decimal.fromUnscaled(value.toString(), 0u)
            exactSum = exactSum?.plus(decimal) ?: decimal
        } else if (floating) {
            val number = if (numericType == Float32) {
                Float.fromBits((value as Float).toRawBits()).toDouble()
            } else (value as Number).toDouble()
            floatingSum?.add(number) ?: run { floatingSum = CompensatedDoubleSum(number) }
        } else {
            sum = sum?.let { definition.add(it, value) } ?: value
        }
        count++
    }

    fun sum(): T? = when {
        exact -> exactSum?.let(::result)
        floating -> floatingSum?.let { floatingResult(it, divisor = 1L) }
        else -> sum
    }

    fun average(): T? = if (exact) exactSum?.let {
        val average = if (definition is DecimalDefinition) {
            it.divideRounded(Decimal.fromUnscaled(count, 0u), definition.scale)
        } else it.divideAndRemainder(count).first
        result(average)
    } else if (floating) {
        floatingSum?.let { floatingResult(it, divisor = count) }
    } else sum?.let { definition.average(it, count) }

    @Suppress("UNCHECKED_CAST")
    private fun floatingResult(value: CompensatedDoubleSum, divisor: Long): T =
        if (numericType == Float32) value.averageFloat(divisor) as T else value.average(divisor) as T

    @Suppress("UNCHECKED_CAST")
    private fun result(value: Decimal): T = when (definition) {
        is NumberDefinition<*> -> try {
            definition.type.ofString(value.toString()) as T
        } catch (_: NumberFormatException) {
            throw ArithmeticException("Aggregation result exceeds ${definition.type} range")
        }
        is DecimalDefinition -> {
            if (!value.fitsInSignedBytes(definition.byteSize)) {
                throw ArithmeticException("Aggregation result exceeds Decimal storage range")
            }
            value as T
        }
        else -> error("Exact aggregation requires an integral or Decimal definition")
    }
}
