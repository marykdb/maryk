package maryk

import maryk.core.models.ObjectDataModel
import maryk.core.properties.types.numeric.SInt32
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import maryk.contract.recordSchema
import maryk.sync.DeviceCodec
import maryk.core.records.Field
import maryk.core.records.get
import maryk.core.records.select
import kotlin.test.*

@Serializable
private data class Sample(
    val score: Double,
    val note: String? = "new"
) {
    object Storage : ObjectDataModel<Sample, Storage>(mappedLayout("Sample")) {
        val score by property(index = 7u, getter = Sample::score, minValue = 0.0, maxValue = 10.0)
        val note by string(index = 2u, getter = Sample::note, maxSize = 5)
    }
}

@Serializable
private enum class State { @SerialName("active") Active, Closed }

@Serializable
private data class Document(
    val state: State? = State.Active,
    val count: Int = 0,
    val tags: List<String>? = emptyList(),
    val enabled: Boolean = true,
    val sample: Sample? = null
) {
    object Storage : ObjectDataModel<Document, Storage>(mappedLayout("Document")) {
        init { include(Sample.Storage) }
        val state by embed(index = 9u, getter = Document::state)
        val count by number(index = 8u, type = SInt32, getter = Document::count)
        val tags by list(index = 7u, getter = Document::tags, maxSize = 3)
        val enabled by boolean(index = 3u, getter = Document::enabled)
        val sample by embed(index = 1u, getter = Document::sample)
    }
}

@Serializable
private data class Contact(
    val name: String,
    val selected: Boolean = false
) {
    object Storage : ObjectDataModel<Contact, Storage>(mappedLayout("Contact")) {
        val name by string(index = 1u, getter = Contact::name, regEx = "[a-z]+")
        val selected by boolean(index = 2u, getter = Contact::selected, useDefaultWhenMissing = true)
    }
}

@Serializable
private data class ContactBook(val contacts: List<Contact>) {
    object Storage : ObjectDataModel<ContactBook, Storage>(mappedLayout("ContactBook")) {
        init { include(Contact.Storage) }
        val contacts by list(index = 1u, getter = ContactBook::contacts)
    }
}

@Serializable
private data class MissingDefault(val selected: Boolean) {
    object Storage : ObjectDataModel<MissingDefault, Storage>(mappedLayout("MissingDefault")) {
        val selected by boolean(index = 1u, getter = MissingDefault::selected, useDefaultWhenMissing = true)
    }
}

class ModelTest {
    private object SampleModel : maryk.core.models.ObjectDataModel<Sample, SampleModel>(mappedLayout()) {
        val score by number(7u, maryk.core.properties.types.numeric.Float64, Sample::score, minValue = 0.0, maxValue = 10.0)
        val note by string(2u, Sample::note, maxSize = 5)
    }

    @Test fun independentLayoutsUseTheSameWireNumbers() {
        val codec = DeviceCodec(SampleModel)
        val old = DeviceCodec(Sample.Storage)
        for (sample in listOf(Sample(2.0, null), Sample(3.0, "test"))) {
            assertEquals(old.packValue(sample), codec.packValue(sample))
            assertEquals(sample, codec.unpack(SampleModel.mapping.packValue(sample)))
            assertEquals(sample, SampleModel.mapping.unpack(codec.packValue(sample)))
        }
        assertFailsWith<InvalidRecord> { codec.packValue(Sample(11.0, null)) }
    }

    @Test fun anEmbeddedBindingReusesTheChildAndPreservesProjectionRules() {
        val sample = Sample.Storage.mapping()
        val documents = Document.Storage.mapping(sample.embedded())
        assertSame(sample.model, documents.model.embeddedProperty(Document::sample).definition.dataModel)
        val document = Document(sample = Sample(2.0))
        assertEquals(document, documents.decode(documents.encode(document)))
        assertFailsWith<InvalidRecord> { documents.encode(Document(sample = Sample(12.0))) }
        assertFailsWith<IllegalArgumentException> { Sample.Storage.mapping(sample.embedded()) }
    }

    @Test
    fun storageDefaultsAndTextPatternsAreExplicit() {
        val mapping = Contact.Storage.mapping()
        val descriptor = Contact.serializer().descriptor
        val response = recordSchema(mapping.model, descriptor, request = false)
        val fields = response.getValue("properties").jsonObject
        assertEquals("\"^(?:[a-z]+)$\"", fields.getValue("name").jsonObject.getValue("pattern").toString())
        assertEquals("\"boolean\"", fields.getValue("selected").jsonObject.getValue("type").toString())
        assertContains(response.getValue("required").toString(), "selected")
        assertFalse(recordSchema(mapping.model, descriptor).getValue("required").toString().contains("selected"))
        val old = mapping.model.create { mapping.model.textProperty(Contact::name) with "demo" }
        assertEquals(Contact("demo"), mapping.decode(old))
        assertEquals(Contact("demo", true), mapping.decode(mapping.encode(Contact("demo", true))))
        assertEquals("pattern", assertFailsWith<InvalidRecord> { mapping.encode(Contact("123")) }.issues.single().code)
        assertFailsWith<IllegalArgumentException> { MissingDefault.Storage.mapping() }
    }

