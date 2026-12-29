package maryk.core.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsUsableInMultiType
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.dsl.get

class MappedNativeFieldsTest {
    private object Person : RootDataModel<Person>() {
        val label by string(1u)
    }

    private data class Note(val text: String)
    private object Notes : DataModel<Notes>(), MappedModel<Notes, Note> {
        override val bindings = bindDto(mappedConstructor<Note> { Note(it[Note::text]) })
        val text by string(1u, maxSize = 10u).bind(Note::text)
    }

    private sealed class Kind<T : Any>(
        index: UInt, override val definition: IsUsableInMultiType<T, IsPropertyContext>
    ) : IndexedEnumImpl<Kind<*>>(index), MultiTypeEnum<T> {
        object Report : Kind<String>(7u, StringDefinition(maxSize = 20u))
        object Summary : Kind<String>(111u, StringDefinition(maxSize = 10u))
        companion object : MultiTypeEnumDefinition<Kind<*>>(Kind::class, values = { listOf(Report, Summary) })
    }

    private data class Event(
        val owner: Key<Person>, val history: Map<UInt, Note>, val payload: TypedValue<Kind<*>, Any>
    )

    private object Events : RootObjectDataModel<Event, Events>(
        mappedConstructor { Event(it[Event::owner], it[Event::history], it[Event::payload]) }
    ) {
        val owner by reference(1u, dataModel = { Person }, getter = Event::owner)
        val history by incrementingMap(
            2u, keyNumberDescriptor = UInt32, required = false,
            valueDefinition = EmbeddedValuesDefinition(dataModel = { Notes })
        ).bind(Event::history,
            store = { notes -> notes.takeIf { it.isNotEmpty() }?.mapValues { Notes.encode(it.value) } },
            read = { notes -> notes.orEmpty().mapValues { Notes.decode(it.value) } }
        )
        val payload by multiType(3u, Event::payload, typeEnum = Kind, typeIsFinal = false)
    }

    @Test fun preservesKeysAndDiscriminators() {
        val person = Person.key(ByteArray(Person.Meta.keyByteSize) { it.toByte() })
        val event = Event(person, mapOf(9u to Note("first"), 47u to Note("later")), Kind.Report("text"))
        for (dto in listOf(event, event.copy(history = emptyMap(), payload = Kind.Summary("summary")))) {
            val row = Events.encode(dto)
            assertEquals(person, row[Events.owner])
            assertEquals(dto.history.keys, row[Events.history].orEmpty().keys)
            assertEquals(dto.payload.type.index, row[Events.payload]?.type?.index)
            assertEquals(dto, Events.decode(row))
        }
        assertFails { Events.encode(event.copy(history = mapOf(47u to Note("X".repeat(11))))) }
    }

    private data class Snapshot(
        val owner: Key<Person>, val history: Map<UInt, String>, val payload: TypedValue<Kind<*>, Any>,
        val tags: Set<String>?, val selected: List<String>, val attributes: Map<String, String>
    )

    private object Constructors {
        val snapshot = mappedConstructor<Snapshot> {
            Snapshot(
                it[Snapshot::owner], it[Snapshot::history], it[Snapshot::payload],
                it[Snapshot::tags], it[Snapshot::selected], it[Snapshot::attributes]
            )
        }
    }

    private object ObjectSnapshot : ObjectDataModel<Snapshot, ObjectSnapshot>(Snapshot::class, Constructors.snapshot) {
        val owner by reference(1u, { Person }, Snapshot::owner)
        val history by incrementingMap(2u, Snapshot::history, UInt32, StringDefinition(maxSize = 10u))
        val payload by multiType(3u, Snapshot::payload, Kind, typeIsFinal = false)
        val tags by set(4u, Snapshot::tags, StringDefinition())
        val selected by list(5u, Snapshot::selected, StringDefinition())
        val attributes by map(6u, Snapshot::attributes, StringDefinition(), StringDefinition())
    }

    private object StoredSnapshot : DataModel<StoredSnapshot>(), MappedModel<StoredSnapshot, Snapshot> {
        override val bindings = bindDto(Constructors.snapshot)
        val owner by reference(1u, { Person }, Snapshot::owner)
        val history by incrementingMap(2u, Snapshot::history, UInt32, StringDefinition(maxSize = 10u))
        val payload by multiType(3u, Snapshot::payload, Kind, typeIsFinal = false)
        val tags by set(4u, Snapshot::tags, StringDefinition())
        val selected by list(5u, Snapshot::selected, StringDefinition())
        val attributes by map(6u, Snapshot::attributes, StringDefinition(), StringDefinition())
    }

    @Test fun objectAndMappedFieldsKeepTheSameKeysAndTypes() {
        val person = Person.key(ByteArray(Person.Meta.keyByteSize) { it.toByte() })
        val sample = Snapshot(person, mapOf(3u to "first", 77u to "last"), Kind.Report("text"),
            null, listOf("two", "one"), mapOf("a" to "one"))
        for (dto in listOf(sample, sample.copy(tags = setOf("tag"), payload = Kind.Summary("summary")))) {
            val obj = ObjectSnapshot.encode(dto)
            val row = StoredSnapshot.encode(dto)
            val stored = ObjectSnapshot.toValues(dto)
            assertEquals(dto, ObjectSnapshot.fromValues(stored))
            assertEquals(row.toList(), stored.toList())
            assertEquals(dto.payload.type.index, stored[Snapshot::payload].type.index)
            assertEquals(dto.history, stored[Snapshot::history])
            assertEquals(dto, ObjectSnapshot.decode(obj))
            assertEquals(dto, StoredSnapshot.decode(row))
            assertEquals(obj[Snapshot::history], row[StoredSnapshot.history])
            assertEquals(obj[Snapshot::payload].type.index, row[StoredSnapshot.payload]?.type?.index)
        }
        val invalid = sample.copy(history = mapOf(77u to "too long for this field"))
        assertFails { ObjectSnapshot.encode(invalid) }
        assertFails { StoredSnapshot.encode(invalid) }
    }
}
