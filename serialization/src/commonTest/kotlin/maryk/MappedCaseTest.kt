package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.serialization.Serializable
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.enum.IndexedEnumImpl
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

@Serializable
private data class EntryNote(val text: String) {
    object Storage : ObjectDataModel<EntryNote, Storage>(mappedLayout("EntryNote")) {
        val text by string(index = 4u, getter = EntryNote::text, maxSize = 20)
    }
}

@Serializable
private data class TaggedText(val text: String?) {
    object Storage : ObjectDataModel<TaggedText, Storage>(mappedLayout("TaggedText")) {
        val text by string(index = 5u, getter = TaggedText::text)
    }
}

private class NoteTag(index: UInt, layout: Mapping<EntryNote>) :
    IndexedEnumImpl<NoteTag>(index), MultiTypeEnum<Values<EntryNote>> {
    override val definition = EmbeddedValuesDefinition(dataModel = { layout.model })
}

private class TextTag(index: UInt) : IndexedEnumImpl<TextTag>(index), MultiTypeEnum<String> {
    override val definition = StringDefinition()
}

class MappedCaseTest {
    private val layout = EntryNote.Storage.mapping()
    private val note = EntryNote("example")
    private val tag = NoteTag(17u, layout)
    private val bound = layout.case(tag)

    @Test
    fun multiTypeStoragePreservesTheExactCaseDefinitionAndExistingPayloads() {
        val label = TextTag(7u)
        val tags = MultiTypeEnumDefinition(TextTag::class, { listOf(label) })
        val binding = multiTypeStorage(
            tags, required = false, typeIsFinal = false,
            store = { value: String -> label(value) }, restore = { label.readScalar(it) }
        )
        val exact: StorageType<String, TypedValue<TextTag, String>> = binding
        val model = TaggedText.Storage.mapping(exact.on(TaggedText::text))
        val property = model.model.multiTypeProperty(TaggedText::text, exact)
        assertEquals(5u, property.index)
        assertSame(tags, property.definition.typeEnum)
        assertEquals(false, property.definition.required)
        assertEquals(false, property.definition.typeIsFinal)
        val previous = storageType<String, TypedValue<TextTag, String>>(
            MultiTypeDefinition(typeEnum = tags, required = false, typeIsFinal = false),
            { label(it) }, { label.readScalar(it) }
        )
        val legacy = TaggedText.Storage.mapping(previous.on(TaggedText::text))
        for (item in listOf(TaggedText("hello"), TaggedText(null))) {
            val payload = legacy.packValue(item)
            assertEquals(payload, model.packValue(item))
            assertEquals(item, model.unpack(payload))
            assertEquals(item, model.decode(model.encode(item)))
        }
    }

    @Test
    fun primitiveCasesCheckBothTheLabelAndRuntimeType() {
        val label = TextTag(1u)
        assertEquals("hello", label.readScalar(label("hello")))
        assertFailsWith<IllegalArgumentException> { label.readScalar(TextTag(1u)("hello")) }
        val erased: TypeEnum<Any> = label
        assertFailsWith<IllegalArgumentException> { label.readScalar(erased(42)) }
        assertFailsWith<IllegalArgumentException> { tag.readScalar(bound.encode(note)) }
    }

    @Test
    fun onlySelectionsFromTheSameLayoutCanBeNarrowed() {
        val partial = layout.model.create { }
        assertSame(partial, layout.valuesOrNull(partial))
        assertNull(layout.valuesOrNull(null))
        assertNull(layout.valuesOrNull(EntryNote.Storage.mapping("Other").encode(note)))
        assertFailsWith<InvalidRecord> { layout.decode(requireNotNull(layout.valuesOrNull(partial))) }
    }

    @Test
    fun bindingPreservesTheExistingTagAndFieldNumbers() {
        val prior = tag(layout.encode(note))
        assertEquals(prior, bound.encode(note))
        assertSame(tag, bound.encode(note).type)
        assertSame(prior.value, bound.values(prior))
        assertEquals("""{"4":"example"}""", bound.values(prior).write())
        assertEquals(prior, bound.wrap(prior.value))
        assertEquals(note, bound.decode(prior))
    }

    @Test
    fun selectingAnOptionalVariantStillRejectsInvalidMatchingRecords() {
        val alternate = NoteTag(19u, layout)
        val sameLabel = NoteTag(17u, layout)
        val values = layout.encode(note)
        assertSame(values, bound.valuesOrNull(tag(values)))
        assertNull(bound.valuesOrNull(alternate(values)))
        assertFailsWith<IllegalArgumentException> { bound.valuesOrNull(sameLabel(values)) }
        val foreign = EntryNote.Storage.mapping("Other").encode(note)
        assertFailsWith<IllegalArgumentException> { bound.valuesOrNull(tag(foreign)) }
    }

    @Test
    fun aMatchingKotlinTypeOrEqualDiscriminatorAloneIsInsufficient() {
        val other = EntryNote.Storage.mapping("Other")
        val unrelatedTag = NoteTag(17u, layout)
        assertEquals(tag, unrelatedTag)
        assertFailsWith<IllegalArgumentException> { other.case(tag) }
        assertFailsWith<IllegalArgumentException> { bound.decode(unrelatedTag(layout.encode(note))) }
        assertFailsWith<IllegalArgumentException> { bound.decode(tag(other.encode(note))) }
        assertFailsWith<IllegalArgumentException> { bound.wrap(other.encode(note)) }
        val partial = layout.model.create { }
        assertSame(partial, bound.values(tag(partial)))
        assertFailsWith<InvalidRecord> { bound.decode(tag(partial)) }
        assertFailsWith<InvalidRecord> { bound.wrap(partial) }
    }
}
