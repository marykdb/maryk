package maryk.core.properties.types.numeric

import maryk.core.extensions.bytes.initDouble
import maryk.core.extensions.bytes.initDoubleFromTransport
import maryk.core.extensions.bytes.writeBytes
import maryk.core.extensions.bytes.writeTransportableBytes
import maryk.core.properties.types.numeric.NumberType.Float64Type
import maryk.core.protobuf.WireType.BIT_64
import kotlin.random.Random

object Float64 : NumberDescriptor<Double>(
    size = 8,
    wireType = BIT_64,
    type = Float64Type,
    zero = 0.0
) {
    override fun sum(value1: Double, value2: Double) = value1 + value2
    override fun divide(value1: Double, value2: Double) = value1 / value2

    internal fun divideByCount(value: Double, count: Long): Double {
        val divisor = count.toDouble()
        // The converted value alone cannot distinguish 2^53 from 2^53 + 1.
        if (divisor < 9_007_199_254_740_992.0 || count == (1L shl 53)) return divide(value, divisor)

        val bits = value.toRawBits()
        val magnitude = bits and Long.MAX_VALUE
        if (magnitude == 0L || magnitude >= 0x7ff0000000000000L) return Double.fromBits(bits)
        val resultMagnitude = divideBinaryMagnitudeByCount(magnitude, count, 52)
        return Double.fromBits((bits and Long.MIN_VALUE) or resultMagnitude)
    }

    override fun fromStorageByteReader(length: Int, reader: () -> Byte): Double {
        checkStorageByteLength(length)
        return initDouble(reader)
    }
    override fun writeStorageBytes(value: Double, writer: (byte: Byte) -> Unit) = value.writeBytes(writer)
    override fun readTransportBytes(reader: () -> Byte) = initDoubleFromTransport(reader)
    override fun calculateTransportByteLength(value: Double) = this.size
    override fun writeTransportBytes(value: Double, writer: (byte: Byte) -> Unit) =
        value.writeTransportableBytes(writer)

    override fun ofString(value: String) = parseFloat64Text(value)
    override fun ofDouble(double: Double) = double
    override fun toDouble(value: Double) = value
    override fun ofInt(int: Int) = int.toDouble()
    override fun ofLong(long: Long) = long.toDouble()
    override fun createRandom() = Random.nextDouble()
    override fun isOfType(value: Any) = value is Double
}
