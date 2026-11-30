package maryk.core.properties.definitions

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.properties.WriteCacheFailer
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt8
import maryk.core.properties.types.numeric.SInt16
import maryk.core.properties.types.numeric.UInt8
import maryk.core.properties.types.numeric.UInt16
import maryk.core.properties.types.numeric.SInt64
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.WireType.BIT_32
import maryk.core.protobuf.WireType.VAR_INT
import maryk.lib.exceptions.ParseException
import maryk.test.ByteCollector
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.expect

internal class NumberDefinitionTest {
    private val def = NumberDefinition(
        type = UInt32
    )

    private val defReversed = NumberDefinition(
        type = UInt32,
        reversedStorage = true
    )

    private val defMaxDefined = NumberDefinition(
        type = SInt32,
        required = false,
        final = true,
        unique = true,
        minValue = 3254765,
        maxValue = 92763478,
        default = 4444444,
        reversedStorage = false
    )

    private val defFloat32 = NumberDefinition(
        type = Float32
    )

    private val intArray = arrayOf(
        UInt.MIN_VALUE,
        UInt.MAX_VALUE,
        32373957u
    )

    private val floatArray = floatArrayOf(
        323.73957F,
        Float.MIN_VALUE,
        Float.MAX_VALUE,
        1.4E-45F,
        3.4028235E38F,
        323.73957F
    )

    @Test
    fun averagesUseTheFullCountForNarrowIntegers() {
        expect(0.toByte()) { NumberDefinition(type = SInt8).average(0.toByte(), 256L) }
        expect(0.toByte()) { NumberDefinition(type = SInt8).average(127.toByte(), 128L) }
        expect(0.toShort()) { NumberDefinition(type = SInt16).average(32767.toShort(), 65536L) }
        expect(0) { NumberDefinition(type = SInt32).average(Int.MAX_VALUE, 4294967296L) }
        expect(0.toUByte()) { NumberDefinition(type = UInt8).average(255.toUByte(), 256L) }
        expect(0.toUShort()) { NumberDefinition(type = UInt16).average(65535.toUShort(), 65536L) }
        expect(0u) { NumberDefinition(type = UInt32).average(UInt.MAX_VALUE, 4294967296L) }
        expect((-1).toByte()) { NumberDefinition(type = SInt8).average((-3).toByte(), 2L) }
        expect(1u) { NumberDefinition(type = UInt32).average(UInt.MAX_VALUE, Int.MAX_VALUE.toLong() + 1L) }
        expect(1L) { NumberDefinition(type = SInt64).average(Long.MAX_VALUE, Long.MAX_VALUE) }
        expect(2uL) { NumberDefinition(type = UInt64).average(ULong.MAX_VALUE, Long.MAX_VALUE) }
    }

    @Test
    fun float32AveragesRoundOnceWithTheExactCount() {
        fun check(sum: Float, count: Long, expectedBits: Int) =
            expect(expectedBits) { defFloat32.average(sum, count).toRawBits() }

        check(16_777_216f, 16_777_216L, 0x3f800000)
        check(16_777_216f, 16_777_217L, 0x3f7fffff)
        check(1f, 9_007_198_717_870_111L, 0x25000001)
        check(1f, 9_223_371_487_098_994_687L, 0x20000001)
        check(1f, 9_223_371_487_098_994_688L, 0x20000000)
        check(1f, Long.MAX_VALUE, 0x20000000)
        check(1f, (1L shl 60) + 1L, 0x21800000)

        check(Float.fromBits(0x0c800000), 16_777_217L, 0x00800000)
        check(Float.fromBits(0x0c800000), 16_777_218L, 0x007fffff)
        check(Float.fromBits(0x01000000), 1L shl 25, 0)
        check(Float.fromBits(0x01c00000), 1L shl 25, 2)
        check(-Float.MIN_VALUE, Long.MAX_VALUE, Int.MIN_VALUE)
        check(-0.0f, Long.MAX_VALUE, Int.MIN_VALUE)
        check(Float.NEGATIVE_INFINITY, Long.MAX_VALUE, Float.NEGATIVE_INFINITY.toRawBits())
        assertTrue(defFloat32.average(Float.NaN, Long.MAX_VALUE).isNaN())
    }

    @Test
    fun float64AveragesRoundOnceWithTheExactCount() {
        val definition = NumberDefinition(type = Float64)
        val exactCount = 1L shl 53
        fun check(sum: Double, count: Long, expectedBits: Long) =
            expect(expectedBits) { definition.average(sum, count).toRawBits() }

        check(exactCount.toDouble(), exactCount, 0x3ff0000000000000L)
        check(exactCount.toDouble(), exactCount + 1, 0x3fefffffffffffffL)
        check(Double.MAX_VALUE, exactCount + 1, 0x7c9ffffffffffffeL)
        check(-0.0, exactCount + 1, Long.MIN_VALUE)
        check(-Double.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE)
        check(Double.fromBits(0x0020000000000000), 1L shl 54, 0L)
        check(Double.fromBits(0x0038000000000000), 1L shl 54, 2L)
    }

    @Test
    fun hasValuesSet() {
        expect(UInt32) { def.type }
    }

