package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import maryk.sync.DeviceCodec
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.types.numeric.SInt32
import maryk.contract.recordSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

@Serializable private enum class Kind { @SerialName("one") First, Second }

@Serializable
private data class Schedule(
    val starts: LocalDate,
    val ends: LocalDate? = null,
    val days: List<Int>,
    val times: List<LocalTime>,
    val step: Int,
    val codes: Map<Kind, String>,
    val categories: List<Kind>,
    val note: String? = "new"
) {
    object Storage : ObjectDataModel<Schedule, Storage>(mappedLayout("Schedule")) {
        val starts by date(index = 1u, getter = Schedule::starts)
        val ends by date(index = 5u, getter = Schedule::ends)
        val days by list(index = 2u, getter = Schedule::days, maxSize = 3)
        val times by list(index = 3u, getter = Schedule::times)
        val step by property(index = 4u, getter = Schedule::step, minValue = 1.0, maxValue = 7.0)
        val codes by map(index = 6u, getter = Schedule::codes, maxSize = 2)
        val categories by list(index = 7u, getter = Schedule::categories)
        val note by string(index = 8u, getter = Schedule::note)
    }
}

@Serializable
private data class OrderedItem(val text: String) {
    object Storage : ObjectDataModel<OrderedItem, Storage>(mappedLayout("OrderedItem")) {
        val text by string(index = 1u, getter = OrderedItem::text, minSize = 1, maxSize = 3)
    }
}

@Serializable
private data class NullableItems(val items: List<OrderedItem>?) {
    object Storage : ObjectDataModel<NullableItems, Storage>(mappedLayout("NullableItems")) {
        init { include(OrderedItem.Storage) }
        val items by list(index = 1u, getter = NullableItems::items)
    }
}

@Serializable
private data class DisplayLabel(val label: String)

@Serializable
private data class NamedItem(val item: DisplayLabel?) {
    object Storage : ObjectDataModel<NamedItem, Storage>(mappedLayout("NamedItem")) {
        val item by embed(index = 1u, getter = NamedItem::item)
    }
}

@Serializable
private data class RequiredItems(val items: List<OrderedItem>) {
    object Storage : ObjectDataModel<RequiredItems, Storage>(mappedLayout("RequiredItems")) {
        init { include(OrderedItem.Storage) }
        val items by list(index = 1u, getter = RequiredItems::items)
    }
}

@Serializable
private data class OrderedItems(
    val items: List<OrderedItem> = emptyList()
) {
    object Storage : ObjectDataModel<OrderedItems, Storage>(mappedLayout("OrderedItems")) {
        init { include(OrderedItem.Storage) }
        val items by list(index = 1u, getter = OrderedItems::items, useDefaultWhenMissing = true)
    }
}

@Serializable
private data class StableItems(
    val items: Map<UShort, OrderedItem> = emptyMap()
) {
    object Storage : ObjectDataModel<StableItems, Storage>(mappedLayout("StableItems")) {
        init { include(OrderedItem.Storage) }
        val items by map(index = 1u, getter = StableItems::items, useDefaultWhenMissing = true, omitDefault = true)
    }
}

@Serializable
private data class TwoLists(
    val short: List<OrderedItem>,
    val long: List<OrderedItem>
) {
    object Storage : ObjectDataModel<TwoLists, Storage>(mappedLayout("TwoLists")) {
        init { include(OrderedItem.Storage) }
        val short by list(index = 1u, getter = TwoLists::short)
        val long by list(index = 2u, getter = TwoLists::long)
    }
}

@Serializable
private data class OrderedBatch(val items: List<OrderedItem>?) {
    object Storage : ObjectDataModel<OrderedBatch, Storage>(mappedLayout("OrderedBatch")) {
        init { include(OrderedItem.Storage) }
        val items by list(index = 4u, getter = OrderedBatch::items, maxSize = 2)
    }
}

@Serializable
private data class DayList(val days: List<Int>) {
    object Storage : ObjectDataModel<DayList, Storage>(mappedLayout("DayList")) {
        val days by list(index = 1u, getter = DayList::days)
    }
}

@Serializable
private data class StaffTags(
    val tags: Set<String>,
    val roles: List<String>
) {
    object Storage : ObjectDataModel<StaffTags, Storage>(mappedLayout("StaffTags")) {
        val tags by list(index = 2u, getter = StaffTags::tags, maxSize = 4)
        val roles by list(index = 6u, getter = StaffTags::roles)
    }
}

