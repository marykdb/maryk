package maryk.datastore.test

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.enum
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.date
import maryk.core.properties.definitions.dateTime
import maryk.core.properties.definitions.time
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.definitions.fixedBytes
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.valueObject
import maryk.core.properties.definitions.BooleanDefinition
import maryk.core.properties.definitions.DateDefinition
import maryk.core.properties.definitions.wrapper.IsValueDefinitionWrapper
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.invoke
import maryk.core.properties.types.Decimal
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.numeric.SInt32
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.ValueRange
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.MultiTypeChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.Range
import maryk.core.query.filters.ValueIn
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.datastore.shared.IsDataStore
import maryk.json.JsonWriter
import maryk.test.models.MarykTypeEnum
import maryk.test.models.MarykTypeEnum.T1
import maryk.test.models.MarykTypeEnum.T2
import maryk.test.models.MarykTypeEnum.T4
import maryk.test.models.MarykTypeEnum.T5
import maryk.test.models.MarykTypeEnum.T6
import maryk.test.models.TestValueObject

enum class ReadableIntegrityOption(override val index: UInt) : IndexedEnumComparable<ReadableIntegrityOption> {
    Known(1u), Omitted(2u);
    override val alternativeNames: Set<String>? = null
    companion object : IndexedEnumDefinition<ReadableIntegrityOption>(ReadableIntegrityOption::class, { listOf(Known) })
}

object ValueIntegrityRecord : RootDataModel<ValueIntegrityRecord>(
    indexes = { listOf(ValueIntegrityRecord.label.ref()) },
) {
    val label by string(1u)
    val text by string(2u)
    val entries by map(3u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition(minSize = 3u))
    val items by list(4u, valueDefinition = StringDefinition(), required = false)
    val members by set(5u, valueDefinition = StringDefinition(), required = false)
    val detail by embed(6u, dataModel = { StatefulIntegrityDetails }, required = false)
    val typed by multiType(7u, typeEnum = MarykTypeEnum, typeIsFinal = false, required = false)
    val fixedType by multiType(8u, typeEnum = MarykTypeEnum, required = false)
    val fixedValue by multiType(9u, typeEnum = MarykTypeEnum, final = true, required = false)
    val fixedText by string(10u, final = true, required = false)
    val fixedList by list(11u, valueDefinition = StringDefinition(), final = true, required = false)
    val fixedSet by set(12u, valueDefinition = StringDefinition(), final = true, required = false)
    val fixedMap by incrementingMap(13u, keyNumberDescriptor = UInt32, valueDefinition = StringDefinition(), final = true, required = false)
    val fixedBranch by embed(17u, dataModel = { AnonymousCollectionChild }, final = true, required = false)
    val fixedListEntries by map(18u, keyDefinition = StringDefinition(), valueDefinition = ListDefinition(valueDefinition = StringDefinition()), final = true, required = false)
    val fixedSetEntries by map(19u, keyDefinition = StringDefinition(), valueDefinition = SetDefinition(valueDefinition = StringDefinition()), final = true, required = false)
    val amount by decimal(20u, scale = 2u, byteSize = 1, required = false)
    val exactMembers by set(21u, valueDefinition = DecimalDefinition(scale = 2u, byteSize = 1), required = false)
    val exactEntries by map(22u, keyDefinition = DecimalDefinition(scale = 2u, byteSize = 1), valueDefinition = StringDefinition(), required = false)
    val option by enum(23u, enum = ReadableIntegrityOption, required = false)
    val optionMembers by set(24u, valueDefinition = EnumDefinition(enum = ReadableIntegrityOption), required = false)
    val optionEntries by map(25u, keyDefinition = EnumDefinition(enum = ReadableIntegrityOption), valueDefinition = StringDefinition(), required = false)
    val flag by boolean(26u, required = false)
    val day by date(27u, required = false)
    val instant by dateTime(28u, required = false)
    val clock by time(29u, required = false)
    val location by geoPoint(30u, required = false)
    val fixed by fixedBytes(31u, byteSize = 4, required = false)
    val flex by flexBytes(32u, required = false)
    val linked by reference(33u, dataModel = { FixedKeyIntegrityRecord }, required = false)
    val packed by valueObject(34u, dataModel = TestValueObject, required = false)
    val flags by list(35u, valueDefinition = BooleanDefinition(), required = false)
    val days by map(36u, keyDefinition = DateDefinition(), valueDefinition = BooleanDefinition(), required = false)
    val flagSet by set(37u, valueDefinition = BooleanDefinition(), required = false)
    val allocatedFlags by incrementingMap(38u, keyNumberDescriptor = UInt32, valueDefinition = BooleanDefinition(), required = false)
    val integer by number(39u, type = SInt32, required = false)
    val allocatedText by incrementingMap(14u, keyNumberDescriptor = UInt32, valueDefinition = StringDefinition(minSize = 3u), required = false)
    val allocatedLists by incrementingMap(15u, keyNumberDescriptor = UInt32,
        valueDefinition = ListDefinition(valueDefinition = StringDefinition(minSize = 3u)), required = false)
    val allocatedSets by incrementingMap(16u, keyNumberDescriptor = UInt32,
        valueDefinition = SetDefinition(valueDefinition = StringDefinition(minSize = 3u)), required = false)

}

