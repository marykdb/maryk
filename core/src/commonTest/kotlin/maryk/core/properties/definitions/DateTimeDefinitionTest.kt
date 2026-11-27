package maryk.core.properties.definitions

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone.Companion.UTC
import kotlinx.datetime.toInstant
import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.extensions.bytes.MAX_SEVEN_VALUE
import maryk.core.extensions.bytes.MIN_SEVEN_VALUE
import maryk.core.extensions.bytes.writeBytes
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.properties.WriteCacheFailer
import maryk.core.properties.types.DateUnit
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.roundToDateUnit
import maryk.lib.exceptions.ParseException
import maryk.lib.extensions.compare.compareTo
import maryk.test.ByteCollector
import maryk.yaml.YamlReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.expect
import kotlin.time.Clock

internal class DateTimeDefinitionTest {
    private val dateTimesMillisToTest = arrayOf(
        DateTimeDefinition.nowUTC().roundToDateUnit(DateUnit.Millis),
        DateTimeDefinition.MAX_IN_SECONDS,
        DateTimeDefinition.MAX_IN_MILLIS,
        DateTimeDefinition.MIN
    )

    private val dateTimesNanosToTest = arrayOf(
        DateTimeDefinition.nowUTC(),
        DateTimeDefinition.MAX_IN_NANOS,
        DateTimeDefinition.MAX_IN_MILLIS,
        DateTimeDefinition.MAX_IN_SECONDS,
        DateTimeDefinition.MIN
    )

    private val dateTimesSecondsToTest = arrayOf(
        DateTimeDefinition.nowUTC().roundToDateUnit(DateUnit.Seconds),
        DateTimeDefinition.MAX_IN_SECONDS,
        DateTimeDefinition.MIN
    )

    private val def = DateTimeDefinition()

    private val defMilli = DateTimeDefinition(
        precision = TimePrecision.MILLIS
    )

    private val defNano = DateTimeDefinition(
        precision = TimePrecision.NANOS
    )

    private val defMaxDefined = DateTimeDefinition(
        required = false,
        final = true,
        unique = true,
        precision = TimePrecision.MILLIS,
        minValue = DateTimeDefinition.MIN,
        maxValue = DateTimeDefinition.MAX_IN_MILLIS,
        default = LocalDateTime(1971, 1, 12, 13, 34, 22)
    )

    @Test
    fun rejectsBoundsOutsideDeclaredPrecision() {
        assertFailsWith<IllegalArgumentException> { DateTimeDefinition(minValue = LocalDateTime(2026, 1, 2, 12, 13, 14, 500_000_000)) }
        assertFailsWith<IllegalArgumentException> { DateTimeDefinition(maxValue = LocalDateTime(2026, 1, 2, 12, 13, 14, 500_000_000)) }
        val bound = "2026-01-02T12:13:14.123456789"
        assertFailsWith<IllegalArgumentException> {
            DateTimeDefinition.Model.Serializer.readJson("""{"minValue":"$bound","precision":"SECONDS"}""").toDataObject()
        }
        val yaml = "precision: MILLIS\nmaxValue: '$bound'\n"
        var offset = 0
        assertFailsWith<IllegalArgumentException> {
            DateTimeDefinition.Model.Serializer.readJson(YamlReader { yaml.getOrNull(offset++) }).toDataObject()
        }
        val canonical = LocalDateTime(2026, 1, 2, 12, 13, 14)
        DateTimeDefinition(minValue = canonical, maxValue = canonical).validateWithRef(null, LocalDateTime(2026, 1, 2, 12, 13, 14, 500_000_000)) { null }
    }

