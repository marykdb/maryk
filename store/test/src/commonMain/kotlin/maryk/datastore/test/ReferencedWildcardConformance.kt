package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.ListAnyValuePropertyReference
import maryk.core.properties.types.invoke
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Exists
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.referencedFilterModels
import maryk.test.models.SimpleMarykTypeEnum
import kotlin.test.assertEquals
import kotlin.test.assertIs

private object ReferencedWildcardItem : DataModel<ReferencedWildcardItem>() {
    val value by string(1u)
}

private object ReferencedWildcardTarget : RootDataModel<ReferencedWildcardTarget>() {
    val items by list(1u, valueDefinition = EmbeddedValuesDefinition(dataModel = { ReferencedWildcardItem }))
    val multi by multiType(2u, typeEnum = SimpleMarykTypeEnum, required = false, typeIsFinal = false)
}

private object ReferencedWildcardOwner : RootDataModel<ReferencedWildcardOwner>() {
    val target by reference(1u, dataModel = { ReferencedWildcardTarget })
    val label by string(2u, required = false)
}

val referencedWildcardModels: Map<UInt, IsRootDataModel> = mapOf(1u to ReferencedWildcardOwner, 2u to ReferencedWildcardTarget)

suspend fun assertReferencedScalarDiscriminatorUsesTheSelectedRevision(store: IsDataStore) = withContext(Dispatchers.Default) {
    val owner = ReferencedWildcardOwner
    val target = ReferencedWildcardTarget
    val firstType = SimpleMarykTypeEnum.S1
    val secondType = SimpleMarykTypeEnum.S2
    val targetKey = assertIs<AddSuccess<ReferencedWildcardTarget>>(store.execute(target.add(target.create {
        items with emptyList()
        multi with firstType("first branch")
    })).statuses.single()).key
    val added = assertIs<AddSuccess<ReferencedWildcardOwner>>(store.execute(owner.add(owner.create {
        this.target with targetKey
        label with "owner"
    })).statuses.single())

    val direct = target.get(targetKey, where = Equals(target.ref { multi::typeRef } with firstType))
    val select = owner.graph { listOf(label) }
    val filter = Equals(owner.ref { this.target { multi::typeRef } } with firstType)
    val get = owner.get(added.key, select = select, where = filter)
    val scan = owner.scan(select = select, where = filter, allowTableScan = true)
    assertEquals(listOf(targetKey), store.execute(direct).values.map { it.key }, "direct discriminator")
    val initialRow = store.execute(get).values.single()
    assertEquals(owner.create { label with "owner" }, initialRow.values)
    assertEquals(listOf(initialRow), store.execute(scan).values)

    val events = Channel<IsUpdateResponse<ReferencedWildcardOwner>>(2)
    val listener = launch { store.executeFlow(get).collect(events::send) }
    try {
        val initial = assertIs<InitialValuesUpdate<ReferencedWildcardOwner>>(withTimeout(10_000) { events.receive() })
        assertEquals(listOf(initialRow), initial.values)

        val changed = assertIs<ChangeSuccess<ReferencedWildcardTarget>>(store.execute(target.change(
            targetKey.change(Change(target.ref { multi } with secondType(7.toShort()))),
        )).statuses.single())
        assertEquals(RemovalUpdate(added.key, changed.version, NotInRange), withTimeout(10_000) { events.receive() })
        assertEquals(emptyList(), store.execute(direct).values)
        assertEquals(emptyList(), store.execute(get).values)
        assertEquals(emptyList(), store.execute(scan).values)
        assertEquals(listOf(initialRow), store.execute(owner.get(
            added.key, select = select, where = filter, toVersion = added.version,
        )).values)
        assertEquals(listOf(initialRow), store.execute(owner.scan(
            select = select, where = filter, toVersion = added.version, allowTableScan = true,
        )).values)
    } finally {
        listener.cancel()
    }
}

suspend fun assertDecodedWildcardTracksReferencedModelChanges(store: IsDataStore) = withContext(Dispatchers.Default) {
    val owner = ReferencedWildcardOwner
    val target = ReferencedWildcardTarget
    val item = ReferencedWildcardItem.create { value with "present" }
    val targetKey = assertIs<AddSuccess<ReferencedWildcardTarget>>(
        store.execute(target.add(target.create { items with listOf(item) })).statuses.single(),
    ).key
    val ownerKey = assertIs<AddSuccess<ReferencedWildcardOwner>>(
        store.execute(owner.add(owner.create { this.target with targetKey })).statuses.single(),
    ).key

    fun reference(path: String): IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *> {
        @Suppress("UNCHECKED_CAST")
        return owner.getPropertyReferenceByName(path) as IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *>
    }
    fun context() = RequestContext(DefinitionsContext(), owner)
    val filter = Exists(reference("target.items.*.value"))
    val cache = WriteCache()
    val bytes = ByteArray(Exists.Serializer.calculateObjectProtoBufLength(filter, cache, context()))
    var offset = 0
    Exists.Serializer.writeObjectProtoBuf(filter, cache, { bytes[offset++] = it }, context())
    offset = 0
    val decoded = Exists(Exists.Serializer.readProtoBuf(bytes.size, { bytes[offset++] }, context()))
    assertIs<ListAnyValuePropertyReference<*>>(decoded.references.single())

    val request = owner.get(ownerKey, where = decoded)
    val exact = owner.get(ownerKey, where = Exists(reference("target.items.@0.value")))
    val bare = owner.get(ownerKey, where = Exists(owner.ref { this.target }))
    assertEquals(setOf(target), request.referencedFilterModels())
    assertEquals(setOf(target), exact.referencedFilterModels())
    assertEquals(emptySet(), bare.referencedFilterModels())

    val events = Channel<IsUpdateResponse<ReferencedWildcardOwner>>(2)
    val listener = launch { store.executeFlow(request).collect(events::send) }
    try {
        val initial = assertIs<InitialValuesUpdate<ReferencedWildcardOwner>>(withTimeout(10_000) { events.receive() })
        assertEquals(listOf(ownerKey), initial.values.map { it.key })

        val change = assertIs<ChangeSuccess<ReferencedWildcardTarget>>(store.execute(target.change(
            targetKey.change(Change(target.ref { items } with emptyList())),
        )).statuses.single())
        assertEquals(RemovalUpdate(ownerKey, change.version, NotInRange), withTimeout(10_000) { events.receive() })
        assertEquals(emptyList(), store.execute(request).values)
        assertEquals(emptyList(), store.execute(exact).values)
        assertEquals(listOf(ownerKey), store.execute(bare).values.map { it.key })
    } finally {
        listener.cancel()
    }
}