    @Test fun onlyOmittedFieldsCanUseANonNullableStorageDefault() {
        for (codec in listOf(ContactBook.Storage.mapping(), DeviceCodec(ContactBook.Storage))) {
            assertEquals(ContactBook(listOf(Contact("demo"))), codec.unpack("""{"1":[{"1":"demo"}]}"""))
            val failure = assertFailsWith<InvalidRecord> { codec.unpack("""{"1":[{"1":"demo","2":null}]}""") }
            assertEquals(listOf(Issue("contacts[0].selected", "required")), failure.issues)
        }
        for (codec in listOf(Sample.Storage.mapping(), DeviceCodec(Sample.Storage))) {
            assertEquals(Sample(2.0, null), codec.unpack("""{"7":2.0,"2":null}"""))
        }
    }

    private val mapping = Sample.Storage.mapping()

    @Test fun incompleteProjectionIsDistinctFromMalformedData() {
        val selected = mapping.model.create { }
        assertNull(mapping.decodeProjection(selected))
        assertFailsWith<InvalidRecord> { mapping.decode(selected) }
        val value = Sample(2.0, null)
        assertEquals(value, mapping.decodeProjection(mapping.encode(value)))
        val failing = Mapping(mapping.model, mapping::encode) { error("mapper failed") }
        assertFailsWith<IllegalStateException> { failing.decodeProjection(mapping.encode(value)) }
    }

    @Test fun optionalChildCanBeIncompleteWithoutLosingSelectedSiblings() {
        val documents = Document.Storage.mapping()
        val full = documents.encode(Document(sample = Sample(2.0, "test"), count = 4))
        val child = documents.model.embeddedProperty(Document::sample).definition.dataModel
        val partial = full.copyWithValue(1u, child.create {})
        assertFailsWith<InvalidRecord> { documents.decode(partial) }
        assertEquals(Document(count = 4), documents.decodeProjection(partial))
        val malformed = partial.copyWithValue(1u, child.create {}.copyWithValue(2u, "too long"))
        assertFailsWith<InvalidRecord> { documents.decodeProjection(malformed) }
        assertEquals(Sample(2.0, "test"), documents.decode(full).sample)
    }

    @Test fun nullDoesNotBecomeConstructorDefault() {
        val original = Sample(2.0, null)
        val text = mapping.encode(original).write()
        assertFalse(text.contains("\"2\":"))
        assertEquals(original, mapping.decode(mapping.model.read(text)))
    }

    @Test fun constraintsApplyToObjectsAndStoredRecords() {
        val issues = assertFailsWith<InvalidRecord> { mapping.encode(Sample(11.0, "abcdef")) }.issues
        assertEquals(setOf("note", "score"), issues.map { it.path }.toSet())
        for (text in listOf("""{"7":-1}""", """{"7":"1"}""", """{"7":1,"9":null}""", "{}")) {
            assertFailsWith<InvalidRecord> { mapping.model.read(text) }
        }
    }

    @Test fun selectionAndOwnership() {
        val score = Field.Number<String>(7u, "score")
        val note = Field.Text<String>(2u, "note", false)
        val model = DataModel("Sample", score, note)
        val values = model.record { this[score] = 4.0 }
        val selection = values.select(note)
        assertNull(selection[note])
        assertFailsWith<IllegalArgumentException> { selection[score] }
        assertFailsWith<IllegalArgumentException> { values[Field.Number<String>(7u, "score")] }
        assertFailsWith<IllegalArgumentException> { DataModel("Duplicate", score, Field.Text<String>(7u, "n")) }
    }

    @Test fun explicitMappingUsesExistingClass() {
        val name = Field.Text<String>(1u, "name")
        val model = DataModel("Label", name)
        val mapping = Mapping<String>(model, { s -> model.record { this[name] = s } }, { it[name]!! })
        assertEquals("Ada", mapping.decode(mapping.encode("Ada")))
    }

    @Test fun codecUsesSerialNamesIndicesAndExplicitNulls() {
        val documents = Document.Storage.mapping()
        assertEquals("Document", documents.model.Meta.name)
        for (original in listOf(
            Document(),
            Document(null, 3, null, false),
            Document(State.Active, 2, listOf("zorg", "team"), false, Sample(5.5, null))
        )) {
            val encoded = documents.encode(original)
            assertSame(documents.model, encoded.dataModel)
            assertEquals(original, documents.decode(encoded))
            assertEquals(original, documents.decode(documents.model.read(encoded.write())))
            assertEquals(original, documents.decode(documents.model.readNamed(encoded.named())))
        }
        assertEquals("active", documents.encode(Document()).original(9u))
        val failure = assertFailsWith<InvalidRecord> {
            documents.encode(Document(tags = List(4) { "a" }, sample = Sample(-1.0)))
        }
        assertEquals(setOf("sample.score", "tags"), failure.issues.map { it.path }.toSet())
    }

    @Test fun strictPropertySelectorsAndRawNativeInputs() {
        val score = mapping.number(Sample::score)
        val note = mapping.text(Sample::note)
        val encoded = mapping.encode(Sample(2.5))
        assertEquals(2.5, encoded[score])
        assertEquals(5, note.max)
        assertFailsWith<InvalidRecord> { mapping.decode(encoded.copyWithValue(score.index, 11.0)) }
        assertFailsWith<InvalidRecord> { mapping.decode(encoded.copyWithValue(note.index, false)) }
        assertFailsWith<InvalidRecord> { mapping.decode(encoded.copyWithValue(90u, "unknown")) }
        val forged = Mapping(mapping.model, { _: Sample -> mapping.model.create {} }, mapping::decode)
        assertFailsWith<InvalidRecord> { forged.encode(Sample(1.0)) }
    }
}