    @Test
    fun createRandomNumber() {
        def.createRandom()
    }

    @Test
    fun convertValuesToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (int in intArray) {
            bc.reserve(
                def.calculateStorageByteLength(int)
            )
            def.writeStorageBytes(int, bc::write)
            expect(int) { def.readStorageBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertValueToStorageBytesAndBack() {
        val bc = ByteCollector()
        bc.reserve(
            def.calculateStorageByteLength(32373957u)
        )
        def.writeStorageBytes(32373957u, bc::write)

        expect("01edfcc5") { bc.bytes?.toHexString() }

        expect(32373957u) { def.readStorageBytes(bc.size, bc::read) }
    }

    @Test
    fun convertValueToReversedStorageBytesAndBack() {
        val bc = ByteCollector()
        bc.reserve(
            defReversed.calculateStorageByteLength(32373957u)
        )
        defReversed.writeStorageBytes(32373957u, bc::write)

        expect("fe12033a") { bc.bytes?.toHexString() }

        expect(32373957u) { defReversed.readStorageBytes(bc.size, bc::read) }
    }

    @Test
    fun convertValuesToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (value in intArray) {
            bc.reserve(
                def.calculateTransportByteLengthWithKey(1, value, cacheFailer)
            )
            def.writeTransportBytesWithKey(1, value, cacheFailer, bc::write)
            val key = ProtoBuf.readKey(bc::read)
            expect(VAR_INT) { key.wireType }
            expect(1u) { key.tag }
            expect(value) {
                def.readTransportBytes(
                    ProtoBuf.getLength(key.wireType, bc::read),
                    bc::read
                )
            }
            bc.reset()
        }
    }

    @Test
    fun convertFloatValuesToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (value in floatArray) {
            bc.reserve(
                defFloat32.calculateTransportByteLengthWithKey(2, value, cacheFailer)
            )
            defFloat32.writeTransportBytesWithKey(2, value, cacheFailer, bc::write)
            val key = ProtoBuf.readKey(bc::read)
            expect(BIT_32) { key.wireType }
            expect(2u) { key.tag }
            expect(value) {
                defFloat32.readTransportBytes(
                    ProtoBuf.getLength(key.wireType, bc::read),
                    bc::read
                )
            }
            bc.reset()
        }
    }

    @Test
    fun convertValuesToStringAndBack() {
        for (int in intArray) {
            val b = def.asString(int)
            expect(int) { def.fromString(b) }
        }
    }

    @Test
    fun invalidStringValueShouldThrowException() {
        assertFailsWith<ParseException> {
            def.fromString("wrong")
        }
    }

    @Test
    fun convertDefinitionToProtoBufAndBack() {
        checkProtoBufConversion(this.def, NumberDefinition.Model)
        checkProtoBufConversion(this.defMaxDefined, NumberDefinition.Model)
    }

    @Test
    fun convertDefinitionToJSONAndBack() {
        checkJsonConversion(this.def, NumberDefinition.Model)
        checkJsonConversion(this.defMaxDefined, NumberDefinition.Model)
    }

    @Test
    fun convertDefinitionToYAMLAndBack() {
        checkYamlConversion(this.def, NumberDefinition.Model)
        expect(
            """
            required: false
            final: true
            unique: true
            type: SInt32
            minValue: 3254765
            maxValue: 92763478
            default: 4444444
            reversedStorage: false

            """.trimIndent()
        ) {
            checkYamlConversion(this.defMaxDefined, NumberDefinition.Model)
        }
    }

    @Test
    fun writeUInt64InYamlWithoutQuotes() {
        val defUInt64 = NumberDefinition(
            type = UInt64,
            default = 42uL
        )

        val yaml = checkYamlConversion(defUInt64, NumberDefinition.Model)
        assertTrue(yaml.contains("default: 42"))
        assertFalse(yaml.contains("default: '42'"))
    }

    @Test
    fun convertNativeType() {
        expect(356725u) { def.fromNativeType(356725.000) }
        expect(38762873u) { def.fromNativeType(38762873) }

        assertFailsWith<ParseException> {
            def.fromNativeType(-1)
        }

        assertFailsWith<ParseException> {
            def.fromNativeType(-1L)
        }

        assertFailsWith<ParseException> {
            def.fromNativeType(UInt.MAX_VALUE.toLong() + 1L)
        }

        assertFailsWith<ParseException> {
            def.fromNativeType(Long.MAX_VALUE.toDouble())
        }

        assertFailsWith<ParseException> {
            def.fromNativeType(356.9)
        }

        assertFailsWith<ParseException> {
            def.fromNativeType(Double.MAX_VALUE)
        }
    }

    @Test
    fun isCompatible() {
        assertTrue {
            NumberDefinition(type = UInt32, maxValue = 1u).compatibleWith(NumberDefinition(type = UInt32, maxValue = 0u))
        }

        assertFalse {
            NumberDefinition(type = UInt32, reversedStorage = false).compatibleWith(NumberDefinition(type = UInt32, reversedStorage = true))
        }

        assertFalse {
            NumberDefinition(type = UInt32, maxValue = 1u).compatibleWith(NumberDefinition(type = Float32, maxValue = 1.5f))
        }
    }
}
