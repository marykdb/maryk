package maryk.core.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import maryk.core.models.getters.list
import maryk.core.models.getters.set
import maryk.core.models.getters.string
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.HasDefaultValueDefinition
import maryk.core.properties.definitions.IsContextualEncodable
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.contextual.ContextualValueDefinition
import maryk.core.properties.definitions.list as legacyList
import maryk.core.properties.definitions.string as convertedString
import maryk.core.properties.definitions.wrapper.ConstructorArgument
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.definitions.wrapper.nullable
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.orders.Direction
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.values.ObjectValues
import maryk.core.values.ValueItem
import maryk.core.values.ValueItems
import maryk.core.values.construct
import maryk.lib.exceptions.ParseException

class ConstructorFieldsTest {
    private data class Collections(
        val labels: List<String>,
        val flags: Set<String>,
        val aliases: List<String>?,
        val tags: Set<String>?
    )

    private object Groups : SimpleObjectModel<Collections, Groups>() {
        val labels by list(3u, Collections::labels, StringDefinition())
        val flags by set(5u, Collections::flags, StringDefinition())
        val aliases by list(7u, Collections::aliases, StringDefinition())
        val tags by set(9u, Collections::tags, StringDefinition())

        override fun invoke(values: ObjectValues<Collections, Groups>) =
            values.construct(labels, flags, aliases, tags, ::Collections)
    }

    @Test fun collectionsKeepContainerNullabilityAndItemReferences() {
        for (entry in listOf(
            Collections(emptyList(), emptySet(), null, null),
            Collections(listOf("a", "a"), setOf("b"), emptyList(), emptySet()),
            Collections(listOf("x"), setOf("y"), listOf("a", "a"), setOf("a", "b"))
        )) {
            val row = Groups.asValues(entry)
            val labels: List<String> = row.read(Groups.labels)
            val flags: Set<String> = row.read(Groups.flags)
            val aliases: List<String>? = row.read(Groups.aliases)
            val tags: Set<String>? = row.read(Groups.tags)
            assertEquals(entry, Collections(labels, flags, aliases, tags))
            assertEquals(entry, row.toDataObject())
        }
        assertEquals(Groups.aliases.ref(), Groups.aliases.at(0u).ref(null).parentReference)
        assertEquals(Groups.tags.ref(), Groups.tags.item("x").ref(null).parentReference)
        assertFailsWith<ParseException> { Groups.create(setDefaults = false) { }.toDataObject() }
    }

    @Test fun collectionWrappersKeepValueSemanticsAndCheckModelIdentity() {
        val list = Groups.labels.copy()
        val set = Groups.flags.copy()
        val (index, name, definition) = list
        assertEquals(3u, index)
        assertEquals("labels", name)
        assertEquals(Groups.labels.definition, definition)
        assertEquals(list, Groups.labels)
        assertEquals(list.hashCode(), Groups.labels.hashCode())
        assertEquals(set, Groups.flags)
        assertEquals(set.hashCode(), Groups.flags.hashCode())
        assertNotEquals(list, list.copy(name = "other"))
        assertNotEquals(set, set.copy(index = 10u))
        val row = Groups.asValues(Collections(listOf("a"), setOf("b"), null, null))
        assertFailsWith<IllegalArgumentException> { row.required(list) }
        assertFailsWith<IllegalArgumentException> { row.required(set) }
    }

    private data class Entry(val title: String, val tag: String? = null)
    private object Entries : SimpleObjectModel<Entry, Entries>() {
        val title by string(7u, Entry::title)
        val label by string(11u, Entry::tag)
        override fun invoke(values: ObjectValues<Entry, Entries>) =
            values.construct(title, label, ::Entry)
    }

    private object Other : SimpleObjectModel<Entry, Other>() {
        val title by string(7u, Entry::title)
        override fun invoke(values: ObjectValues<Entry, Other>) = values.construct(title, ::Entry)
    }

    private class DynamicEntries : SimpleObjectModel<Entry, DynamicEntries>() {
        val title by string(1u, Entry::title)
        val alias by string(3u, Entry::tag)
        override fun invoke(values: ObjectValues<Entry, DynamicEntries>) =
            values.construct(Entry::title, Entry::tag, ::Entry)
    }

