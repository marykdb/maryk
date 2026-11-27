package maryk.core.properties.definitions

import kotlinx.datetime.LocalTime
import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.extensions.bytes.writeVarBytes
import maryk.core.properties.WriteCacheFailer
import maryk.core.properties.types.TimePrecision
import maryk.lib.exceptions.ParseException
import maryk.test.ByteCollector
import maryk.yaml.YamlReader
import maryk.json.JsonReader
import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.expect
import kotlin.time.Clock

internal class TimeDefinitionTest {
    private val timesToTestNanos = arrayOf(
        LocalTime(12, 3, 5, 50_500_505),
        TimeDefinition.nowUTC(),
        TimeDefinition.MAX_IN_SECONDS,
        TimeDefinition.MAX_IN_MILLIS,
        TimeDefinition.MAX_IN_NANOS,
        TimeDefinition.MIN,
    )

    private val timesToTestMillis = arrayOf(
        LocalTime(12, 3, 5, 50_000_000),
        LocalTime.fromMillisecondOfDay(TimeDefinition.nowUTC().toMillisecondOfDay()),
        TimeDefinition.MAX_IN_SECONDS,
        TimeDefinition.MAX_IN_MILLIS,
        TimeDefinition.MIN
    )

    private val timesToTestSeconds = arrayOf(TimeDefinition.MAX_IN_SECONDS, TimeDefinition.MIN, LocalTime(13, 55, 44))

    private val def = TimeDefinition()

    private val defNano = TimeDefinition(
        precision = TimePrecision.NANOS
    )

    private val defMilli = TimeDefinition(
        precision = TimePrecision.MILLIS
    )

    private val defMaxDefined = TimeDefinition(
        required = false,
        final = true,
        unique = true,
        minValue = TimeDefinition.MIN,
        maxValue = TimeDefinition.MAX_IN_MILLIS,
        precision = TimePrecision.MILLIS,
        default = LocalTime(12, 13, 14)
    )

