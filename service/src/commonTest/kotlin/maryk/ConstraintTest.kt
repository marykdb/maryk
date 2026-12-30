package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.serialization.Serializable
import maryk.contract.Dataset
import maryk.contract.generateOpenApi
import maryk.core.properties.definitions.NumberDefinition
import maryk.refs.View
import maryk.sync.DeviceCodec
import kotlin.test.*

@Serializable
private data class Narrow(
    val signed: Byte,
    val span: Short,
    val code: UByte,
    val limit: UShort?
) {
    object Storage : ObjectDataModel<Narrow, Storage>(mappedLayout("Narrow")) {
        val signed by property(index = 1u, getter = Narrow::signed, minValue = -9.0, maxValue = 100.0)
        val span by property(index = 2u, getter = Narrow::span, minValue = -30000.0, maxValue = 24.0)
        val code by property(index = 3u, getter = Narrow::code, minValue = 2.0, maxValue = 245.0)
        val limit by property(index = 4u, getter = Narrow::limit, minValue = 200.0, maxValue = 65000.0)
    }
}

@Serializable
private data class WideByte(val input: Byte) {
    object Storage : ObjectDataModel<WideByte, Storage>(mappedLayout("WideByte")) {
        val input by property(index = 1u, getter = WideByte::input, minValue = -129.0, maxValue = 0.0)
    }
}

@Serializable
private data class Fractional(val input: UShort) {
    object Storage : ObjectDataModel<Fractional, Storage>(mappedLayout("Fractional")) {
        val input by property(index = 1u, getter = Fractional::input, minValue = 0.5, maxValue = 1.0)
    }
}

@Serializable
private data class ReversedRange(val input: Int) {
    object Storage : ObjectDataModel<ReversedRange, Storage>(mappedLayout("ReversedRange")) {
        val input by property(index = 1u, getter = ReversedRange::input, minValue = 2.0, maxValue = 1.0)
    }
}

@Serializable
private data class Infinite(val input: Double) {
    object Storage : ObjectDataModel<Infinite, Storage>(mappedLayout("Infinite")) {
        val input by property(index = 1u, getter = Infinite::input, minValue = 0.0, maxValue = Double.POSITIVE_INFINITY)
    }
}

@Serializable
private data class ReversedSize(val input: String) {
    object Storage : ObjectDataModel<ReversedSize, Storage>(mappedLayout("ReversedSize")) {
        val input by string(index = 1u, getter = ReversedSize::input, minSize = 5, maxSize = 3)
    }
}

@Serializable
private data class BadPatternTarget(val input: Int) {
    object Storage : ObjectDataModel<BadPatternTarget, Storage>(mappedLayout("BadPatternTarget")) {
        val input by property(index = 1u, getter = BadPatternTarget::input, regEx = ".*")
    }
}

@Serializable
private data class BadSizeTarget(val input: Boolean) {
    object Storage : ObjectDataModel<BadSizeTarget, Storage>(mappedLayout("BadSizeTarget")) {
        val input by property(index = 1u, getter = BadSizeTarget::input, maxSize = 3)
    }
}

class ConstraintTest {
    private fun <T : Any> invalidSchema(model: ObjectDataModel<T, *>) {
        assertFailsWith<IllegalArgumentException> { model.mapping() }
        assertFailsWith<IllegalArgumentException> { DeviceCodec(model) }
    }

    @Test fun serverAndDeviceRejectInvalidConstraintsBeforeHandlingValues() {
        invalidSchema(WideByte.Storage)
        invalidSchema(Fractional.Storage)
        invalidSchema(ReversedRange.Storage)
        invalidSchema(Infinite.Storage)
        invalidSchema(ReversedSize.Storage)
        invalidSchema(BadPatternTarget.Storage)
        invalidSchema(BadSizeTarget.Storage)
    }

    @Test fun narrowBoundsAreCheckedBeforeAndAfterTransport() {
        val mapping = Narrow.Storage.mapping()
        val device = DeviceCodec(Narrow.Storage)
        val low = Narrow(-9, -30000, 2u, 200u)
        val high = Narrow(100, 24, 245u, 65000u)
        val definition = mapping.model[4u]!!.definition as NumberDefinition<*>
        assertEquals(200u.toUShort(), definition.minValue)
        assertEquals(65000u.toUShort(), definition.maxValue)
        for (value in listOf(low, high, high.copy(limit = null))) {
            assertEquals(value, device.unpack(mapping.packValue(value)))
            assertEquals(value, mapping.unpack(device.packValue(value)))
        }
        for (bad in listOf(low.copy(signed = -10), high.copy(signed = 101), low.copy(span = -30001),
            high.copy(span = 25), low.copy(code = 1u), high.copy(code = 246u),
            low.copy(limit = 199u), high.copy(limit = 65001u))) {
            assertFailsWith<InvalidRecord> { mapping.encode(bad) }
            assertFailsWith<InvalidRecord> { device.packValue(bad) }
        }
        assertFailsWith<InvalidRecord> { device.unpack("""{"1":0,"2":3,"3":255,"4":200}""") }
        val dataset = Dataset(Narrow.Storage, 1u, "limits", Narrow.Storage, View { it },
            { emptyList() }, { _, _ -> emptyList() })
        val api = generateOpenApi(listOf(dataset))
        for (bound in listOf("\"minimum\":-9", "\"maximum\":245", "\"minimum\":-30000", "\"maximum\":65000")) {
            assertContains(api, bound)
        }
    }
}