    @Test fun boundGettersFollowTheirOwnerAndDetectNewAmbiguity() {
        val model = DynamicEntries()
        val first = model.asValues(Entry("first", "a"))
        val second = model.asValues(Entry("second"))
        repeat(3) {
            assertEquals(Entry("first", "a"), first.toDataObject())
            assertEquals(Entry("second"), second.toDataObject())
        }
        // A second alias invalidates the previously unique getter on this model only.
        model.addSingle(Entries.label)
        assertFailsWith<IllegalArgumentException> { first.toDataObject() }
        val other = Entries.asValues(Entry("other", "b"))
        assertEquals(Entry("other", "b"), other.construct(Entry::title, Entry::tag, ::Entry))
    }

    @Test fun typedNullableListsKeepPrecedenceOverLegacyLists() {
        val entry = Collections(emptyList(), emptySet(), null, null)
        val row = Groups.asValues(entry)
        assertEquals(entry, row.construct(Groups.aliases) { aliases -> entry.copy(aliases = aliases) })
    }

    private data class Converted(val id: Int, val name: String)
    private object Conversions : SimpleObjectModel<Converted, Conversions>() {
        override fun invoke(values: ObjectValues<Converted, Conversions>) = values.construct(id, name, ::Converted)

        val name by string(1u, Converted::name, default = "default")
        val id by convertedString(
            index = 3u, getter = Converted::id,
            fromSerializable = { it?.toInt() }, toSerializable = { value, _: IsPropertyContext? -> value?.toString() }
        )
    }

    @Test fun inferredNullabilitySurvivesRenamingAndMissingFields() {
        val row = Entries.create { title with "test" }
        val title: String = row.read(Entries.title)
        val label: String? = row.read(Entries.label)
        assertEquals("test", title)
        assertNull(label)
        assertFailsWith<IllegalArgumentException> { row.construct(Other.title, Entries.label, ::Entry) }
        assertFailsWith<ParseException> { Entries.create(setDefaults = false) { }.toDataObject() }
    }

    @Test fun nullableArgumentsKeepTheirPositionsAndZeroValues() {
        val code = AtomicFailureCode.LimitExceeded
        for (failure in listOf(
            AtomicFailure(code), AtomicFailure(code, "writes", 0uL, null),
            AtomicFailure(code, null, null, 4uL), AtomicFailure(code, "bytes", 7uL, 9uL)
        )) {
            assertEquals(failure, AtomicFailure.asValues(failure).toDataObject())
        }
    }

    @Test fun largeConstructorsKeepDefaultsAndNullableArguments() {
        val storage = AtomicCapabilities(maxGuards = 2u, maxRetries = 7u, maxStorageValueBytes = 9u)
        val row = AtomicCapabilities.asValues(storage)
        val direct: AtomicCapabilities = AtomicCapabilities(row)
        assertEquals(storage, direct)
        assertEquals(storage, row.toDataObject())
        val limits = TransactionCapabilities(storage, maxSavepoints = 3u)
        assertEquals(limits, TransactionCapabilities.asValues(limits).toDataObject())
        assertEquals(storage, row.construct {
            AtomicCapabilities(
                maxGuards = required(AtomicCapabilities.maxGuards),
                maxWorkBytes = optional(AtomicCapabilities.maxWorkBytes),
                maxRetries = optional(AtomicCapabilities.maxRetries),
                maxStorageValueBytes = optional(AtomicCapabilities.maxStorageValueBytes)
            )
        })
    }

    @Test fun optionalFieldsAndForeignOwners() {
        val row = Entries.create { title with "a" }
        val tag: String? = row.optional(Entries.label)
        assertNull(tag)
        assertEquals(Entry("a"), row.toDataObject())
        assertFailsWith<ParseException> { row.required(Entries.label) }
        assertFailsWith<IllegalArgumentException> { row.required(Other.title) }
        assertFailsWith<IllegalArgumentException> { row.optional(Other.title) }
        assertEquals(Entry("b"), Other.create { title with "b" }.toDataObject())
    }