object FixedKeyIntegrityRecord : RootDataModel<FixedKeyIntegrityRecord>(
    keyDefinition = { FixedKeyIntegrityRecord.id.ref() },
) {
    val id by number(1u, type = UInt32, final = true)
}

object NestedKeyIntegrityFields : DataModel<NestedKeyIntegrityFields>() {
    val code by number(1u, type = SInt32, final = true)
    val label by string(2u)
}

object NestedKeyIntegrityRecord : RootDataModel<NestedKeyIntegrityRecord>(
    keyDefinition = { NestedKeyIntegrityFields.code.ref(NestedKeyIntegrityRecord.detail.ref()) },
) {
    val detail by embed(1u, dataModel = { NestedKeyIntegrityFields })
}

object ReferenceKeyIntegrityRecord : RootDataModel<ReferenceKeyIntegrityRecord>(
    keyDefinition = { ReferenceKeyIntegrityRecord.owner.ref() },
) {
    val owner by reference(1u, dataModel = { FixedKeyIntegrityRecord }, required = false)
    val label by string(2u)
}

val validatedIntegrityModels = mapOf(1u to ValueIntegrityRecord, 2u to FixedKeyIntegrityRecord,
    3u to AnonymousCollectionRecord, 4u to NestedKeyIntegrityRecord, 5u to ReferenceKeyIntegrityRecord)

suspend fun assertErasedTypeWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        flags with emptyList<Boolean>()
        flagSet with emptySet<Boolean>()
        allocatedFlags with emptyMap<UInt, Boolean>()
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val invalidValues = listOf<Pair<UInt, Any>>(
        2u to 42, 3u to "wrong", 4u to "wrong", 5u to "wrong", 6u to "wrong", 7u to "wrong",
        20u to "wrong", 23u to "wrong",
    ) + (26u..34u).map { it to "wrong" } + listOf(
        35u to listOf("wrong"), 36u to mapOf("wrong" to true), 37u to setOf("wrong"),
        38u to mapOf(1u to "wrong"), 39u to "wrong", 35u to listOf(null),
        26u to listOf(1), 27u to mapOf("bad" to 1), 29u to listOf(1),
        2u to listOf(1), 3u to listOf(true), 37u to mapOf("bad" to 1),
    )
    for ((index, invalid) in invalidValues) {
        val rejectedAdd = store.execute(model.add(original.copyWithValue(index, invalid)))
        assertIs<ValidationFail<ValueIntegrityRecord>>(rejectedAdd.statuses.single(), "add $index: $rejectedAdd")
        @Suppress("UNCHECKED_CAST")
        val reference = model[index]!!.ref() as IsPropertyReference<Any, IsValueDefinitionWrapper<Any, *, IsPropertyContext, *>, *>
        val response = store.execute(model.change(added.key.change(
            Change(model.ref { label } with "must roll back", reference with invalid),
        )))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), "change $index: $response")
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
        assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
    }
    @Suppress("UNCHECKED_CAST")
    val wrongList = listOf("wrong") as List<Boolean>
    @Suppress("UNCHECKED_CAST")
    val wrongSet = setOf("wrong") as Set<Boolean>
    for (delta in listOf(
        ListChange(model.ref { flags }.change(addValuesToEnd = wrongList)),
        SetChange(model.ref { flagSet }.change(addValues = wrongSet)),
        IncMapChange(model.ref { allocatedFlags }.change(addValues = wrongList)),
    )) {
        val response = store.execute(model.change(added.key.change(Change(model.ref { label } with "must roll back"), delta)))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), delta.toString())
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
    }
}

