package maryk.lib

import kotlin.math.abs

/** A bounded-memory sum that preserves small contributions and scales to defer overflow. */
class CompensatedDoubleSum(initial: Double) {
    private var total = initial
    private var correction = 0.0
    private var scale = 1.0
    private var scaleRemainder = 0.0

    fun add(value: Double) {
        if (!total.isFinite() || !value.isFinite()) {
            total += value
            correction = 0.0
            scaleRemainder = 0.0
            return
        }

        var addend = value / scale
        var next = total + addend
        if (next.isInfinite()) {
            val previousCorrection = correction
            val previousScale = scale
            scale *= 2.0
            total /= 2.0
            correction /= 2.0
            scaleRemainder += (previousCorrection - correction * 2.0) * previousScale
            addend = value / scale
            next = total + addend
        }
        // Scaling can round subnormal inputs. Keep the discarded part in original units.
        if (scale != 1.0) scaleRemainder += value - addend * scale
        // Neumaier compensation retains the part that rounded away in the addition.
        correction += if (abs(total) >= abs(addend)) (total - next) + addend
            else (addend - next) + total
        total = next

        if (scale != 1.0) {
            val unscaledTotal = total * scale
            val unscaledCorrection = correction * scale
            if (unscaledTotal.isFinite() && unscaledCorrection.isFinite()) {
                total = unscaledTotal
                correction = unscaledCorrection
                scale = 1.0
            }
        }
    }

    private fun combined() = if (correction == 0.0) total else total + correction

    fun sum(): Double {
        val unscaled = combined() * scale
        return if (scaleRemainder == 0.0) unscaled else unscaled + scaleRemainder
    }

    fun average(count: Long): Double {
        require(count > 0)
        val combined = combined()
        val unscaled = combined * scale
        if (scaleRemainder != 0.0 && unscaled.isFinite()) {
            return (unscaled + scaleRemainder) / count
        }
        return if (unscaled.isFinite() || !total.isFinite()) {
            (combined / count) * scale
        } else {
            // Combining an overflowing sum before division can round away the correction
            // even when it is large enough to change the representable mean.
            (total / count + correction / count) * scale
        }
    }
}
