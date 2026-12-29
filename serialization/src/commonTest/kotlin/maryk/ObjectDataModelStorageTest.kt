package maryk

import kotlin.test.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import maryk.json.JsonWriter
import maryk.core.protobuf.WriteCache
import maryk.core.models.DataModel
import maryk.core.models.MappedModel
import maryk.core.models.bindDto
import maryk.core.models.get
import maryk.core.models.ObjectDataModel
import maryk.core.models.RootObjectDataModel
import maryk.core.models.embed as nativeEmbed
import maryk.core.models.mappedConstructor
import maryk.core.models.number as nativeNumber
import maryk.core.models.string as nativeString
import maryk.core.properties.definitions.*
import maryk.core.properties.types.numeric.Float64
import maryk.core.query.dsl.*
import maryk.core.query.orders.ascending
import maryk.core.query.requests.scan
import maryk.core.records.Field
import maryk.core.records.get
import maryk.refs.Ref

class ObjectDataModelStorageTest {
    @Serializable data class Details(val label: String)
    @Serializable data class Reading(val details: Details, val value: Double? = null)
    object DetailModel : DataModel<DetailModel>(), MappedModel<DetailModel, Details> {
        override val bindings = bindDto(serializedConstructor<Details>())
        val label by nativeString(1u, Details::label)
    }
    object Readings : RootObjectDataModel<Reading, Readings>(serializedConstructor()) {
        val details by nativeEmbed(1u, { DetailModel }, Reading::details)
        val value by nativeNumber(2u, Float64, Reading::value)
    }
    @Test fun classic() {
        for (dto in listOf(Reading(Details("one")), Reading(Details("two"), 120.0))) {
            val row = Readings.encode(dto)
            assertEquals(dto.value, row[Readings.value])
            assertEquals(dto, Readings.decode(row))
            assertEquals(dto, Readings.decode(Readings.create {
                details with DetailModel.create { label with dto.details.label }
                dto.value?.let { value with it }
            }))
        }
        assertEquals(2u, Readings.ref { value }.propertyDefinition.index)
    }

    @Test fun classicProjectionUsesTheBoundFields() {
        val labelPath = Readings.path { details.path { label } }
        val request = Readings.scan(
            select = Readings.select { +value; +labelPath },
            where = Readings.path { value } gt 2.0,
            order = labelPath.ascending()
        )
        assertEquals(Readings.select { +value; details.select { +label } }, request.select)
        assertEquals(Readings.ref { details { label } }.ascending(), request.order)
    }

    data class Plain(val label: String)
    object PlainModel : DataModel<PlainModel>(), MappedModel<PlainModel, Plain> {
        override val bindings = bindDto(mappedConstructor<Plain> { Plain(it[Plain::label]) })
        val label by string(1u).bind(Plain::label)
    }

    @Test fun noSerializerNeeded() {
        assertEquals(Plain("a"), PlainModel.decode(PlainModel.encode(Plain("a"))))
    }

    object DetailStorage : ObjectDataModel<Details, DetailStorage>(mappedLayout()) {
        val label by string(1u, Details::label)
    }
    object ReadingStorage : ObjectDataModel<Reading, ReadingStorage>(mappedLayout()) {
        val details by embed(1u, { DetailStorage }, Reading::details)
        val value by number(2u, Float64, Reading::value)
    }
    private object Layouts { val child = DetailStorage.mappedModel() }
    private object Mixed : RootObjectDataModel<Reading, Mixed>(serializedConstructor()) {
        val details by embed(1u, { Layouts.child }).bind(Reading::details, Layouts.child)
        val value by number(2u, Float64, required = false).bind(Reading::value)
    }

    @Test fun storageChildBindsDirectlyToClassicRoot() {
        val dto = Reading(Details("embedded"), 3.0)
        val stored = Mixed.encode(dto)
        assertSame(Layouts.child, stored[Mixed.details]?.dataModel)
        assertEquals(dto, Mixed.decode(stored))
    }

    @Test fun mappedLayoutsShareTheContractAndRejectForeignValues() {
        val dto = Reading(Details("nested"))
        val mapping = ReadingStorage.mapping()
        val model = mapping.model
        assertSame(model, ReadingStorage.mappedModel())
        assertSame(model, ReadingStorage.objectLayout!!.resolveDefault())
        assertSame(mapping, ReadingStorage.mapping())
        val second = ReadingStorage.mappedModel("Other")
        assertEquals(dto, model.decode(mapping.encode(dto)))
        assertEquals(dto, mapping.decode(model.encode(dto)))
        assertEquals(dto, second.decode(second.encode(dto)))
        assertFailsWith<IllegalArgumentException> { second.decode(model.encode(dto)) }
        assertFailsWith<InvalidRecord> { model.decode(model.create { }) }
    }

    @Test fun manualSchemaRetainsItsExplicitConversions() {
        val label = Field.Text<Plain>(1u, "label")
        val schema = DataModel("Manual", label)
        val mapping = Mapping(schema,
            { dto -> schema.record { this[label] = dto.label } },
            { row -> Plain(requireNotNull(row[label])) }
        )
        val dto = Plain("legacy")
        val values = mapping.encode(dto)
        assertSame(values, schema.checked(values))
        assertEquals(dto, mapping.decode(values))
        assertFailsWith<IllegalStateException> { schema.encode(dto) }
        assertFailsWith<IllegalStateException> { schema.decode(values) }
    }