    @Test
    fun rejectsNumericTimesOutsideTheDayWithoutNarrowing() {
        for (invalid in listOf(-1L, 86400L, 4294967296L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertNull(def.fromNativeType(invalid))
            val reader = JsonReader(invalid.toString())
            reader.nextToken()
            assertFailsWith<ParseException> { def.readJson(reader) }
        }
        assertNull(def.fromNativeType(-1))
        assertNull(def.fromNativeType(86400))
        expect(LocalTime(0, 0)) { def.fromNativeType(0L) }
        expect(LocalTime(23, 59, 59)) { def.fromNativeType(86399L) }
    }

    @Test
    fun rejectsBoundsOutsideDeclaredPrecision() {
        assertFailsWith<IllegalArgumentException> { TimeDefinition(minValue = LocalTime(12, 13, 14, 500_000_000)) }
        assertFailsWith<IllegalArgumentException> { TimeDefinition(maxValue = LocalTime(12, 13, 14, 500_000_000)) }
        val bound = "12:13:14.123456789"
        assertFailsWith<IllegalArgumentException> {
            TimeDefinition.Model.Serializer.readJson("""{"minValue":"$bound","precision":"SECONDS"}""").toDataObject()
        }
        val yaml = "precision: MILLIS\nmaxValue: '$bound'\n"
        var offset = 0
        assertFailsWith<IllegalArgumentException> {
            TimeDefinition.Model.Serializer.readJson(YamlReader { yaml.getOrNull(offset++) }).toDataObject()
        }
        val canonical = LocalTime(12, 13, 14)
        TimeDefinition(minValue = canonical, maxValue = canonical).validateWithRef(null, LocalTime(12, 13, 14, 500_000_000)) { null }
    }

    @Test
    fun readsBoundsWithDefaultOrReorderedPrecision() {
        val cases = listOf(
            "" to LocalTime(12, 13, 14),
            "SECONDS" to LocalTime(12, 13, 14),
            "MILLIS" to LocalTime(12, 13, 14, 123_000_000),
            "NANOS" to LocalTime(12, 13, 14, 123_456_789),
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
                    TimeDefinition.Model.Serializer.readJson(json).toDataObject(),
                    TimeDefinition.Model.Serializer.readJson(YamlReader { yaml.getOrNull(offset++) }).toDataObject(),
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
    fun createNowTime() {
        val expected = Clock.System.now().toEpochMilliseconds() % (24 * 60 * 60 * 1000) / 1000
        val now = TimeDefinition.nowUTC().toSecondOfDay()

        assertTrue("$now is diverging too much from $expected time") {
            expected - now in -1..1
        }
    }

    @Test
    fun convertNanosecondPrecisionValuesToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (time in timesToTestNanos) {
            bc.reserve(
                defNano.calculateStorageByteLength(time)
            )
            defNano.writeStorageBytes(time, bc::write)
            expect(time) { defNano.readStorageBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertMillisecondPrecisionValuesToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (time in arrayOf(TimeDefinition.MAX_IN_MILLIS, TimeDefinition.MIN)) {
            bc.reserve(
                defMilli.calculateStorageByteLength(time)
            )
            defMilli.writeStorageBytes(time, bc::write)
            expect(time) { defMilli.readStorageBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertSecondsPrecisionValuesToStorageBytesAndBack() {
        val bc = ByteCollector()
        for (time in timesToTestSeconds) {
            bc.reserve(
                def.calculateStorageByteLength(time)
            )
            def.writeStorageBytes(time, bc::write)
            expect(time) { def.readStorageBytes(bc.size, bc::read) }
            bc.reset()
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
    fun timeCodecRejectsWordsOutsideOneDay() {
        val cases = listOf(def to 86_400L, defMilli to 86_400_000L, defNano to 86_400_000_000_000L)
        for ((definition, endOfDay) in cases) {
            for (invalid in listOf(endOfDay, endOfDay + 1, 1L shl (definition.byteSize * 8 - 1))) {
                val storage = ByteCollector()
                storage.reserve(definition.byteSize)
                for (byteIndex in definition.byteSize - 1 downTo 0) {
                    storage.write((invalid ushr (8 * byteIndex)).toByte())
                }
                assertFailsWith<ParseException>("$invalid at ${definition.precision} in storage") {
                    definition.readStorageBytes(storage.size, storage::read)
                }
                val transport = buildList { invalid.writeVarBytes(::add) }
                var offset = 0
                assertFailsWith<ParseException>("$invalid at ${definition.precision} in transport") {
                    definition.readTransportBytes(transport.size, { transport[offset++] })
                }
            }
            val transport = buildList { (endOfDay - 1).writeVarBytes(::add) }
            var offset = 0
            val decoded = definition.readTransportBytes(transport.size, { transport[offset++] })
            val nanosPerUnit = 86_400_000_000_000L / endOfDay
            assertEquals(86_400_000_000_000L - nanosPerUnit, decoded.toNanosecondOfDay())
        }
    }

    @Test
    fun convertSecondsPrecisionValuesToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (time in timesToTestSeconds) {
            bc.reserve(def.calculateTransportByteLength(time, cacheFailer))
            def.writeTransportBytes(time, cacheFailer, bc::write)
            expect(time) { def.readTransportBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertMillisPrecisionValuesToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (time in timesToTestMillis) {
            bc.reserve(defMilli.calculateTransportByteLength(time, cacheFailer))
            defMilli.writeTransportBytes(time, cacheFailer, bc::write)
            expect(time) { defMilli.readTransportBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertNanosPrecisionValuesToTransportBytesAndBack() {
        val bc = ByteCollector()
        val cacheFailer = WriteCacheFailer()

        for (time in timesToTestNanos) {
            bc.reserve(defNano.calculateTransportByteLength(time, cacheFailer))
            defNano.writeTransportBytes(time, cacheFailer, bc::write)
            expect(time) { defNano.readTransportBytes(bc.size, bc::read) }
            bc.reset()
        }
    }

    @Test
    fun convertValuesToStringAndBack() {
        for (time in timesToTestMillis) {
            val b = def.asString(time)
            expect(def.fromString(time.toString())) { def.fromString(b) }
        }
    }

    @Test
    fun normalizesValuesToDeclaredPrecision() {
        val source = LocalTime(12, 13, 14, 987_654_321)

        expect(LocalTime(12, 13, 14)) { def.fromString(source.toString()) }
        expect("12:13:14") { def.asString(source) }
        expect(LocalTime(12, 13, 14, 987_000_000)) { defMilli.fromString(source.toString()) }
        expect("12:13:14.987") { defMilli.asString(source) }
    }

    @Test
    fun invalidStringValueShouldThrowException() {
        assertFailsWith<ParseException> {
            def.fromString("wrong")
        }
    }

    @Test
    fun convertDefinitionToProtoBufAndBack() {
        checkProtoBufConversion(this.def, TimeDefinition.Model)
        checkProtoBufConversion(this.defMaxDefined, TimeDefinition.Model)
    }

    @Test
    fun convertDefinitionToJSONAndBack() {
        checkJsonConversion(this.def, TimeDefinition.Model)
        checkJsonConversion(this.defMaxDefined, TimeDefinition.Model)
    }

    @Test
    fun convertDefinitionToYAMLAndBack() {
        checkYamlConversion(this.def, TimeDefinition.Model)

        expect(
            """
            required: false
            final: true
            unique: true
            precision: MILLIS
            minValue: '00:00'
            maxValue: '23:59:59.999'
            default: '12:13:14'

            """.trimIndent()
        ) {
            checkYamlConversion(this.defMaxDefined, TimeDefinition.Model)
        }
    }

    @Test
    fun readNativeTimesToTime() {
        expect(LocalTime(3, 25, 45)) { this.def.fromNativeType(12345L) }
        expect(LocalTime(3, 25, 46)) { this.def.fromNativeType(12346) }
    }
}
