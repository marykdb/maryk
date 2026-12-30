package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import maryk.contract.generateClient
import maryk.contract.dataset
import maryk.core.properties.types.TypedValue
import maryk.core.records.RecordOption
import maryk.refs.View
import maryk.sync.DeviceCodec
import kotlin.test.*

@Serializable private enum class EventState { @Variant(9u) Active, @Variant(2u) Done }
@Serializable private enum class Label { One, Two }

@Serializable
private sealed interface Event {
    @Serializable @SerialName("Detail") @Variant(8u)
    data class Detail(val note: String, val state: EventState? = null, val editor: String? = null) : Event {
        object Storage : ObjectDataModel<Detail, Storage>(mappedLayout("Detail")) {
            val note by string(index = 4u, getter = Detail::note, maxSize = 4)
            val state by embed(index = 3u, getter = Detail::state)
            init {
                parent(Detail::editor)
            }
        }
    }

    @Serializable @SerialName("Simple") @Variant(2u)
    data class Simple(val label: Label) : Event
}

@Serializable
private data class Entry(
    val event: Event?,
    val state: EventState,
    val labels: Set<String>,
    val time: LocalTime?,
    val local: LocalDateTime
) {
    object Storage : ObjectDataModel<Entry, Storage>(mappedLayout("Entry")) {
        init { include(Event.Detail.Storage) }
        val event by embed(index = 1u, getter = Entry::event)
        val state by embed(index = 2u, getter = Entry::state)
        val labels by list(index = 3u, getter = Entry::labels, maxSize = 3)
        val time by embed(index = 4u, getter = Entry::time)
        val local by embed(index = 5u, getter = Entry::local)
    }
}

@Serializable
private data class Choice(val note: String? = null) {
    object Storage : ObjectDataModel<Choice, Storage>(mappedLayout("StoredChoice", presenceIndex = 100u)) {
        val note by string(index = 1u, getter = Choice::note)
    }
}

@Serializable
private data class CollidingChoice(val note: String? = null) {
    object Storage : ObjectDataModel<CollidingChoice, Storage>(mappedLayout("CollidingChoice", presenceIndex = 1u)) {
        val note by string(index = 1u, getter = CollidingChoice::note)
    }
}

@Serializable
private data class EntryWithDefault(
    val event: Event = Event.Simple(Label.One)
) {
    object Storage : ObjectDataModel<EntryWithDefault, Storage>(mappedLayout("EntryWithDefault")) {
        init { include(Event.Detail.Storage) }
        val event by embed(index = 1u, getter = EntryWithDefault::event, useDefaultWhenMissing = true, omitDefault = true)
    }
}

class VariantTest {
    @Test fun nonNullableVariantsCanOmitAnExplicitKotlinDefault() {
        val mapping = EntryWithDefault.Storage.mapping()
        val device = DeviceCodec(EntryWithDefault.Storage)
        assertEquals("{}", mapping.packValue(EntryWithDefault()))
        for (codec in listOf(mapping, device)) {
            assertEquals(EntryWithDefault(), codec.unpack("{}"))
            val value = EntryWithDefault(Event.Detail("ok"))
            assertEquals(value, codec.unpack(codec.packValue(value)))
        }
    }

    @Test fun presenceIsStoredOnlyAndCannotCollideWithApplicationFields() {
        val mapping = Choice.Storage.mapping()
        val record = mapping.encode(Choice())
        val device = DeviceCodec(Choice.Storage)
        assertEquals(mapping.packValue(Choice()), device.packValue(Choice()))
        assertEquals(Choice(), device.unpack(record.write()))
        assertFailsWith<InvalidRecord> { mapping.decode(record.copyWithValue(100u, false)) }
        for (codec in listOf(mapping, device)) {
            assertFailsWith<InvalidRecord> { codec.unpack("""{"100":false}""") }
        }
        assertEquals(true, record.original(100u))
        assertEquals("""{"100":true}""", record.write())
        assertEquals("""{"note":null}""", record.named())
        assertEquals(Choice(), mapping.unpack(mapping.packValue(Choice())))
        assertEquals(Choice(), mapping.decode(mapping.model.readNamed("{}")))
        assertFalse(mapping.model.typeScript("Choice").contains("present"))
        assertFailsWith<InvalidRecord> { mapping.model.readNamed("""{"present":false}""") }
        assertFailsWith<InvalidRecord> { mapping.model.read("{}") }
        assertFailsWith<IllegalArgumentException> { CollidingChoice.Storage.mapping() }
    }

    private val map = Entry.Storage.mapping()
    private val device = DeviceCodec(Entry.Storage)
    private val sample = Entry(Event.Detail("text", EventState.Done), EventState.Active, setOf("x", "y"),
        LocalTime(13, 30, 2, 123456789), LocalDateTime.parse("2026-01-05T05:30:01.987654321"))

    @Test fun compoundCasesAndNumberedEnumsKeepTheirStorageTypes() {
        val fields = map.encode(sample)
        assertEquals(8u, assertIs<TypedValue<*, *>>(fields.original(1u)).type.index)
        assertEquals(9u, assertIs<RecordOption>(fields.original(2u)).index)
        assertEquals(sample.labels, fields.original(3u))
        for (item in listOf(sample, sample.copy(event = null, time = null, labels = emptySet()),
            sample.copy(event = Event.Simple(Label.Two)), sample.copy(event = Event.Detail("text")))) {
            assertEquals(item, map.decode(map.encode(item)))
            assertEquals(item, map.unpack(device.packValue(item)))
            assertEquals(item, device.unpack(map.packValue(item)))
        }
        val client = generateClient(listOf(Entry.Storage.dataset(1u, "entries", View<Entry, Entry> { it })))
        assertContains(client, "\"state\"?:")
        assertContains(client, "\"One\" | \"Two\"")
    }

    @Test fun parentMetadataIsNotStoredInADiscriminatedOfflinePayload() {
        val value = sample.copy(event = Event.Detail("text", editor = "private"))
        val queued = device.packValue(value)
        assertFalse("editor" in queued)
        assertFalse("private" in queued)
        val expected = sample.copy(event = Event.Detail("text"))
        assertEquals(expected, map.unpack(queued))
        assertEquals(expected, device.unpack(queued))
        assertEquals(expected, device.unpack(map.packValue(value)))
    }

    @Test fun errorsPointAtTheVariantPayload() {
        val invalid = sample.copy(event = Event.Detail("longer"))
        val issues = listOf(Issue("event.note", "maxSize"))
        assertEquals(issues, assertFailsWith<InvalidRecord> { map.encode(invalid) }.issues)
        assertEquals(issues, assertFailsWith<InvalidRecord> { device.packValue(invalid) }.issues)
        val simple = map.packValue(sample.copy(event = Event.Simple(Label.One)))
        assertFailsWith<InvalidRecord> { map.unpack(simple.replace("One", "Unknown")) }
    }
}
