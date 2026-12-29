package maryk

import maryk.core.models.ObjectDataModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.FixedBytesDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.UInt16
import maryk.core.properties.types.numeric.UInt32

@Serializable
private enum class StoredState(override val index: UInt) : IndexedEnumComparable<StoredState> {
    @SerialName("active") Active(7u), Closed(3u);

    override val alternativeNames: Set<String>? = null
    companion object : IndexedEnumDefinition<StoredState>(StoredState::class, { entries })
}

@Serializable
private data class ExternalKey(val code: String)

@Serializable
private data class BoundEntry(
    val key: ExternalKey,
    val state: StoredState? = StoredState.Active
) {
    object Storage : ObjectDataModel<BoundEntry, Storage>(mappedLayout("StoredEntry")) {
        val key by embed(index = 2u, getter = BoundEntry::key)
        val state by embed(index = 9u, getter = BoundEntry::state)
    }
}

@Serializable
private data class BoundContainer(val entry: BoundEntry) {
    object Storage : ObjectDataModel<BoundContainer, Storage>(mappedLayout("BoundContainer")) {
        init { include(BoundEntry.Storage) }
        val entry by embed(index = 1u, getter = BoundContainer::entry)
    }
}

@Serializable
private data class UnsignedRecord(val key: UInt) {
    object Storage : ObjectDataModel<UnsignedRecord, Storage>(mappedLayout("UnsignedRecord")) {
        val key by number(index = 1u, type = UInt32, getter = UnsignedRecord::key)
    }
}

@Serializable
private data class FixedEntry(
    val state: StoredState? = null,
    val active: Boolean,
    val date: LocalDate,
    val time: LocalDateTime,
    val source: String
) {
    object Storage : ObjectDataModel<FixedEntry, Storage>(mappedLayout("FixedEntry")) {
        val state by embed(index = 1u, getter = FixedEntry::state)
        val active by boolean(index = 2u, getter = FixedEntry::active)
        val date by date(index = 3u, getter = FixedEntry::date)
        val time by embed(index = 4u, getter = FixedEntry::time)
        val source by string(index = 5u, getter = FixedEntry::source)
    }
}

class StorageTypeTest {
    private val key = storageType<ExternalKey, String>(StringDefinition(), ExternalKey::code, ::ExternalKey)
    private val state = storageType(EnumDefinition(enum = StoredState, required = false))

    @Test
    fun storageBindingsKeepTheWireContractAndTheStoredTypes() {
        val mapping = BoundEntry.Storage.mapping(key, state)
        val nested = BoundContainer.Storage.mapping(key, state)
        assertEquals("StoredEntry", mapping.model.Meta.name)
        for (status in listOf(StoredState.Active, StoredState.Closed, null)) {
            val value = BoundEntry(ExternalKey("ABC"), status)
            val record = mapping.encode(value)
            assertEquals("ABC", record.original(2u))
            assertSame(status, record.original(9u))
            assertEquals(value, mapping.decode(record))
            assertEquals(value, mapping.unpack(mapping.packValue(value)))
            val container = BoundContainer(value)
            assertEquals(container, nested.decode(nested.encode(container)))
        }
        assertEquals("\"active\"", Json.encodeToString(StoredState.Active))
    }

    @Test
    fun selectorsCheckBoundTypesAndEmbeddedStorageIdentity() {
        val entry = BoundEntry.Storage.mapping(key, state)
        val native = storageType<BoundEntry, Values<BoundEntry>>(
            EmbeddedValuesDefinition(dataModel = { entry.model }, final = true),
            entry::encode, entry::decode
        )
        val container = BoundContainer.Storage.mapping(native)
        val selected = container.model.embeddedField(BoundContainer::entry, entry)
        assertSame(entry.model, selected.definition.dataModel)
        assertEquals(true, selected.definition.final)
        assertFailsWith<IllegalArgumentException> {
            container.model.embeddedField(BoundContainer::entry, BoundEntry.Storage.mapping("Another", key, state))
        }
        val exact = UnsignedRecord.Storage.mapping(storageType(NumberDefinition(type = UInt32)).on(UnsignedRecord::key))
        assertSame(UInt32, exact.model.numberProperty(UnsignedRecord::key, UInt32).definition.type)
        val narrow = UnsignedRecord.Storage.mapping(
            storageType<UInt, UShort>(NumberDefinition(type = UInt16), UInt::toUShort, UShort::toUInt)
                .on(UnsignedRecord::key)
        )
        assertFailsWith<IllegalArgumentException> { narrow.model.numberProperty(UnsignedRecord::key, UInt32) }
    }

    @Test
    fun selectorsKeepTheDeclaredNativeDefinition() {
        fun source() = storageType<String, Bytes>(
            FixedBytesDefinition(byteSize = 1),
            { Bytes(byteArrayOf(it.toByte())) },
            { it.bytes.single().toString() }
        )
        val bytes = source()
        val model = FixedEntry.Storage.mapping(state, bytes.on(FixedEntry::source)).model
        assertSame(StoredState, model.enumProperty(FixedEntry::state, StoredState).definition.enum)
        assertEquals(2u, model.booleanProperty(FixedEntry::active).index)
        assertEquals(3u, model.dateProperty(FixedEntry::date).index)
        assertEquals(4u, model.dateTimeProperty(FixedEntry::time).index)
        assertEquals(5u, model.fixedBytesProperty(FixedEntry::source, bytes).index)
        assertFailsWith<IllegalArgumentException> { model.fixedBytesProperty(FixedEntry::source, source()) }
        val time = storageType<String, LocalDateTime>(
            DateTimeDefinition(), { LocalDateTime.parse(it) }, { it.toString() }
        )
        val alternate = FixedEntry.Storage.mapping(state, time.on(FixedEntry::source)).model
        assertEquals(5u, alternate.dateTimeProperty(FixedEntry::source, time).index)
        assertFailsWith<IllegalArgumentException> { alternate.fixedBytesProperty(FixedEntry::source, bytes) }
    }

    @Test
    fun invalidStorageConfigurationFailsWhenBuildingTheModel() {
        assertFailsWith<IllegalArgumentException> { BoundEntry.Storage.mapping(key, key) }
        val unused = storageType(StringDefinition())
        assertFailsWith<IllegalArgumentException> { BoundEntry.Storage.mapping(key, unused) }
        val requiredState = storageType(EnumDefinition(enum = StoredState))
        assertFailsWith<IllegalArgumentException> { BoundEntry.Storage.mapping(key, requiredState) }
        assertFailsWith<IllegalArgumentException> { BoundEntry.Storage.mapping() }
    }
}
