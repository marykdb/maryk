package maryk.unified

import kotlinx.serialization.Serializable
import kotlin.test.*
import maryk.core.models.*
import maryk.core.properties.definitions.embed as embedValues
import maryk.core.properties.types.numeric.UInt32
import maryk.core.protobuf.WriteCache
import maryk.core.values.ObjectValues
import maryk.core.values.Values
import maryk.mappedLayout
import maryk.mapping
import maryk.refs.Ref
import maryk.refs.bind
import maryk.refs.ref
import maryk.refs.optionalPath
import maryk.serializedConstructor
import maryk.string as layoutString
import maryk.number as layoutNumber

class DtoModelTest {
    @Serializable data class Label(val text: String, val priority: UInt? = null)
    @Serializable data class Item(val label: Label?, val enabled: Boolean = true)

    @Serializable
    data class Tag(val title: String, val note: String? = null) {
        companion object : ObjectDataModel<Tag, Companion>(serializedConstructor()) {
            val title by string(1u, Tag::title)
            val note by string(7u, Tag::note)
        }
    }

    @Test fun automaticCompanionSupportsBothRepresentations() {
        for (dto in listOf(Tag("one"), Tag("two", "note"))) {
            assertEquals(dto, Tag.encode(dto).toDataObject())
            assertEquals(dto, Tag.fromValues(Tag.toValues(dto)))
        }
    }

    object Objects : ObjectDataModel<Label, Objects>(Label::class, serializedConstructor()) {
        val text by string(2u, Label::text, maxSize = 10u)
        val priority by number(7u, UInt32, Label::priority)
    }
    object Short : ObjectDataModel<Label, Short>(serializedConstructor()) {
        val text by string(2u, Label::text, maxSize = 10u)
        val priority by number(7u, UInt32, Label::priority)
    }
    @Test fun shortObjectDeclarationPreservesTheDtoSchemaName() {
        assertEquals(Objects.Meta.name, Short.Meta.name)
        assertEquals(Objects.priority.required, Short.priority.required)
        assertEquals(Label("short"), Short.decode(Short.encode(Label("short"))))
        assertEquals(Label("short", 7u), Short.decode(Short.encode(Label("short", 7u))))
    }
    object Native : DataModel<Native>(), MappedModel<Native, Label> {
        override val bindings = bindDto(serializedConstructor<Label>())
        val text by string(2u, Label::text, maxSize = 10u)
        val priority by number(7u, UInt32, Label::priority)
    }
    object Layout : ObjectDataModel<Label, Layout>(mappedLayout()) {
        val text by layoutString(2u, Label::text, maxSize = 10)
        val priority by layoutNumber(7u, UInt32, Label::priority)
    }
    object Envelope : ObjectDataModel<Item, Envelope>(serializedConstructor()) {
        val label by embed(3u, { Objects }, Item::label)
        val enabled by boolean(4u, Item::enabled, default = true)
    }
    object Root : RootObjectDataModel<Item, Root>(serializedConstructor()) {
        val label by embed(3u, { Native }, Item::label)
        val enabled by boolean(4u, Item::enabled, default = true)
    }
    object DirectRoot : RootObjectDataModel<Item, DirectRoot>(serializedConstructor()) {
        val label by embed(3u, Objects, Item::label)
        val enabled by boolean(4u, Item::enabled, default = true)
    }

    object ClassicRoot : RootDataModel<ClassicRoot>() {
        val label by embedValues(3u, Objects, default = Label("default"))
    }

    private fun <M : TypedValuesDataModel<M>> bytes(row: Values<M>): ByteArray {
        val cache = WriteCache()
        val serializer = row.dataModel.Serializer
        val result = ByteArray(serializer.calculateProtoBufLength(row, cache))
        var offset = 0
        serializer.writeProtoBuf(row, cache, { result[offset++] = it })
        assertEquals(result.size, offset)
        return result
    }

    @Test fun directObjectEmbedding() {
        val default = assertNotNull(ClassicRoot.label.definition.default)
        assertEquals(Label("default"), Objects.fromValues(default))
        for (item in listOf(Item(null), Item(Label("a", 9u), false))) {
            assertEquals(item, roundTrip(DirectRoot, item))
            assertContentEquals(bytes(Root.encode(item)), bytes(DirectRoot.encode(item)))
        }
    }