suspend fun assertStringRangeIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val texts = listOf("", "\u0000", "a", "a\u0000", "\uD800\uDC00", "\uE000", "\uFFFF", "é", "e\u0301")
    for (value in texts) {
        assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(model.create {
            label with value
            text with value
            entries with emptyMap<String, String>()
        })).statuses.single())
    }
    for (bound in texts) {
        for (less in listOf(false, true)) {
            val indexed = if (less) LessThan(model.ref { label } with bound) else GreaterThan(model.ref { label } with bound)
            val table = if (less) LessThan(model.ref { text } with bound) else GreaterThan(model.ref { text } with bound)
            val expected = store.execute(model.scan(where = table, allowTableScan = true)).values.map { it.values { label } }.toSet()
            assertEquals(texts.filter { if (less) it < bound else it > bound }.toSet(), expected)
            val actual = store.execute(model.scan(where = indexed, order = model.ref { label }.ascending())).values.map { it.values { label } }.toSet()
            assertEquals(expected, actual, "${if (less) "less" else "greater"} than $bound")
        }
    }
}

suspend fun assertEnumWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        option with ReadableIntegrityOption.Known
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    assertIs<ValidationFail<ValueIntegrityRecord>>(store.execute(model.add(original.copy { option with ReadableIntegrityOption.Omitted })).statuses.single())
    for (change in listOf(
        Change(model.ref { option } with ReadableIntegrityOption.Omitted),
        SetChange(model.ref { optionMembers }.change(addValues = setOf(ReadableIntegrityOption.Omitted))),
        Change(model.ref { optionEntries } with mapOf(ReadableIntegrityOption.Omitted to "valid")),
    )) {
        val response = store.execute(model.change(added.key.change(Change(model.ref { label } with "must roll back"), change)))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
        assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
    }
}

suspend fun assertDecimalWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        amount with Decimal.parse("1.27")
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val amountRef = model.amount.ref()
    val equivalent = Decimal.parse("1.270")
    for (where in listOf(Equals(amountRef with equivalent), ValueIn(amountRef with setOf(equivalent)))) {
        assertEquals(listOf(added.key), store.execute(model.get(added.key, where = where)).values.map { it.key })
        assertEquals(listOf(added.key), store.execute(model.scan(where = where, allowTableScan = true)).values.map { it.key })
    }
    val below = Range(amountRef with ValueRange(Decimal.parse("0"), equivalent, inclusiveTo = false))
    assertTrue(store.execute(model.get(added.key, where = below)).values.isEmpty())
    assertTrue(store.execute(model.scan(where = below, allowTableScan = true)).values.isEmpty())
    for (value in listOf("1.28", "-1.29", "0.001").map(Decimal::parse)) {
        assertIs<ValidationFail<ValueIntegrityRecord>>(store.execute(model.add(original.copy { amount with value })).statuses.single())
        val changes = listOf(
            Change(model.ref { amount } with value),
            SetChange(model.ref { exactMembers }.change(addValues = setOf(value))),
            Change(model.ref { exactEntries } with mapOf(value to "valid")),
        )
        for (change in changes) {
            val response = store.execute(model.change(added.key.change(
                Change(model.ref { label } with "must roll back"), change,
            )))
            assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), "$value: $change")
            assertValidationResponseCanTravel(response)
            val current = store.execute(model.get(added.key)).values.single()
            assertEquals(original, current.values)
            assertEquals(added.version, current.lastVersion)
            assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
        }
    }
}