@Serializable
private data class NamedItems(
    val kind: Kind,
    val items: Map<String, OrderedItem> = emptyMap()
) {
    object Storage : ObjectDataModel<NamedItems, Storage>(mappedLayout("NamedItems")) {
        init { include(OrderedItem.Storage) }
        val kind by embed(index = 1u, getter = NamedItems::kind)
        val items by map(index = 3u, getter = NamedItems::items, useDefaultWhenMissing = true, omitDefault = true)
    }
}

class CollectionsTest {
    @Test fun embeddedMapsKeepKeysBoundsAndAnIndependentEnumStorageName() {
        val child = OrderedItem.Storage.mapping()
        val keys = StringDefinition(maxSize = 4u)
        val items = child.embeddedMap(keys, required = false, maxSize = 1u)
        val mapping = NamedItems.Storage.mapping(enumNameStorage<Kind>(StringDefinition(maxSize = 6u)), items)
        val field = mapping.model.mapProperty(NamedItems::items, items)
        assertSame(keys, field.definition.keyDefinition)
        assertSame(child.model, (field.definition.valueDefinition as EmbeddedValuesDefinition<*>).dataModel)
        val source = NamedItems(Kind.First, mapOf("004" to OrderedItem("abc")))
        val stored = mapping.encode(source)
        assertEquals("First", stored.original(1u))
        assertEquals(JsonPrimitive("one"), Json.encodeToJsonElement(NamedItems.serializer(), source).jsonObject["kind"])
        assertEquals(source, mapping.decode(stored))
        assertEquals(source, mapping.unpack(mapping.packValue(source)))
        assertNull(mapping.encode(NamedItems(Kind.Second)).original(3u))
        assertFailsWith<InvalidRecord> { mapping.encode(source.copy(items = mapOf("wrong" to OrderedItem("ok")))) }
        assertFailsWith<InvalidRecord> { mapping.encode(source.copy(items = source.items + ("x" to OrderedItem("ok")))) }
        assertFailsWith<InvalidRecord> { mapping.encode(source.copy(items = mapOf("x" to OrderedItem("long")))) }
        assertFailsWith<IllegalArgumentException> { mapping.decode(stored.copyWithValue(1u, "one")) }
    }

    @Test fun mappedEmbeddedFieldsKeepTheirNativeNamesAndValidateTheStoredChild() {
        val stored = OrderedItem.Storage.mapping()
        val link = stored.embeddedAs(
            required = false,
            { value: DisplayLabel -> OrderedItem(value.label) },
            { value -> DisplayLabel(value.text) }
        )
        val mapping = NamedItem.Storage.mapping(link)
        val input = NamedItem(DisplayLabel("new"))
        val encoded = mapping.encode(input)
        val child = assertIs<Values<*>>(encoded.original(1u))
        assertSame(stored.model, child.dataModel)
        assertEquals("new", child.original(1u))
        assertEquals("""{"1":{"1":"new"}}""", mapping.packValue(input))
        assertEquals(input, mapping.unpack(mapping.packValue(input)))
        assertEquals("""{"item":{"text":"new"}}""", encoded.named())
        assertEquals(input, mapping.decode(encoded))
        assertEquals(NamedItem(null), mapping.decode(mapping.model.create {}))
        val partial = encoded.copyWithValue(1u, stored.model.create {})
        assertFailsWith<InvalidRecord> { mapping.decode(partial) }
        assertEquals(NamedItem(null), mapping.decodeProjection(partial))
        val wrongModel = OrderedItem.Storage.mapping("Other").model.create {}
        assertFailsWith<InvalidRecord> { mapping.decodeProjection(encoded.copyWithValue(1u, wrongModel)) }
        val malformed = stored.model.create {}.copyWithValue(9u, "unknown")
        assertFailsWith<InvalidRecord> { mapping.decodeProjection(encoded.copyWithValue(1u, malformed)) }
        assertFailsWith<InvalidRecord> { mapping.encode(NamedItem(DisplayLabel("long"))) }
    }