    @Test
    fun readsBoundsWithDefaultOrReorderedPrecision() {
        val cases = listOf(
            "" to LocalDateTime(2026, 1, 2, 12, 13, 14),
            "SECONDS" to LocalDateTime(2026, 1, 2, 12, 13, 14),
            "MILLIS" to LocalDateTime(2026, 1, 2, 12, 13, 14, 123_000_000),
            "NANOS" to LocalDateTime(2026, 1, 2, 12, 13, 14, 123_456_789),
        )
        for ((precision, expected) in cases) {
            for (precisionFirst in listOf(true, false)) {
                val bounds = listOf("minValue", "maxValue", "default").map { it to expected.toString() }
                val precisionField = if (precision.isEmpty()) emptyList() else listOf("precision" to precision)
                val fields = if (precisionFirst) precisionField + bounds else bounds + precisionField
                val json = fields.joinToString(",", "{", "}") { (key, value) -> "\"$key\":\"$value\"" }
                val yaml = fields.joinToString("\n", postfix = "\n") { (key, value) -> "$key: '$value'" }
                var offset = 0
                val definitions = listOf(
                    DateTimeDefinition.Model.Serializer.readJson(json).toDataObject(),
                    DateTimeDefinition.Model.Serializer.readJson(YamlReader { yaml.getOrNull(offset++) }).toDataObject(),
                )
                for (definition in definitions) {
                    expect(expected) { definition.minValue }
                    expect(expected) { definition.maxValue }
                    expect(expected) { definition.default }
                    expect(if (precision.isEmpty()) TimePrecision.SECONDS else TimePrecision.values().first { it.name == precision }) { definition.precision }
                }
            }
        }
    }

    @Test
    fun createNowDateTime() {
        val now = DateTimeDefinition.nowUTC().toInstant(UTC).toEpochMilliseconds()
        val expected = Clock.System.now().toEpochMilliseconds()

        assertTrue("$now is diverging too much from $expected time") {
            expected - now in -100..100
        }
    }