    @Test fun directLayoutOwnsItsValuesAndVariantsAreIndependent() {
        val dto = Reading(Details("embedded"), 12.0)
        val other = ReadingStorage.mapping("OtherReading")
        assertEquals(2, ReadingStorage.size)
        assertSame(ReadingStorage[1u], ReadingStorage["details"])
        val direct = ReadingStorage.toValues(dto)
        assertSame(ReadingStorage, ReadingStorage.encode(dto).dataModel)
        assertFails { direct.dataModel.validate(direct.copyWithValue(2u, Double.NaN)) }
        assertFails { ReadingStorage.fromValues(direct.copyWithValue(2u, Double.POSITIVE_INFINITY)) }
        assertEquals(dto, ReadingStorage.fromValues(direct))
        assertEquals("OtherReading", other.model.Meta.name)
        assertEquals("ReadingStorage", ReadingStorage.Meta.name)
        assertEquals(dto, other.decode(other.encode(dto)))
        assertEquals(dto, ReadingStorage.fromValues(direct))
    }

    @Test fun objectSerializerUsesTheSameNestedLayout() {
        for (dto in listOf(Reading(Details("one")), Reading(Details("two"), 120.0))) {
            val row = ReadingStorage.toValues(dto)
            val message = ReadingStorage.encode(dto)
            assertEquals(row.toList(), message.toList())
            assertEquals(dto.details, row[Reading::details])
            assertEquals(dto.value, message[Reading::value])
            assertEquals(dto, ReadingStorage.decode(message))

            val serializer = ReadingStorage.Serializer
            val cache = WriteCache()
            val bytes = ByteArray(serializer.calculateObjectProtoBufLength(dto, cache))
            var pos = 0
            serializer.writeObjectProtoBuf(dto, cache, { bytes[pos++] = it })
            assertEquals(bytes.size, pos)
            pos = 0
            assertEquals(dto, serializer.readProtoBuf(bytes.size, { bytes[pos++] }).toDataObject())
            val stored = row.dataModel.Serializer
            val other = WriteCache()
            assertEquals(bytes.size, stored.calculateProtoBufLength(row, other))
            pos = 0
            stored.writeProtoBuf(row, other, { assertEquals(bytes[pos++], it) })
            assertEquals(bytes.size, pos)
        }
    }

    @Serializable
    data class Package(
        @SerialName("description") val title: String,
        val tags: List<String>,
        val enabled: Boolean = true
    )

    object Packages : ObjectDataModel<Package, Packages>(mappedLayout(name = "Parcel")) {
        val title by string(9u, Package::title, wireName = "description")
        val tags by list(3u, Package::tags)
        val enabled by boolean(7u, Package::enabled, useDefaultWhenMissing = true, omitDefault = true)
    }

    @Test fun layoutPreservesWireNamesCollectionsAndOmittedDefaults() {
        for (dto in listOf(Package("A", listOf("x")), Package("B", listOf("y", "z"), false))) {
            val row = Packages.toValues(dto)
            val message = Packages.encode(dto)
            assertEquals("Parcel", Packages.Meta.name)
            assertEquals(9u, Packages["description"]?.index)
            assertEquals(dto.title, Packages.getPropertyGetter("description")?.invoke(dto))
            assertEquals(dto.title, row[Package::title])
            assertEquals(dto.tags, row[Package::tags])
            assertEquals(dto.enabled, row[Package::enabled])
            assertEquals(dto.tags, message[Package::tags])
            assertEquals(dto.enabled, message[Package::enabled])
            if (dto.enabled) assertNull(row.original(7u))
            val json = buildString {
                Packages.Serializer.writeObjectAsJson(dto, JsonWriter { append(it) })
            }
            assertTrue(json.contains("description"))
            assertEquals(dto, Packages.Serializer.readJson(json).toDataObject())
            val partial = row.dataModel.create(setDefaults = false) { }.copyWithValue(9u, dto.title)
            assertEquals(dto.title, partial[Package::title])
            assertFails { Packages.fromValues(partial) }
        }
    }

    @Test fun directFieldsAndNamedVariants() {
        val ref: Ref<Reading, Double?> = ReadingStorage.value
        val dto = Reading(Details("one"), 42.0)
        assertEquals(dto.value, ref.read(dto))
        val mapping = ReadingStorage.mapping("Example")
        assertEquals("Example", mapping.model.Meta.name)
        assertEquals(dto, mapping.decode(mapping.encode(dto)))
    }

    @Serializable data class Extended(val label: String, val enabled: Boolean = true)
    object Incomplete : DataModel<Incomplete>(), MappedModel<Incomplete, Extended> {
        override val bindings = bindDto(serializedConstructor<Extended>())
        val label by string(1u).bind(Extended::label)
    }
    object MissingDefault : ObjectDataModel<Extended, MissingDefault>(mappedLayout()) {
        val label by string(1u, Extended::label)
    }
    @Test fun rejectUnboundDefault() {
        assertFailsWith<IllegalArgumentException> { Incomplete.encode(Extended("a")) }
        assertFailsWith<IllegalArgumentException> { MissingDefault.mapping() }
    }
}