    @Test fun historicalFallbackDoesNotRelaxTheWireTypeOrChangeTheNativeLayout() {
        val notes = OrderedItem.Storage.mapping()
        val original = notes.indexedList(required = false, maxSize = 2u)
        val binding = original.whenMissing(emptyList())
        val mapping = RequiredItems.Storage.mapping(binding)
        val sparse = RequiredItems.Storage.mapping(original.whenMissing(emptyList(), omitIfEqual = true))
        val empty = RequiredItems(emptyList())
        assertNull(sparse.encode(empty).original(1u))
        assertEquals(empty, sparse.decode(sparse.encode(empty)))
        assertEquals(emptyMap<Int, Any>(), mapping.encode(empty).original(1u))
        val unbound = NullableItems.Storage.mapping(original)
        assertSame(unbound.model[1u]!!.definition, mapping.model[1u]!!.definition)
        assertFalse(assertNotNull(mapping.model.field(1u)).required)
        assertEquals(RequiredItems(emptyList()), mapping.decode(mapping.model.create {}))
        val current = RequiredItems(listOf(OrderedItem("a"), OrderedItem("b")))
        assertEquals(current, mapping.decode(mapping.encode(current)))
        assertEquals(current, sparse.decode(sparse.encode(current)))
        assertFailsWith<IllegalArgumentException> { Json.decodeFromString<RequiredItems>("{}") }
        assertFailsWith<IllegalArgumentException> { RequiredItems.Storage.mapping(original) }
        assertFailsWith<IllegalArgumentException> { OrderedItems.Storage.mapping(binding) }
        assertFailsWith<IllegalArgumentException> { NullableItems.Storage.mapping(binding) }
        assertFailsWith<IllegalArgumentException> { notes.indexedList().whenMissing(emptyList()) }
        assertFailsWith<IllegalArgumentException> { binding.omittingDefault() }
        assertFailsWith<IllegalArgumentException> { binding.whenMissing(emptyList()) }
        assertFailsWith<InvalidRecord> { original.whenMissing(listOf(OrderedItem("long"))) }
    }

    @Test fun selectorsDistinguishASetFromAnOrderedListWithTheSameElementType() {
        fun roleStorage() = storageType<List<String>, Set<String>>(
            SetDefinition(valueDefinition = StringDefinition(maxSize = 120u)),
            { it.toSet() }, { it.toList() }
        )
        val roles = roleStorage()
        val mapping = StaffTags.Storage.mapping(roles)
        val tags = mapping.model.setProperty(StaffTags::tags)
        assertEquals(2u, tags.index)
        assertEquals(4u, tags.maxSize)
        assertEquals(6u, mapping.model.setProperty(StaffTags::roles, roles).index)
        val input = StaffTags(setOf("staff"), listOf("nurse", "nurse"))
        assertEquals(input.copy(roles = listOf("nurse")), mapping.decode(mapping.encode(input)))
        assertFailsWith<IllegalArgumentException> { mapping.model.setProperty(StaffTags::roles, roleStorage()) }
        assertFailsWith<IllegalArgumentException> { StaffTags.Storage.mapping().model.setProperty(StaffTags::roles, roles) }
    }

    @Test fun selectorsDistinguishPositionalMapsListsAndStableKeys() {
        val child = OrderedItem.Storage.mapping()
        val first = child.indexedList(maxSize = 1u)
        val second = child.indexedList(maxSize = 2u)
        val pair = TwoLists.Storage.mapping(first.on(TwoLists::short), second.on(TwoLists::long))
        assertEquals(1u, pair.model.mapProperty(TwoLists::short, first).index)
        assertEquals(2u, pair.model.mapProperty(TwoLists::long, second).index)
        assertFailsWith<IllegalArgumentException> { pair.model.mapProperty(TwoLists::short, second) }

        val rows = child.incrementingMap(required = false)
        val stable = StableItems.Storage.mapping(rows)
        assertEquals(1u, stable.model.incrementingMapProperty(StableItems::items, child).index)
        assertFailsWith<IllegalArgumentException> { stable.model.mapProperty(StableItems::items, rows) }
        assertFailsWith<IllegalArgumentException> {
            stable.model.incrementingMapProperty(StableItems::items, OrderedItem.Storage.mapping("OtherItem"))
        }
        val days = storageType(ListDefinition(valueDefinition = NumberDefinition(type = SInt32)))
        val week = DayList.Storage.mapping(days)
        assertEquals(1u, week.model.listProperty(DayList::days, days).index)
    }

    @Test fun derivedListSelectionKeepsItsIndexLimitAndElementLayout() {
        val notes = OrderedItem.Storage.mapping()
        val batch = OrderedBatch.Storage.mapping(notes.embedded())
        val items = batch.model.embeddedListProperty(OrderedBatch::items)
        assertEquals(4u, items.index)
        assertEquals(2u, items.maxSize)
        assertSame(notes.model, (items.valueDefinition as EmbeddedValuesDefinition<*>).dataModel)
        assertFailsWith<IllegalArgumentException> {
            DayList.Storage.mapping().model.embeddedListProperty(DayList::days)
        }
        assertFailsWith<IllegalArgumentException> {
            OrderedItems.Storage.mapping(notes.indexedList(required = false)).model
                .embeddedListProperty(OrderedItems::items)
        }
    }