suspend fun assertUnicodeWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val key = model.key(ByteArray(model.Meta.keyByteSize))
    val high = unpairedHighSurrogate()
    val invalid = listOf(high, charArrayOf(0xDC00.toChar()).concatToString(), "before${high}after")
    assertEquals(0xD800, invalid.last()[6].code)
    for (text in invalid) {
        assertIs<ValidationFail<ValueIntegrityRecord>>(store.execute(model.add(key to model.create {
            label with "unchanged"
            this.text with text
            entries with emptyMap<String, String>()
        })).statuses.single())
        assertEquals(emptyList(), store.execute(model.get(key)).values)
    }
    val values = model.create {
        label with "unchanged"
        text with "valid\u0000🚀\uFFFD"
        entries with emptyMap<String, String>()
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(key to values)).statuses.single())
    for (text in invalid) {
        val response = store.execute(model.change(key.change(Change(
            model.ref { label } with "must roll back",
            model.ref { this.text } with text,
        ))))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single())
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(key)).values.single()
        assertEquals(values, current.values)
        assertEquals(added.version, current.lastVersion)
        assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
    }
    val invalidText = invalid.first()
    val complexChanges = listOf(
        Change(model.ref { entries } with mapOf("valid key" to invalidText)),
        Change(model.ref { items } with listOf(invalidText)),
        Change(model.ref { members } with setOf(invalidText)),
        Change(model.ref { detail } with StatefulIntegrityDetails.create { note with invalidText }),
    )
    for (change in complexChanges) {
        val response = store.execute(model.change(key.change(
            Change(model.ref { label } with "must roll back"), change,
        )))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(key)).values.single()
        assertEquals(values, current.values)
        assertEquals(added.version, current.lastVersion)
        assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
    }

}

suspend fun assertMalformedKeyDiagnosticsCanTravel(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val key = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(model.create {
        label with "unchanged"
        text with "valid"
        entries with emptyMap<String, String>()
    })).statuses.single()).key
    val response = store.execute(model.change(key.change(Change(
        model.ref { entries } with mapOf(unpairedHighSurrogate() to "x"),
    ))))
    assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single())
    assertValidationResponseCanTravel(response)
    assertEquals(emptyMap(), store.execute(model.get(key)).values.single().values { entries })
}

suspend fun assertTypedValuesRespectDefinitions(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        typed with T2(5)
        fixedType with T1("original")
        fixedValue with T1("original")
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val invalid = listOf(
        Change(model.ref { typed } with T2(2001)),
        Change(model.ref { typed } with T1("invalid&")),
        Change(model.ref { typed } with T4(listOf("invalid&"))),
        Change(model.ref { typed } with T5(setOf("invalid&"))),
        Change(model.ref { typed } with T6(mapOf(1u to "invalid&"))),
        Change(model.ref { typed } with T1(unpairedHighSurrogate())),
        Change(model.ref { fixedType } with T2(1)),
        Change(model.ref { fixedValue } with T1("changed")),
    )
    for (deleted in listOf(false, true)) {
        if (deleted) store.execute(model.delete(added.key))
        val expectedVersion = store.execute(model.get(added.key, filterSoftDeleted = false)).values.single().lastVersion
        for (change in invalid) {
            val response = store.execute(model.change(added.key.change(
                Change(model.ref { label } with "must roll back"), change,
            )))
            assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
            assertValidationResponseCanTravel(response)
            val current = store.execute(model.get(added.key, filterSoftDeleted = false)).values.single()
            assertEquals(original, current.values)
            assertEquals(expectedVersion, current.lastVersion)
            assertEquals(deleted, current.isDeleted)
            if (store.keepAllVersions) {
                assertEquals(original, store.execute(model.get(added.key, toVersion = added.version, filterSoftDeleted = false)).values.single().values)
            }
            assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
        }
    }
    assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(
        Change(model.ref { typed } with T2(2000)), ObjectSoftDeleteChange(false),
    ))).statuses.single())
    assertEquals(T2(2000), store.execute(model.get(added.key)).values.single().values { typed })
}

