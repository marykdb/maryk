package maryk

import maryk.core.models.ObjectDataModel
import maryk.core.properties.types.numeric.SInt32
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import maryk.core.properties.definitions.BooleanDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.types.numeric.UInt16
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.UInt8
import kotlin.test.*
import maryk.contract.Dataset
import maryk.contract.generateClient
import maryk.refs.View
import maryk.sync.DeviceCodec

@Serializable
private data class ScalarEntry(
    val key: String,
    val count: UInt,
    val status: UByte,
    val active: Boolean = false,
    val audit: String? = null,
    val optional: String? = null
) {
    object Storage : ObjectDataModel<ScalarEntry, Storage>(mappedLayout("ScalarEntry", reservedIndices = listOf(2u), reservedNames = listOf("removed"))) {
        val key by string(index = 1u, getter = ScalarEntry::key)
        val count by number(index = 3u, type = UInt32, getter = ScalarEntry::count)
        val status by number(index = 4u, type = UInt8, getter = ScalarEntry::status)
        val active by boolean(index = 5u, getter = ScalarEntry::active)
        val optional by string(index = 6u, getter = ScalarEntry::optional)
        init {
            parent(ScalarEntry::audit)
        }
    }
}

@Serializable
private data class Reused(val field: Int) {
    object Storage : ObjectDataModel<Reused, Storage>(mappedLayout("Reused", reservedIndices = listOf(1u))) {
        val field by number(index = 1u, type = SInt32, getter = Reused::field)
    }
}

@Serializable
private data class MissingParentDefault(val user: String) {
    object Storage : ObjectDataModel<MissingParentDefault, Storage>(mappedLayout("MissingParentDefault")) {
        init {
            parent(MissingParentDefault::user)
        }
    }
}

class BoundScalarTest {
    @Test
    fun propertiesKeepNativeStorageAndWireTypes() {
        val mapping = ScalarEntry.Storage.mapping(
            storageType<String, UShort>(NumberDefinition(type = UInt16), { it.toUShort() }, { it.toString() }).on(ScalarEntry::key),
            storageType(NumberDefinition(type = UInt32)).on(ScalarEntry::count),
            storageType(NumberDefinition(type = UInt8)).on(ScalarEntry::status),
            storageType(BooleanDefinition(default = false, final = true)).on(ScalarEntry::active),
            storageType<String, UShort>(NumberDefinition(type = UInt16, required = false),
                { it.toUShort() }, { it.toString() }).on(ScalarEntry::optional)
        )
        val entry = ScalarEntry("65535", UInt.MAX_VALUE, UByte.MAX_VALUE, true, "actor", "42")
        val encoded = mapping.encode(entry)
        assertEquals(65535.toUShort(), encoded.original(1u))
        assertEquals(42.toUShort(), encoded.original(6u))
        assertEquals(listOf(2u), mapping.model.Meta.reservedIndices)
        assertEquals(listOf("removed"), mapping.model.Meta.reservedNames)
        assertNull(mapping.model.field("audit"))
        assertEquals(entry.copy(audit = null), mapping.decode(encoded))
        assertEquals(entry.copy(audit = null, active = false), mapping.decode(encoded.copyWithValue(5u, Unit)))
        assertEquals(entry, Json.decodeFromString<ScalarEntry>(Json.encodeToString(entry)))
        val device = DeviceCodec(ScalarEntry.Storage)
        assertEquals(entry.copy(audit = null), device.unpack(device.packValue(entry)))
        val dataset = Dataset(ScalarEntry.Storage, 1u, "entries", ScalarEntry.Storage,
            View { it }, { emptyList() }, { _, _ -> emptyList() }, { mapping }, { mapping })
        val client = generateClient(listOf(dataset))
        assertTrue("audit" in client)
        assertTrue("key" in client)
    }

    @Test
    fun reservedFieldsAndMissingParentDefaultsAreRejected() {
        assertFailsWith<IllegalArgumentException> { Reused.Storage.mapping() }
        assertFailsWith<IllegalArgumentException> { DeviceCodec(Reused.Storage) }
        assertFailsWith<IllegalArgumentException> { DeviceCodec(MissingParentDefault.Storage) }
        assertFailsWith<IllegalArgumentException> { MissingParentDefault.Storage.mapping() }
    }
}
