package maryk.core.records

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.validate
import maryk.core.properties.definitions.*
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.Key
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.*
import maryk.core.protobuf.WriteCache
import maryk.test.ByteCollector
import maryk.test.models.Option
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestValueObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class RecordTypesTest {
    @Test
    fun rejectAmbiguousOrUnstorableOptionsAtDeclaration() {
        assertFailsWith<IllegalArgumentException> { indexedOptions("State", mapOf(1u to "A", 2u to "A")) }
        assertFailsWith<IllegalArgumentException> { indexedOptions("State", mapOf(65536u to "TooLarge")) }
        assertFailsWith<IllegalArgumentException> {
            variantType("Event", listOf(
                VariantDefinition(1u, "Text", StringDefinition()),
                VariantDefinition(1u, "Flag", BooleanDefinition())
            ))
        }
    }

    @Test
    fun allTransportablePropertyKindsKeepTheirDefinitionAndRoundTrip() {
        val covered = mutableSetOf<PropertyDefinitionType>()
        fun <T : Any> roundTrip(definition: IsTransportablePropertyDefinitionType<T>, value: T) {
            covered += definition.propertyDefinitionType
            val field = Field.Native<RecordTypesTest, T>(3u, "sample", definition)
            val model = FieldLayout("Example", field)
            assertSame<Any?>(definition, model[3u]?.definition)
            val record = model.record { this[field] = value }
            model.validate(record)
            val bytes = ByteCollector()
            val cache = WriteCache()
            bytes.reserve(model.Serializer.calculateProtoBufLength(record, cache))
            model.Serializer.writeProtoBuf(record, cache, bytes::write)
            val restored = model.checked(model.Serializer.readProtoBuf(bytes.size, bytes::read))
            assertEquals(value, restored[field], definition.propertyDefinitionType.name)
        }
        val time = LocalDateTime(2026, 12, 25, 8, 30)
        roundTrip(BooleanDefinition(), true)
        roundTrip(DateDefinition(), LocalDate(2026, 12, 25))
        roundTrip(DateTimeDefinition(), time)
        roundTrip(TimeDefinition(), LocalTime(8, 30))
        roundTrip(EmbeddedValuesDefinition(dataModel = { SimpleMarykModel }), SimpleMarykModel.create { value with "happy" })
        roundTrip(EnumDefinition(enum = Option), Option.V2)
        roundTrip(FixedBytesDefinition(byteSize = 2), Bytes(byteArrayOf(1, 2)))
        roundTrip(FlexBytesDefinition(), Bytes(byteArrayOf(3, 4, 5)))
        roundTrip(GeoPointDefinition(), GeoPoint(52.1, 4.2))
        roundTrip(IncrementingMapDefinition(keyNumberDescriptor = UInt32, valueDefinition = StringDefinition()), mapOf(1u to "a"))
        roundTrip(ListDefinition(valueDefinition = StringDefinition()), listOf("a", "b"))
        roundTrip(MapDefinition(keyDefinition = StringDefinition(), valueDefinition = NumberDefinition(type = SInt32)), mapOf("a" to -1))
        val variant = variantType("ExampleChoice", listOf(VariantDefinition(3u, "Count", NumberDefinition(type = UInt16))))
        roundTrip(variant, requireNotNull(variant.typeEnum.resolve(3u))(12.toUShort()))
        roundTrip(NumberDefinition(type = SInt8), (-1).toByte())
        roundTrip(NumberDefinition(type = SInt16), (-1).toShort())
        roundTrip(NumberDefinition(type = SInt32), -1)
        roundTrip(NumberDefinition(type = SInt64), Long.MIN_VALUE)
        roundTrip(NumberDefinition(type = UInt8), 1.toUByte())
        roundTrip(NumberDefinition(type = UInt16), 1.toUShort())
        roundTrip(NumberDefinition(type = UInt32), 1u)
        roundTrip(NumberDefinition(type = UInt64), ULong.MAX_VALUE)
        roundTrip(NumberDefinition(type = Float32), 1.5f)
        roundTrip(NumberDefinition(type = Float64), 1.5)
        roundTrip(ReferenceDefinition(dataModel = { SimpleMarykModel }), Key(ByteArray(16)))
        roundTrip(SetDefinition(valueDefinition = StringDefinition()), setOf("a", "b"))
        roundTrip(StringDefinition(), "example")
        roundTrip(ValueObjectDefinition(dataModel = TestValueObject), TestValueObject(4, time, true))
        roundTrip(DecimalDefinition(scale = 2u), Decimal.parse("123.45"))
        assertEquals(PropertyDefinitionType.entries.toSet(), covered)
    }

    @Test
    fun nativeConstraintsAlsoApplyToTheRecordBuilder() {
        val field = Field.Native<RecordTypesTest, String>(1u, "label", StringDefinition(maxSize = 2u))
        val model = FieldLayout("Label", field)
        assertFailsWith<InvalidRecord> { model.record { this[field] = "long" } }
    }
}