suspend fun assertReferenceKeyIntegrity(store: IsDataStore) {
    val referenced = ReferenceKeyIntegrityRecord
    val parent = FixedKeyIntegrityRecord
    val owners = store.execute(parent.add(parent.create { id with 21u }, parent.create { id with 22u }))
        .statuses.map { assertIs<AddSuccess<FixedKeyIntegrityRecord>>(it).key }
    val initial = referenced.create { owner with owners.first(); label with "initial" }
    val child = assertIs<AddSuccess<ReferenceKeyIntegrityRecord>>(store.execute(referenced.add(initial)).statuses.single())
    val ownerRef = referenced.ref { owner }
    val labelRef = referenced.ref { label }
    for (other in listOf(owners.last(), null)) {
        val edits = Change(labelRef with "discarded", ownerRef with other)
        val attempted = store.execute(referenced.change(child.key.change(edits)))
        assertIs<ValidationFail<ReferenceKeyIntegrityRecord>>(attempted.statuses.single())
        val replayed = store.processUpdate(UpdateResponse(referenced, ChangeUpdate(child.key, child.version + 1uL, 0, listOf(edits))))
        assertIs<ValidationFail<*>>(assertIs<ChangeResponse<*>>(replayed.result).statuses.single())
        val retained = store.execute(referenced.get(child.key)).values.single()
        assertEquals(child.version, retained.lastVersion)
        assertEquals(initial, retained.values)
        assertEquals(child.key, referenced.key(retained.values))
    }
    val validEdit = Change(labelRef with "updated", ownerRef with owners.first())
    assertIs<ChangeSuccess<*>>(store.execute(referenced.change(child.key.change(validEdit))).statuses.single())
    assertEquals("updated", store.execute(referenced.get(child.key)).values.single().values { label })
}