    object Classic : ObjectDataModel<Label, Classic>(Label::class) {
        val text by string(2u, Label::text)
        override fun invoke(values: ObjectValues<Label, Classic>) = Label(values(2u))
    }
    object LegacyRequired : ObjectDataModel<Label, LegacyRequired>(Label::class) {
        val priority by number(7u, UInt32, Label::priority)
        override fun invoke(values: ObjectValues<Label, LegacyRequired>) = Label("legacy", values(7u))
    }
    object Incomplete : ObjectDataModel<Label, Incomplete>(Label::class, serializedConstructor()) {
        val text by string(2u, Label::text)
    }

    private fun <D : Any, Row : Any> roundTrip(model: DtoModel<D, Row>, dto: D): D =
        model.decode(model.encode(dto))

    @Test fun reuseObjectDeclarationForNativeStorage() {
        val storage = Objects.toValues(Label("first")).dataModel
        assertSame(storage, Objects.toValues(Label("next")).dataModel)
        assertEquals(Objects.Meta.name, storage.Meta.name)
        assertSame(Objects.text.definition, storage[2u]?.definition as Any?)
        assertEquals(7u, storage.field(Label::priority).index)
        for (value in listOf(Label("a"), Label("b", 7u))) {
            val row = Objects.toValues(value)
            val text: String = row[Label::text]
            val priority: UInt? = row[Label::priority]
            assertEquals(value, Label(text, priority))
            assertEquals(value, Objects.fromValues(row))
            assertEquals(Native.encode(value).toList(), row.toList())
            val nestedRow = Envelope.toValues(Item(value))
            assertEquals(value, nestedRow[Item::label])
            assertEquals(Item(value), Envelope.fromValues(nestedRow))
            assertEquals(Item(null), Envelope.fromValues(Envelope.toValues(Item(null))))
        }
        assertFails { storage.encode(Label("much too long")) }
        assertFails { storage.create {}[Label::text] }
        assertFails { Classic.toValues(Label("a")) }
        assertFails { Incomplete.toValues(Label("a")) }
    }

    @Test fun objectAndMappedRowsRetainTheirOwnTypes() {
        for (dto in listOf(Label("a"), Label("b", 7u))) {
            val objectRow: ObjectValues<Label, Objects> = Objects.encode(dto)
            val row: Values<Native> = Native.encode(dto)
            assertEquals(dto, objectRow.toDataObject())
            assertEquals(dto, Native.decode(row))
            assertEquals(dto, roundTrip(Layout, dto))
            assertEquals(dto, roundTrip(Objects, dto))
        }
        assertTrue(LegacyRequired.priority.required)
        assertFalse(Objects.priority.required)
        assertFalse(Native.priority.required)
        assertEquals(Label("old"), roundTrip(Classic, Label("old")))
        assertFails { Incomplete.encode(Label("partial")) }
        assertFails { Incomplete.decode(Incomplete.create { text with "partial" }) }
        assertFails { Classic.ref(Label::priority) }
        assertFails { Objects.encode(Label("too long for field")) }
    }

    @Test fun oneReferenceSyntaxForNestedPathsAndStorage() {
        val label = Label("ok", 4u)
        val mapping = Layout.mapping()
        val nativeRef: Ref<Label, UInt?> = Native.ref(Label::priority)
        val objectRef: Ref<Label, UInt?> = Objects.ref(Label::priority)
        assertSame(Layout.priority, Layout.ref(Label::priority))
        for (field in listOf(nativeRef, objectRef, Layout.priority)) {
            assertEquals(label.priority, field.read(label))
            assertEquals(label.priority, mapping.bind(field).from(mapping.encode(label)))
        }
        val mapped: Ref<Item, String?> = Root.ref(Item::label) optionalPath Native.ref(Label::text)
        val objectPath: Ref<Item, String?> = Envelope.ref(Item::label) optionalPath Objects.ref(Label::text)
        for (dto in listOf(Item(label, false), Item(null))) {
            assertEquals(dto, roundTrip(Envelope, dto))
            assertEquals(dto, roundTrip(Root, dto))
            assertEquals(dto.label?.text, mapped.read(dto))
            assertEquals(dto.label?.text, objectPath.read(dto))
        }
        assertEquals(2u, Native.ref { text }.propertyDefinition.index)
        assertEquals(2u, Objects.ref { text }.propertyDefinition.index)
    }
}