    @Test fun boundListsShareNumberedStorageValidationAndTheGeneratedContract() {
        val batch = OrderedBatch.Storage.mapping()
        val device = DeviceCodec(OrderedBatch.Storage)
        val first = OrderedItem("abc")
        val value = OrderedBatch(listOf(first, first))
        assertEquals("""{"4":[{"1":"abc"},{"1":"abc"}]}""", batch.packValue(value))
        for (example in listOf(value, OrderedBatch(emptyList()), OrderedBatch(null))) {
            val encoded = batch.encode(example)
            assertEquals(example, batch.decode(encoded))
            assertEquals(example, batch.decode(batch.model.readNamed(encoded.named())))
            assertEquals(example, batch.unpack(device.packValue(example)))
            assertEquals(example, device.unpack(batch.packValue(example)))
        }
        val bad = OrderedBatch(listOf(first, OrderedItem("")))
        for (codec in listOf(batch, device)) {
            assertEquals("items[1].text", assertFailsWith<InvalidRecord> { codec.packValue(bad) }.issues.single().path)
            assertFailsWith<InvalidRecord> { codec.packValue(OrderedBatch(List(3) { first })) }
        }
        assertFailsWith<InvalidRecord> { batch.unpack("""{"4":[{"2":"abc"}]}""") }
        val foreign = OrderedItem.Storage.mapping("Other").encode(first)
        val invalid = batch.encode(value).copyWithValue(4u, listOf(foreign))
        assertEquals(listOf(Issue("items[0]", "wrongModel")),
            assertFailsWith<InvalidRecord> { batch.decode(invalid) }.issues)
        for (codec in listOf(batch, device)) {
            assertEquals("items[0]", assertFailsWith<InvalidRecord> { codec.unpack("""{"4":[null]}""") }.issues.single().path)
        }
        val contract = recordSchema(batch.model).getValue("properties").jsonObject.getValue("items").toString()
        assertContains(contract, """"maxItems":2""")
        assertContains(contract, """"maxLength":3""")
        assertContains(batch.model.typeScript("Batch"), "ReadonlyArray<{ \"text\": string }>")
    }

    @Test fun boundListsReuseAnExplicitChildLayoutWhenSupplied() {
        val child = OrderedItem.Storage.mapping("Extended", textStorage(OrderedItem::text, maxSize = 9))
        val batch = OrderedItems.Storage.mapping(child.embedded())
        val value = OrderedItems(listOf(OrderedItem("longer")))
        assertEquals(value, batch.unpack(batch.packValue(value)))
        assertEquals(OrderedItems(), batch.unpack("{}"))
        assertFailsWith<InvalidRecord> { OrderedItems.Storage.mapping().encode(value) }
    }

    @Test fun omissionOfEmptyBoundValuesIsLocalToOneLayout() {
        val list = OrderedItem.Storage.mapping().indexedList(required = false)
        val ordinary = OrderedItems.Storage.mapping(list)
        val sparse = OrderedItems.Storage.mapping("Sparse", list.omittingDefault())
        assertNotNull(ordinary.encode(OrderedItems()).original(1u))
        assertNull(sparse.encode(OrderedItems()).original(1u))
        assertEquals(OrderedItems(), sparse.decode(sparse.model.create {}))
        val required = OrderedItem.Storage.mapping().indexedList().omittingDefault()
        assertFailsWith<IllegalArgumentException> { TwoLists.Storage.mapping(required) }
    }

    @Test fun namedStorageLayoutsHaveIndependentBounds() {
        val standard = OrderedItem.Storage.mapping()
        val longer = OrderedItem.Storage.mapping("Extended", textStorage(OrderedItem::text, maxSize = 9))
        val value = OrderedItem("abcdef")
        assertFailsWith<InvalidRecord> { standard.encode(value) }
        assertEquals(value, longer.decode(longer.encode(value)))
        assertEquals("Extended", longer.model.Meta.name)
        assertFailsWith<IllegalArgumentException> { standard.decode(longer.encode(value)) }
        assertFailsWith<IllegalArgumentException> {
            OrderedItem.Storage.mapping(textStorage(OrderedItem::text, maxSize = 9))
        }
    }

