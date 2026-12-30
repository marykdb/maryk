package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.serialization.Serializable
import maryk.contract.wire
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.types.numeric.*
import maryk.sync.DeviceCodec
import kotlin.test.*

@Serializable
private data class Numbers(
    val a: Byte,
    val b: Short,
    val c: Int,
    @Serializable(with = MarykLong::class) val d: Long,
    val e: UByte,
    val f: UShort,
    val g: UInt,
    @Serializable(with = MarykULong::class) val h: ULong,
    val i: Float,
    val j: Double,
    val optional: UInt?
) {
    object Storage : ObjectDataModel<Numbers, Storage>(mappedLayout("Numbers")) {
        val a by number(index = 1u, type = SInt8, getter = Numbers::a)
        val b by number(index = 2u, type = SInt16, getter = Numbers::b)
        val c by number(index = 3u, type = SInt32, getter = Numbers::c)
        val d by number(index = 4u, type = SInt64, getter = Numbers::d)
        val e by number(index = 5u, type = UInt8, getter = Numbers::e)
        val f by number(index = 6u, type = UInt16, getter = Numbers::f)
        val g by number(index = 7u, type = UInt32, getter = Numbers::g)
        val h by number(index = 8u, type = UInt64, getter = Numbers::h)
        val i by number(index = 9u, type = Float32, getter = Numbers::i)
        val j by number(index = 10u, type = Float64, getter = Numbers::j)
        val optional by number(index = 11u, type = UInt32, getter = Numbers::optional)
    }
}

@Serializable
private data class House(val number: UInt? = null) {
    object Storage : ObjectDataModel<House, Storage>(mappedLayout("House")) {
        val number by property(index = 1u, getter = House::number, minValue = 0.0, maxValue = 99999.0)
    }
}

@Serializable
private data class NegativeBound(val number: UInt) {
    object Storage : ObjectDataModel<NegativeBound, Storage>(mappedLayout("NegativeBound")) {
        val number by property(index = 1u, getter = NegativeBound::number, minValue = -1.0, maxValue = 3.0)
    }
}

@Serializable
private data class Bounds(val amount: Double, val count: UInt?) {
    object Storage : ObjectDataModel<Bounds, Storage>(mappedLayout("Bounds")) {
        val amount by number(1u, Float64, Bounds::amount, minValue = 0.0)
        val count by number(2u, UInt32, Bounds::count, maxValue = 5u)
    }
}

class NumbersTest {
    @Test fun oneSidedBoundsAreSharedByStorageAndDevice() {
        val mapping = Bounds.Storage.mapping()
        val device = DeviceCodec(Bounds.Storage)
        assertNull((mapping.model[1u]!!.definition as NumberDefinition<*>).maxValue)
        assertNull((mapping.model[2u]!!.definition as NumberDefinition<*>).minValue)
        for (value in listOf(Bounds(0.0, 5u), Bounds(100.0, null))) {
            assertEquals(value, mapping.decode(mapping.encode(value)))
            assertEquals(value, device.unpack(device.packValue(value)))
        }
        for (value in listOf(Bounds(-1.0, null), Bounds(0.0, 6u))) {
            assertFailsWith<InvalidRecord> { mapping.encode(value) }
            assertFailsWith<InvalidRecord> { device.packValue(value) }
        }
    }

    @Test fun unsignedRangePreservesNativeLimits() {
        val mapping = House.Storage.mapping()
        val definition = mapping.model[1u]!!.definition as NumberDefinition<*>
        assertNull(definition.minValue)
        assertEquals(99999u, definition.maxValue)
        for (n in listOf(null, 0u, 99999u)) {
            assertEquals(House(n), mapping.decode(mapping.encode(House(n))))
        }
        assertFailsWith<InvalidRecord> { mapping.encode(House(100000u)) }
        assertFailsWith<InvalidRecord> { mapping.encode(House(UInt.MAX_VALUE)) }
        assertFailsWith<IllegalArgumentException> { NegativeBound.Storage.mapping() }
    }

    @Test fun widthsSurviveTransportAndDeviceStorage() {
        val mapping = Numbers.Storage.mapping()
        val device = DeviceCodec(Numbers.Storage)
        val original = Numbers(Byte.MIN_VALUE, Short.MIN_VALUE, Int.MIN_VALUE, Long.MIN_VALUE,
            UByte.MAX_VALUE, UShort.MAX_VALUE, UInt.MAX_VALUE, ULong.MAX_VALUE, 1.5f, -2.25, UInt.MAX_VALUE)
        val descriptors = mapping.model.map { (it.definition as NumberDefinition<*>).type }
        assertEquals(listOf(SInt8, SInt16, SInt32, SInt64, UInt8, UInt16, UInt32, UInt64, Float32, Float64, UInt32), descriptors)
        for (value in listOf(original, original.copy(optional = null))) {
            assertEquals(value, mapping.decode(mapping.encode(value)))
            assertEquals(value, device.unpack(mapping.packValue(value)))
            assertEquals(value, mapping.unpack(device.packValue(value)))
            val json = wire.encodeToString(value)
            assertContains(json, "\"18446744073709551615\"")
            assertContains(json, "\"-9223372036854775808\"")
        }
    }
}