@Suppress("UNCHECKED_CAST")
suspend fun assertImmutableWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        fixedText with "original"
        fixedList with listOf("original")
        fixedSet with setOf("original")
        fixedMap with mapOf(1u to "original")
        fixedBranch with AnonymousCollectionChild.create {
            items with listOf("original")
            members with setOf("original")
            allocated with emptyMap<UInt, String>()
        }
        fixedListEntries with mapOf("entry" to listOf("original"))
        fixedSetEntries with mapOf("entry" to setOf("original"))
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val nestedList = model.getPropertyReferenceByName("fixedListEntries.@entry") as IsPropertyReference<List<String>, IsListDefinition<String, IsPropertyContext>, *>
    val invalid = listOf(
        Change(model.ref { fixedList at 0u } with "changed"),
        Change(model.ref { fixedList at 0u } with null),
        Change(model.ref { fixedSet item "original" } with null),
        Change(model.ref { fixedMap at 1u } with "changed"),
        Change(model.ref { fixedMap at 1u } with null),
        Change(model.ref { fixedMap at 2u } with "added"),
        Change(model.ref { fixedBranch { items at 0u } } with "changed"),
        Change(model.ref { fixedBranch { items } } with listOf("changed")),
        ListChange(model.ref { fixedBranch { items } }.change(addValuesToEnd = listOf("changed"))),
        SetChange(model.ref { fixedBranch { members } }.change(addValues = setOf("changed"))),
        IncMapChange(model.ref { fixedBranch { allocated } }.change(addValues = listOf("changed"))),
        ListChange(nestedList.change(addValuesToEnd = listOf("changed"))),
        SetChange(model.ref { fixedSetEntries at "entry" }.change(addValues = setOf("changed"))),
        Change(nestedList with listOf("changed")),
        Change(model.ref { fixedText } with "changed"),
        Change(model.ref { fixedText } with null),
        ListChange(model.ref { fixedList }.change(addValuesToEnd = listOf("changed"))),
        SetChange(model.ref { fixedSet }.change(addValues = setOf("changed"))),
        IncMapChange(model.ref { fixedMap }.change(addValues = listOf("changed"))),
    )
    for (change in invalid) {
        val response = store.execute(model.change(added.key.change(
            Change(model.ref { label } with "must roll back"), change,
        )))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
        if (store.keepAllVersions) {
            assertEquals(original, store.execute(model.get(added.key, toVersion = added.version)).values.single().values)
        }
    }
    for (unsupported in listOf(
        IncMapAddition(IncMapKeyAdditions(model.ref { fixedMap }, addedKeys = listOf(2u), addedValues = listOf("bypass"))),
        IndexChange(emptyList()),
        MultiTypeChange(),
        ObjectCreate,
    )) {
        val rejected = store.execute(model.change(added.key.change(
            Change(model.ref { label } with "must roll back"), unsupported,
        )))
        assertIs<ServerFail<ValueIntegrityRecord>>(rejected.statuses.single(), rejected.toString())
        val unchanged = store.execute(model.get(added.key)).values.single()
        assertEquals(original, unchanged.values)
        assertEquals(added.version, unchanged.lastVersion)
        assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back"))).values)
    }
    val noOp = assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(
        Change(model.ref { fixedText } with "original"),
        Change(model.ref { fixedList at 0u } with "original", model.ref { fixedMap at 1u } with "original"),
        ListChange(model.ref { fixedBranch { items } }.change(addValuesToEnd = emptyList())),
        SetChange(model.ref { fixedBranch { members } }.change(addValues = setOf("original"))),
        IncMapChange(model.ref { fixedBranch { allocated } }.change(addValues = emptyList())),
        ListChange(model.ref { fixedList }.change(addValuesToEnd = emptyList())),
        SetChange(model.ref { fixedSet }.change(addValues = setOf("original"))),
        IncMapChange(model.ref { fixedMap }.change(addValues = emptyList())),
    ))).statuses.single())
    assertEquals(added.version, noOp.version)
    assertEquals(original, store.execute(model.get(added.key)).values.single().values)

    val keyed = FixedKeyIntegrityRecord
    val mismatchedKey = keyed.key(keyed.create { id with 2u })
    val mismatchedValues = keyed.create { id with 3u }
    assertIs<ValidationFail<FixedKeyIntegrityRecord>>(
        store.execute(keyed.add(mismatchedKey to mismatchedValues)).statuses.single(),
    )
    val replay = store.processUpdate(UpdateResponse(keyed, AdditionUpdate(
        mismatchedKey, 1uL, 1uL, 0, false, mismatchedValues,
    )))
    assertIs<ValidationFail<FixedKeyIntegrityRecord>>(assertIs<AddResponse<*>>(replay.result).statuses.single())
    assertEquals(emptyList(), store.execute(keyed.get(mismatchedKey)).values)
    val keyAdded = assertIs<AddSuccess<FixedKeyIntegrityRecord>>(store.execute(keyed.add(keyed.create { id with 1u })).statuses.single())
    assertIs<ValidationFail<FixedKeyIntegrityRecord>>(store.execute(keyed.change(keyAdded.key.change(
        Change(keyed.ref { id } with 2u),
    ))).statuses.single())
    val current = store.execute(keyed.get(keyAdded.key)).values.single()
    assertEquals(1u, current.values { id })
    assertEquals(keyAdded.key, keyed.key(current.values))
    val sameKey = assertIs<ChangeSuccess<FixedKeyIntegrityRecord>>(store.execute(keyed.change(keyAdded.key.change(
        Change(keyed.ref { id } with 1u),
    ))).statuses.single())
    assertEquals(keyAdded.version, sameKey.version)

    assertReferenceKeyIntegrity(store)

    val nested = NestedKeyIntegrityRecord
    val detailRef = nested.detail.ref()
    fun details(id: Int, description: String) = NestedKeyIntegrityFields.create { code with id; label with description }
    val nestedAdd = assertIs<AddSuccess<NestedKeyIntegrityRecord>>(store.execute(nested.add(
        nested.create { detail with details(7, "original") },
    )).statuses.single())
    val badChange = Change(detailRef with details(42, "wrong key"))
    assertIs<ValidationFail<NestedKeyIntegrityRecord>>(store.execute(nested.change(
        nestedAdd.key.change(badChange),
    )).statuses.single())
    val replayFailure = store.processUpdate(UpdateResponse(nested,
        ChangeUpdate(nestedAdd.key, nestedAdd.version + 1uL, 0, listOf(badChange)),
    )).result
    assertIs<ValidationFail<NestedKeyIntegrityRecord>>((replayFailure as ChangeResponse<*>).statuses.single())
    val unchanged = store.execute(nested.get(nestedAdd.key)).values.single()
    assertEquals(nestedAdd.version, unchanged.lastVersion)
    assertEquals(details(7, "original"), unchanged.values { detail })
    assertIs<ChangeSuccess<NestedKeyIntegrityRecord>>(store.execute(nested.change(
        nestedAdd.key.change(Change(detailRef with details(7, "new label"))),
    )).statuses.single())
    val updated = store.execute(nested.get(nestedAdd.key)).values.single().values
    assertEquals(details(7, "new label"), updated { detail })
    assertEquals(nestedAdd.key, nested.key(updated))

    val fresh = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(model.create {
        label with "uninitialized"
        text with "valid"
        entries with emptyMap<String, String>()
    })).statuses.single())
    assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(fresh.key.change(
        ListChange(model.ref { fixedList }.change(addValuesToEnd = listOf("initial"))),
        SetChange(model.ref { fixedSet }.change(addValues = setOf("initial"))),
        IncMapChange(model.ref { fixedMap }.change(addValues = listOf("initial"))),
        Change(
            nestedList with listOf("initial"),
            model.ref { fixedBranch } with AnonymousCollectionChild.create {
                items with listOf("initial")
                members with setOf("initial")
            },
        ),
    ))).statuses.single())
    val initialized = store.execute(model.get(fresh.key)).values.single().values
    assertEquals(listOf("initial"), initialized { fixedList })
    assertEquals(setOf("initial"), initialized { fixedSet })
    assertEquals(mapOf(1u to "initial"), initialized { fixedMap })

}

