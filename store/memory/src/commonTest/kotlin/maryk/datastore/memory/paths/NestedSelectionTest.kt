package maryk.datastore.memory.paths

import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.*
import maryk.core.properties.enum.*
import maryk.core.values.Values
import maryk.core.properties.types.numeric.UInt32

import kotlin.test.*
import maryk.core.query.dsl.*
import maryk.core.query.pairs.with
import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.properties.types.invoke
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore

object Details : DataModel<Details>() {
    val label by string(1u, minSize = 1u, maxSize = 48u)
    val note by string(3u, required = false, maxSize = 120u)
}

object Edition : DataModel<Edition>() {
    val title by string(1u)
    val translations by map(2u, keyDefinition = StringDefinition(),
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Details }))
    val extra by embed(3u, required = false, dataModel = { Details })
    val caption by multiType(4u, required = false, typeEnum = Language)
}

enum class Channel(override val index: UInt) : IndexedEnumComparable<Channel> {
    Print(1u), Web(2u);
    override val alternativeNames: Set<String>? = null
    companion object : IndexedEnumDefinition<Channel>(Channel::class, { entries })
}

enum class Language(override val index: UInt) :
    IndexedEnumComparable<Language>, MultiTypeEnum<Values<Details>> {
    NL(1u), EN(2u);
    override val alternativeNames: Set<String>? = null
    override val definition = EmbeddedValuesDefinition(dataModel = { Details })
    companion object : MultiTypeEnumDefinition<Language>(Language::class, { entries })
}

sealed class ContentKind<T : Any>(index: UInt, override val definition: IsUsableInMultiType<T, *>) :
    IndexedEnumImpl<ContentKind<Any>>(index), MultiTypeEnum<T> {
    object Full : ContentKind<Values<Edition>>(1u, EmbeddedValuesDefinition(dataModel = { Edition }))
    object Brief : ContentKind<Values<Details>>(2u, EmbeddedValuesDefinition(dataModel = { Details }))
    object Text : ContentKind<String>(3u, StringDefinition())
    companion object : MultiTypeEnumDefinition<ContentKind<out Any>>(
        ContentKind::class, { listOf(Full, Brief, Text) }
    )
}

object Catalog : RootDataModel<Catalog>() {
    val title by string(1u)
    val editions by map(2u, keyDefinition = NumberDefinition(type = UInt32),
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Edition }))
    val featuredEdition by embed(3u, required = false, dataModel = { Edition })
    val content by multiType(4u, typeEnum = ContentKind, typeIsFinal = false)
    val history by incrementingMap(5u, keyNumberDescriptor = UInt32,
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Details }))
    val localized by multiType(6u, required = false, typeEnum = Language)
    val channels by map(10u, keyDefinition = EnumDefinition(enum = Channel),
        valueDefinition = EmbeddedValuesDefinition(dataModel = { Details }))
}

private object WrongBranch : RootDataModel<WrongBranch>() {
    val title by string(1u)
    val content by string(4u)
}

class NestedSelectionTest {
    @Test
    fun resolveVariantFieldsOnTheirOwnStoredModel() {
        val variantLabel = Catalog.path { content[ContentKind.Full].path { caption[Language.NL].path { label } } }
        assertTrue(Catalog.compatibleWithReference(variantLabel.reference))
        // Root field #1 must not stand in for the missing variant's label at #1.
        assertFalse(WrongBranch.compatibleWithReference(variantLabel.reference))
        val translation = Catalog.path { editions[1u].path { translations["nl"].path { label } } }
        assertTrue(Catalog.compatibleWithReference(translation.reference))
    }

    @Test
    fun nestedSelectionsPreserveTypedPaths() {
        val native = Catalog.select {
            +title
            editions[1u] {
                +title
                translations["nl"] { +label; +note }
            }
            content[ContentKind.Full] { caption[Language.NL] { +label } }
            history[1u] { +note }
            channels[Channel.Print] { +label }
        }
        val labelRef = Catalog.ref { editions[1u].field { translations["nl"].field { label } } }
        assertTrue(native.contains(labelRef))
        assertFalse(native.contains(Catalog.ref { editions[2u].field { title } }))
        val all = Catalog.select { editions.each { translations.each { +label } } }
        assertTrue(all.contains(labelRef))
        val detail = Details.create { label with "Titel" }
        val edition = Edition.create { title with "NL"; translations with mapOf("nl" to detail) }
        val row = Catalog.create { title with "Catalog"; editions with mapOf(1u to edition) }
        val text: String? = row[labelRef]
        assertEquals("Titel", text)
        assertEquals("Catalog", row[Catalog.title])
        val dutch: ModelRef<Catalog, String> = Catalog.path {
            editions[1u].path { translations["nl"].path { label } }
        }
        val captionPath = Catalog.path {
            content[ContentKind.Full].path { caption[Language.NL].path { label } }
        }
        val historyNote = Catalog.path { history[1u].path { note } }
        val printLabel = Catalog.path { channels[Channel.Print].path { label } }
        assertEquals("Titel", row[dutch])
        assertEquals(labelRef, dutch.reference)
        val summary = Catalog.scan(
            select = Catalog.select { +dutch; +captionPath; +historyNote; +printLabel },
            where = (dutch eq "Titel") and !historyNote.exists(),
            order = dutch.ascending() then captionPath.descending()
        )
        assertEquals(Catalog.select {
            editions[1u] { translations["nl"] { +label } }
            content[ContentKind.Full] { caption[Language.NL] { +label } }
            history[1u] { +note }
            channels[Channel.Print] { +label }
        }, summary.select)
    }