    @Test
    fun convertValuesWithMillisecondsPrecisionToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (dateTime in dateTimesMillisToTest) {
            bc.reserve(
                defMilli.calculateStorageByteLength(dateTime)
            )
            defMilli.writeStorageBytes(dateTime, bc::write)
            expect(dateTime) {
                defMilli.readStorageBytes(bc.size, bc::read)
            }
            bc.reset()
        }
    }

    @Test
    fun convertValuesWithSecondsPrecisionToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (dateTime in dateTimesSecondsToTest) {
            bc.reserve(
                def.calculateStorageByteLength(dateTime)
            )
            def.writeStorageBytes(dateTime, bc::write)
            expect(dateTime) {
                def.readStorageBytes(bc.size, bc::read)
            }
            bc.reset()
        }
    }

    @Test
    fun convertValuesWithNanosPrecisionToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (dateTime in dateTimesNanosToTest) {
            bc.reserve(
                defNano.calculateStorageByteLength(dateTime)
            )
            defNano.writeStorageBytes(dateTime, bc::write)
            expect(dateTime) {
                defNano.readStorageBytes(bc.size, bc::read)
            }
            bc.reset()
        }
    }

    @Test
    fun currentStorageOrdersFractionsAcrossTheEpoch() {
        val cases = listOf(
            LocalDateTime(1969, 12, 31, 23, 59, 58, 999_999_999),
            LocalDateTime(1969, 12, 31, 23, 59, 59, 999_000_000),
            LocalDateTime(1969, 12, 31, 23, 59, 59, 999_999_999),
            LocalDateTime(1970, 1, 1, 0, 0),
            LocalDateTime(1970, 1, 1, 0, 0, 0, 1_000_000),
            LocalDateTime(1970, 1, 1, 0, 0, 1),
        )
        for ((definition, unit) in listOf(def to DateUnit.Seconds, defMilli to DateUnit.Millis, defNano to DateUnit.Nanos)) {
            val encoded = cases.map { time ->
                var offset = 0
                val bytes = ByteArray(definition.byteSize)
                definition.writeStorageBytes(time) { bytes[offset++] = it }
                offset = 0
                assertEquals(time.roundToDateUnit(unit), definition.readStorageBytes(bytes.size) { bytes[offset++] })
                bytes
            }
            for (index in 1 until encoded.size) {
                val order = encoded[index - 1] compareTo encoded[index]
                assertEquals(cases[index - 1].roundToDateUnit(unit).compareTo(cases[index].roundToDateUnit(unit)).coerceIn(-1, 1), order.coerceIn(-1, 1))
            }
        }
    }

    @Test
    fun invalidEpochFieldsCannotBeInterpretedAsAnotherStoredTimestamp() {
        for (seconds in listOf(MIN_SEVEN_VALUE, MAX_SEVEN_VALUE)) {
            val storage = mutableListOf<Byte>()
            seconds.writeBytes(storage::add, 7)
            var offset = 0
            assertFailsWith<ParseException> { def.readStorageBytes(storage.size) { storage[offset++] } }
        }
        for (seconds in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            val transport = mutableListOf<Byte>()
            seconds.writeVarBytes(transport::add)
            var offset = 0
            assertFailsWith<ParseException> { def.readTransportBytes(-1, { transport[offset++] }, null, null) }
            val nanos = listOf<Byte>(8) + transport + listOf<Byte>(16, 0)
            offset = 0
            assertFailsWith<ParseException> { defNano.readTransportBytes(nanos.size, { nanos[offset++] }, null, null) }
        }
    }

    @Test
    fun rejectsStorageByteLengthOutsideDefinitionPrecision() {
        assertFailsWith<ParseException> {
            def.readStorageBytes(defMilli.byteSize) { 0 }
        }
        assertFailsWith<ParseException> {
            defMilli.readStorageBytes(defNano.byteSize) { 0 }
        }
    }

    @Test
    fun convertValuesWithMillisPrecisionToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (dateTime in dateTimesSecondsToTest) {
            bc.reserve(defMilli.calculateTransportByteLength(dateTime, cacheFailer))
            defMilli.writeTransportBytes(dateTime, cacheFailer, bc::write)
            expect(dateTime) {
                defMilli.readTransportBytes(bc.size, bc::read)
            }
            bc.reset()
        }
    }

    @Test
    fun convertValuesWithSecondsPrecisionToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (dateTime in dateTimesSecondsToTest) {
            bc.reserve(def.calculateTransportByteLength(dateTime, cacheFailer))
            def.writeTransportBytes(dateTime, cacheFailer, bc::write)
            expect(dateTime) { def.readTransportBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertValuesWithNanosPrecisionToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (dateTime in dateTimesNanosToTest) {
            bc.reserve(defNano.calculateTransportByteLength(dateTime, cacheFailer))
            defNano.writeTransportBytes(dateTime, cacheFailer, bc::write)
            expect(dateTime) { defNano.readTransportBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertValuesToStringAndBack() {
        for (dateTime in dateTimesNanosToTest) {
            val b = def.asString(dateTime)
            expect(def.fromString(dateTime.toString())) { def.fromString(b) }
        }
    }

    @Test
    fun normalizesValuesToDeclaredPrecision() {
        val source = LocalDateTime(2024, 5, 6, 12, 13, 14, 987_654_321)

        expect(LocalDateTime(2024, 5, 6, 12, 13, 14)) { def.fromString(source.toString()) }
        expect("2024-05-06T12:13:14") { def.asString(source) }
        expect(LocalDateTime(2024, 5, 6, 12, 13, 14, 987_000_000)) {
            defMilli.fromString(source.toString())
        }
        expect("2024-05-06T12:13:14.987") { defMilli.asString(source) }
    }

    @Test
    fun invalidStringValueShouldThrowException() {
        assertFailsWith<ParseException> {
            def.fromString("wrong")
        }
    }

    @Test
    fun convertDefinitionToProtoBufAndBack() {
        checkProtoBufConversion(this.def, DateTimeDefinition.Model)
        checkProtoBufConversion(this.defMaxDefined, DateTimeDefinition.Model)
    }

    @Test
    fun convertDefinitionToJSONAndBack() {
        checkJsonConversion(this.def, DateTimeDefinition.Model)
        checkJsonConversion(this.defMaxDefined, DateTimeDefinition.Model)
    }

    @Test
    fun convertDefinitionToYAMLAndBack() {
        checkYamlConversion(this.def, DateTimeDefinition.Model)

        expect(
            """
            required: false
            final: true
            unique: true
            precision: MILLIS
            minValue: -999999-01-01T00:00
            maxValue: +999999-12-31T23:59:59.999
            default: 1971-01-12T13:34:22

            """.trimIndent()
        ) {
            checkYamlConversion(this.defMaxDefined, DateTimeDefinition.Model)
        }
    }
}