suspend fun assertIndexBoundsHandleShortRows(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val labels = listOf("", "a", "original", "must roll back", "must roll back and more")
    val keys = labels.map { label ->
        assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(model.create {
            this.label with label
            text with "valid"
            entries with emptyMap<String, String>()
        })).statuses.single()).key
    }
    for ((index, label) in labels.withIndex()) for (descending in listOf(false, true)) {
        val order = if (descending) model.ref { this.label }.descending() else model.ref { this.label }.ascending()
        assertEquals(listOf(keys[index]), store.execute(model.scan(
            where = Equals(model.ref { this.label } with label), order = order,
        )).values.map { it.key })
    }
    assertEquals(emptyList(), store.execute(model.scan(where = Equals(model.ref { label } with "must roll back but absent"))).values)
}

suspend fun assertAllocationErrorsRemainSerializable(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val invalid = listOf(
        IncMapChange(model.ref { allocatedText }.change(addValues = listOf("x"))),
        IncMapChange(model.ref { allocatedLists }.change(addValues = listOf(listOf("x")))),
        IncMapChange(model.ref { allocatedSets }.change(addValues = listOf(setOf("x")))),
    )
    for (change in invalid) {
        val response = store.execute(model.change(added.key.change(
            Change(model.ref { label } with "must roll back"), change,
        )))
        assertIs<ValidationFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
        assertValidationResponseCanTravel(response)
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
        if (store.keepAllVersions) {
            assertEquals(original, store.execute(model.get(added.key, toVersion = added.version)).values.single().values)
        }
    }
    assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(IncMapChange(
        model.ref { allocatedText }.change(addValues = listOf("valid")),
        model.ref { allocatedLists }.change(addValues = listOf(listOf("valid"))),
        model.ref { allocatedSets }.change(addValues = listOf(setOf("valid"))),
    )))).statuses.single())
    val current = store.execute(model.get(added.key)).values.single().values
    assertEquals(mapOf(1u to "valid"), current { allocatedText })
    assertEquals(mapOf(1u to listOf("valid")), current { allocatedLists })
    assertEquals(mapOf(1u to setOf("valid")), current { allocatedSets })
}

private fun unpairedHighSurrogate() = charArrayOf(0xD800.toChar()).concatToString()

private fun assertValidationResponseCanTravel(response: ChangeResponse<ValueIntegrityRecord>) {
    fun context() = RequestContext(DefinitionsContext(mutableMapOf(
        ValueIntegrityRecord.Meta.name to DataModelReference(ValueIntegrityRecord),
    )))
    val json = StringBuilder()
    ChangeResponse.Serializer.writeObjectAsJson(response, JsonWriter(writer = { json.append(it) }), context())
    val decodedJson = ChangeResponse(ChangeResponse.Serializer.readJson(json.toString(), context()))
    assertIs<ValidationFail<*>>(decodedJson.statuses.single())
    val cache = WriteCache()
    val size = ChangeResponse.Serializer.calculateObjectProtoBufLength(response, cache, context())
    val bytes = ByteArray(size)
    var index = 0
    ChangeResponse.Serializer.writeObjectProtoBuf(response, cache, { bytes[index++] = it }, context())
    index = 0
    val decodedProto = ChangeResponse(ChangeResponse.Serializer.readProtoBuf(size, { bytes[index++] }, context()))
    assertIs<ValidationFail<*>>(decodedProto.statuses.single())
}

