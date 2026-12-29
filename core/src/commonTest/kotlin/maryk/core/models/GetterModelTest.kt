package maryk.core.models

import kotlin.test.*
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.dsl.get

class GetterModelTest {
    private data class Note(val text: String)
    private object Notes : DataModel<Notes>(), MappedModel<Notes, Note> {
        override val bindings = bindDto(mappedConstructor<Note> { Note(it[Note::text]) })
        val text by string(1u, Note::text, maxSize = 10u)
    }
    private data class Row(
        val id: UInt, val note: Note?, val active: Boolean, val tags: List<String>,
        val history: Map<UInt, String>?, val attributes: Map<String, String>
    )
    private object Rows : RootObjectDataModel<Row, Rows>(
        mappedConstructor {
            Row(it[Row::id], it[Row::note], it[Row::active], it[Row::tags], it[Row::history], it[Row::attributes])
        },
        keyDefinition = { Rows.id.ref() },
        indexes = { listOf(Multiple(Rows.active.ref(), Rows.id.ref())) }
    ) {
        val id by number(1u, UInt32, Row::id, final = true)
        val note by embed(2u, { Notes }, Row::note)
        val active by boolean(3u, Row::active, default = true)
        val tags by list(4u, Row::tags, StringDefinition())
        val history by incrementingMap(5u, Row::history, UInt32, StringDefinition())
        val attributes by map(6u, Row::attributes, StringDefinition(), StringDefinition())
    }

    @Test fun directGettersPreserveNativeFieldsAndNullability() {
        val dto = Row(4u, Note("a"), false, listOf("tag"), mapOf(47u to "old"), mapOf("a" to "b"))
        assertTrue(Rows.id.required)
        assertFalse(Rows.note.required)
        assertTrue(Rows.active.required)
        assertFalse(Rows.history.required)
        assertEquals(1, Rows.Meta.indexes?.size)
        assertEquals(Rows.id.ref(), Rows.Meta.keyDefinition)
        for (row in listOf(dto, dto.copy(note = null, history = null))) {
            val values = Rows.encode(row)
            assertEquals(row, Rows.decode(values))
            assertEquals(row.note?.text, values[Rows.note]?.get(Notes.text))
        }
        assertFails { Rows.encode(dto.copy(note = Note("12345678901"))) }
    }

    private open class SharedRoot<M : SharedRoot<M>> : RootDataModel<M>()
    private object NotesRoot : SharedRoot<NotesRoot>(), MappedModel<NotesRoot, Note> {
        override val bindings = bindDto { Note(it[Note::text]) }
        val text by string(1u, Note::text, maxSize = 10u)
    }
    private object NotesChild : DataModel<NotesChild>(), MappedModel<NotesChild, Note> {
        override val bindings = bindDto(mappedConstructor<Note> { Note(it[Note::text]) })
        val text by string(2u, Note::text, maxSize = 10u)
    }

    @Test fun classicModelsCanKeepTheirOwnSuperclassAndStorageLayout() {
        val note = Note("tea")
        assertEquals(note, NotesRoot.decode(NotesRoot.encode(note)))
        assertEquals(note, NotesChild.decode(NotesChild.encode(note)))
        assertEquals(1u, NotesRoot.field(Note::text).index)
        assertEquals(2u, NotesChild.field(Note::text).index)
        assertEquals(Notes.text.definition, NotesRoot.text.definition)
        assertFails { NotesRoot.encode(Note("too long to store")) }
    }
}