    @Test
    fun sameIndexDoesNotMakeAFieldLocal() {
        assertFailsWith<IllegalArgumentException> { Catalog.select { +Edition.title } }
        assertFailsWith<IllegalArgumentException> { Catalog.select { editions[1u] { +Catalog.title } } }
        assertFailsWith<IllegalArgumentException> { Catalog.ref { editions[1u].field { Catalog.title } } }
        assertFailsWith<IllegalArgumentException> { Catalog.select { editions[1u] {} } }
    }

    @Test
    fun projectEveryKeyWithoutMistakingMissingForUnselected() = runTest {
        assertFailsWith<IllegalArgumentException> { Catalog.required { featuredEdition.path { title } } }
        assertFailsWith<IllegalArgumentException> { Catalog.required { content[ContentKind.Full] { title } } }
        val detail = Details.create { label with "Titel" }
        val first = Edition.create {
            title with "One"
            translations with mapOf("nl" to detail, "*" to detail)
        }
        val second = Edition.create { title with "Two"; translations with emptyMap() }
        val row = Catalog.create {
            title with "Catalog"
            editions with mapOf(1u to first, 2u to second)
            content with ContentKind.Full(first)
            history with emptyMap()
            channels with mapOf(Channel.Print to detail)
        }
        val labels = Catalog.project { editions.all { translations.all { label } } }
        val notes = Catalog.project { editions.all { translations.all { note } } }
        val dutch = Catalog.path { editions[1u] { translations["nl"] { label } } }
        val missing = Catalog.path { editions[1u] { translations["fr"] { label } } }
        val literal = Catalog.path { editions[1u] { translations["*"] { label } } }
        val keyed = Catalog.scan(select = literal).project(row)
        assertEquals(FieldValue.NotSelected, keyed.read(labels))
        assertEquals(FieldValue.NotSelected, keyed.read(dutch))
        assertEquals("Titel", keyed[literal])
        assertFailsWith<IllegalStateException> { keyed[notes] }
        val byType = Catalog.project { content[ContentKind.Full].project { translations.all { label } } }
        val absent = Catalog.project { featuredEdition.project { translations.all { label } } }
        val all = Catalog.scan().project(row)
        assertEquals(mapOf("nl" to "Titel", "*" to "Titel"), all[byType])
        assertEquals(FieldValue.Present(null), all.read(absent))
        val historyLabels: Map<UInt, String?> = all[Catalog.project { history.all { label } }]
        assertTrue(historyLabels.isEmpty())
        val channels: Map<Channel, String?> = all[Catalog.project { channels.all { label } }]
        assertEquals(mapOf(Channel.Print to "Titel"), channels)
        assertEquals(Catalog.select { editions.each { translations.each { +label } } },
            Catalog.scan(select = labels).select)
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to Catalog))
        try {
            val key = Catalog.key(row)
            assertIs<AddSuccess<*>>(store.execute(Catalog.add(key to row)).statuses.single())
            val request = Catalog.get(key, select = labels)
            val projected = request.project(store.execute(request).values.single().values)
            val actual: Map<UInt, Map<String, String?>> = projected[labels]
            val requiredLabels = Catalog.project { editions.all { translations.all { label.required() } } }
            val nonNull: Map<UInt, Map<String, String>> = projected[requiredLabels]
            assertEquals(actual, nonNull)
            assertEquals(mapOf(1u to mapOf("nl" to "Titel", "*" to "Titel"), 2u to emptyMap()), actual)
            assertEquals("Titel", projected[dutch])
            assertEquals(FieldValue.Present(null), projected.read(missing))
            assertEquals(FieldValue.NotSelected, projected.read(notes))
            assertEquals(FieldValue.NotSelected, projected.read(Catalog.project { editions }))
            val page = Catalog.scan(select = notes, allowTableScan = true)
            val scanned = page.project(store.execute(page).values.single().values)
            assertEquals(mapOf(1u to mapOf("nl" to null, "*" to null), 2u to emptyMap()), scanned[notes])
        } finally {
            store.close()
        }
    }
}