    @Test fun propertyScopedBindingsPreserveDistinctConstraintsOnTheSameType() {
        val item = OrderedItem.Storage.mapping()
        val short = item.indexedList(maxSize = 1u).on(TwoLists::short)
        val long = item.indexedList(maxSize = 2u).on(TwoLists::long)
        val pair = TwoLists.Storage.mapping(short, long)
        val items = listOf(OrderedItem("a"), OrderedItem("b"))
        val valid = TwoLists(items.take(1), items)
        assertEquals(valid, pair.decode(pair.encode(valid)))
        assertFailsWith<InvalidRecord> { pair.encode(TwoLists(items, items)) }
        assertFailsWith<IllegalArgumentException> { TwoLists.Storage.mapping(short, short) }
        assertFailsWith<IllegalArgumentException> { OrderedItems.Storage.mapping(short) }
    }

    @Test fun incrementingMapsKeepKeysAndDropOnlyIncompleteSelections() {
        val item = OrderedItem.Storage.mapping()
        val mapping = StableItems.Storage.mapping(item.incrementingMap(required = false))
        val expected = StableItems(mapOf(UShort.MAX_VALUE to OrderedItem("b"), 3.toUShort() to OrderedItem("a")))
        assertEquals(expected, mapping.unpack(mapping.packValue(expected)))
        val empty = mapping.encode(StableItems())
        assertNull(empty.original(1u))
        assertEquals(StableItems(), mapping.decode(empty))
        val partial = empty.copyWithValue(1u, expected.items.mapValues { item.encode(it.value) } +
            (4.toUShort() to item.model.create {}))
        assertFailsWith<InvalidRecord> { mapping.decode(partial) }
        assertEquals(expected, mapping.decodeProjection(partial))
        val malformed = item.model.create {}.copyWithValue(9u, "unknown")
        assertFailsWith<InvalidRecord> {
            mapping.decodeProjection(empty.copyWithValue(1u, mapOf(4.toUShort() to malformed)))
        }
    }

    @Test fun positionalMapsDecodeByIndexAndKeepDuplicates() {
        val item = OrderedItem.Storage.mapping()
        val ordered = OrderedItems.Storage.mapping(item.indexedList(required = false))
        assertFailsWith<InvalidRecord> { item.encode(OrderedItem("")) }
        val bounded = OrderedItems.Storage.mapping(item.indexedList(required = false, maxSize = 1u))
        val first = OrderedItem("a")
        assertFailsWith<InvalidRecord> { bounded.encode(OrderedItems(listOf(first, first))) }
        val second = OrderedItem("b")
        val list = OrderedItems(listOf(first, first, second))
        assertEquals(list, ordered.decode(ordered.encode(list)))
        assertEquals(list, ordered.unpack(ordered.packValue(list)))
        val sparse = mapOf(40 to item.encode(second), 2 to item.encode(first))
        assertEquals(OrderedItems(listOf(first, second)), ordered.decode(ordered.model.create {}.copyWithValue(1u, sparse)))
        assertEquals(OrderedItems(), ordered.decode(ordered.model.create {}))
        assertFailsWith<InvalidRecord> { ordered.encode(OrderedItems(listOf(OrderedItem("long")))) }
    }

    private val mapping = Schedule.Storage.mapping()
    private val device = DeviceCodec(Schedule.Storage)
    private val sample = Schedule(
        LocalDate(2028, 2, 29), null, listOf(2, 4), listOf(LocalTime(8, 5), LocalTime(12, 0, 3, 500)),
        2, mapOf(Kind.First to "a", Kind.Second to "b"), listOf(Kind.Second, Kind.First), null
    )

    @Test fun sameQueueAcrossNativeAndLightweightClients() {
        for (original in listOf(sample, sample.copy(days = emptyList(), codes = emptyMap(), times = emptyList(), categories = emptyList()))) {
            val value = mapping.encode(original)
            assertEquals(original.starts, value.original(1u))
            assertEquals(original.times, value.original(3u))
            assertEquals(original, mapping.decode(value))
            assertEquals(original, device.unpack(mapping.packValue(original)))
            assertEquals(original, mapping.unpack(device.packValue(original)))
        }
        assertEquals(mapping.packValue(sample), mapping.packValue(sample.copy(codes = sample.codes.entries.reversed().associate { it.toPair() })))
    }

    @Test fun localAndNativeConstraintsAgree() {
        for (invalid in listOf(sample.copy(step = 8), sample.copy(days = listOf(1,2,3,4)))) {
            val errors = assertFailsWith<InvalidRecord> { mapping.encode(invalid) }.issues
            assertEquals(errors, assertFailsWith<InvalidRecord> { device.packValue(invalid) }.issues)
        }
        for (name in listOf("one", "2028-02-29", "08:05")) {
            val invalid = mapping.packValue(sample).replace(name, "invalid")
            assertFailsWith<InvalidRecord> { mapping.unpack(invalid) }
        }
    }
}