/** Resolved replication keys initialize an absent map and advance subsequent local allocation. */
suspend fun assertAllocationReplayCreatesMissingMaps(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val explicitWithoutParent = store.execute(model.change(added.key.change(
        Change(model.ref { allocatedText at 1u } with "explicit"),
    )))
    assertTrue(explicitWithoutParent.statuses.single() is ServerFail<*> || explicitWithoutParent.statuses.single() is ValidationFail<*>)
    assertEquals(original, store.execute(model.get(added.key)).values.single().values)
    val replicatedVersion = added.version + 10uL
    val replay = store.processUpdate(UpdateResponse(model, ChangeUpdate(added.key, replicatedVersion, 0, listOf(
        Change(model.ref { allocatedText at 1u } with "replicated"),
    ))))
    assertIs<ChangeSuccess<ValueIntegrityRecord>>(assertIs<ChangeResponse<ValueIntegrityRecord>>(replay.result).statuses.single())
    val replicated = store.execute(model.get(added.key)).values.single()
    assertEquals(mapOf(1u to "replicated"), replicated.values { allocatedText })
    assertEquals(replicatedVersion, replicated.lastVersion)
    val local = assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(
        IncMapChange(model.ref { allocatedText }.change(addValues = listOf("local"))),
    ))).statuses.single())
    assertEquals(mapOf(1u to "replicated", 2u to "local"), store.execute(model.get(added.key)).values.single().values { allocatedText })
    if (store.keepAllVersions) {
        assertEquals(original, store.execute(model.get(added.key, toVersion = added.version)).values.single().values)
        assertEquals(replicated.values, store.execute(model.get(added.key, toVersion = replicatedVersion)).values.single().values)
        assertEquals(local.version, store.execute(model.get(added.key)).values.single().lastVersion)
    }
}

/** Index-only scalar type references must never replace the parent's tagged representation. */
suspend fun assertSimpleTypedReferenceWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        typed with T2(5)
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    for (change in listOf(
        Change(model.ref { typed simpleAtType T2 } with 6),
        Change(model.ref { typed simpleAtType T2 } with null),
    )) {
        val response = store.execute(model.change(added.key.change(Change(model.ref { label } with "must roll back"), change)))
        assertIs<ServerFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
    }
    assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(Change(model.ref { typed } with T2(6))))).statuses.single())
    assertEquals(T2(6), store.execute(model.get(added.key)).values.single().values { typed })
    if (store.keepAllVersions) assertEquals(original, store.execute(model.get(added.key, toVersion = added.version)).values.single().values)
}

/** The value stored at a set member qualifier must retain that qualifier's identity. */
suspend fun assertSetItemWriteIntegrity(store: IsDataStore) {
    val model = ValueIntegrityRecord
    val original = model.create {
        label with "original"
        text with "valid"
        entries with emptyMap<String, String>()
        members with setOf("original")
    }
    val added = assertIs<AddSuccess<ValueIntegrityRecord>>(store.execute(model.add(original)).statuses.single())
    val member = model.ref { members item "original" }
    for (change in listOf(
        Change(member with "changed"),
        Change(model.ref { members item "absent" } with "absent"),
    )) {
        val response = store.execute(model.change(added.key.change(Change(model.ref { label } with "must roll back"), change)))
        assertIs<ServerFail<ValueIntegrityRecord>>(response.statuses.single(), response.toString())
        val current = store.execute(model.get(added.key)).values.single()
        assertEquals(original, current.values)
        assertEquals(added.version, current.lastVersion)
    }
    val unchanged = assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(Change(member with "original")))).statuses.single())
    assertEquals(added.version, unchanged.version)
    assertIs<ChangeSuccess<ValueIntegrityRecord>>(store.execute(model.change(added.key.change(Change(member with null)))).statuses.single())
    assertEquals(emptySet(), store.execute(model.get(added.key)).values.single().values { members })
    if (store.keepAllVersions) assertEquals(original, store.execute(model.get(added.key, toVersion = added.version)).values.single().values)
}