    @Test fun convertedFieldsAndDefaultsUseTheDeclaredArgumentOrder() {
        val row = Conversions.create { id with 42 }
        assertEquals("42", row.original(3u))
        val id: Int = row.required(Conversions.id)
        assertEquals(42, id)
        assertEquals(Converted(42, "default"), row.toDataObject())
        assertFailsWith<ParseException> { Conversions.create(setDefaults = false) { }.toDataObject() }
    }

    @Test fun boundArgumentsUseTheCurrentRowAndRejectForeignFieldsBeforeDecoding() {
        val title = ConstructorArgument(Entries.title) { required(Entries.title).uppercase() }
        val foreign: ConstructorArgument<Entry, String> = ConstructorArgument(Other.title) { error("Decoder should never run") }
        for (text in listOf("first", "second")) {
            val row = Entries.asValues(Entry(text))
            assertEquals(Entry(text.uppercase()), row.construct(title, Entries.label, ::Entry))
            assertFailsWith<IllegalArgumentException> { row.construct(foreign, Entries.label, ::Entry) }
        }
    }

    private data class Defaults(val id: Int, val labels: List<String>)

    private object WithDefaults : SimpleObjectModel<Defaults, WithDefaults>() {
        val id by convertedString(
            index = 1u, getter = Defaults::id, default = "23",
            fromSerializable = { it?.toInt() }, toSerializable = { value, _: IsPropertyContext? -> value?.toString() }
        )
        val labels by legacyList(
            index = 7u, getter = Defaults::labels, valueDefinition = StringDefinition(), default = listOf("first")
        )

        override fun invoke(values: ObjectValues<Defaults, WithDefaults>) =
            values.construct(id, Defaults::labels, ::Defaults)
    }

    @Test fun absentFieldsStillConvertDefaultsAndOwnTheirCollections() {
        val empty = ObjectValues(WithDefaults, ValueItems())
        val first = empty.toDataObject()
        assertEquals(Defaults(23, listOf("first")), first)
        (first.labels as MutableList<String>).add("second")
        assertEquals(Defaults(23, listOf("first")), empty.toDataObject())
        val supplied = ObjectValues(WithDefaults, ValueItems(ValueItem(1u, "42"), ValueItem(7u, emptyList<String>())))
        assertEquals(Defaults(42, emptyList()), supplied.toDataObject())
    }

    private companion object {
        fun textDefinition() =
            ContextualValueDefinition<IsPropertyContext, IsPropertyContext, String, StringDefinition>(
                contextualResolver = { StringDefinition() }
            )
    }

    private class ChangingDefault :
        IsContextualEncodable<String, IsPropertyContext> by textDefinition(),
        HasDefaultValueDefinition<String> {
        override var default: String? = null
    }

    private class ContextualEntries(val provider: ChangingDefault) :
        SimpleObjectModel<Entry, ContextualEntries>() {
        val title by contextual(
            index = 1u, getter = Entry::title,
            definition = textDefinition(), fromSerializable = { it ?: "converted" }
        )
        val tag by contextual(index = 2u, getter = Entry::tag, definition = provider)

        override fun invoke(values: ObjectValues<Entry, ContextualEntries>) =
            values.construct(title, tag.nullable(), ::Entry)
    }

    @Test fun missingFieldsKeepNullConversionsAndDynamicDefaults() {
        val provider = ChangingDefault()
        val row = ObjectValues(ContextualEntries(provider), ValueItems())
        assertEquals(Entry("converted"), row.toDataObject())
        provider.default = "later"
        assertEquals(Entry("converted", "later"), row.toDataObject())
        provider.default = null
        assertEquals(Entry("converted"), row.toDataObject())
    }

    @Test fun absentLegacyArgumentsPreserveNullAndWireDefaults() {
        val number = NumberDefinition(type = UInt32)
        val type = NumberDefinition.Model.type
        val row = ObjectValues(NumberDefinition.Model, ValueItems(
            ValueItem(type.index, type.getPropertyAndSerialize(number, null)!!)
        ))
        assertEquals(number, row.toDataObject())
        assertEquals(TimeDefinition(), TimeDefinition.Model.asValues(TimeDefinition()).toDataObject())
        for (exclusive in listOf(false, true)) {
            val scan = FetchByIndexScan(null, Direction.DESC, null, null, exclusive)
            assertEquals(exclusive, FetchByIndexScan.asValues(scan).toDataObject().startKeyExclusive)
        }
    }
}
