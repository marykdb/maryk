package maryk.datastore.test

import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private object SourceOwner : RootDataModel<SourceOwner>(name = "RewriteOwner") {
    val id by number(1u, type = UInt32, final = true)
    val code by string(2u, unique = true)
}

private object TargetOwner : RootDataModel<TargetOwner>(
    name = "RewriteOwner", version = Version(2), keyDefinition = { TargetOwner.id.ref() },
) {
    val id by number(1u, type = UInt32, final = true)
    val code by string(2u, unique = true)
}

private object SourceLink : RootDataModel<SourceLink>(name = "RewriteLink") {
    val owner by reference(1u, dataModel = { SourceOwner })
}

private object TargetLink : RootDataModel<TargetLink>(name = "RewriteLink", version = Version(2)) {
    val owner by reference(1u, dataModel = { TargetOwner })
}

/** App-managed copy into a fresh store with a complete old-to-new key map. */
suspend fun assertExplicitKeyAndReferenceMigration(
    open: suspend (name: String, models: Map<UInt, IsRootDataModel>) -> IsDataStore,
) {
    val source = open("source", mapOf(1u to SourceOwner, 2u to SourceLink))
    val targetModels = mapOf(1u to TargetOwner, 2u to TargetLink)
    suspend fun <DM : IsRootDataModel> restoreCreation(
        target: IsDataStore, model: DM, key: Key<DM>, revision: ULong, values: Values<DM>,
    ) {
        val result = target.processUpdate(UpdateResponse(model, AdditionUpdate(key, revision, revision, 0, false, values)))
        assertIs<AddSuccess<*>>(assertIs<AddResponse<*>>(result.result).statuses.single())
    }
    suspend fun <DM : IsRootDataModel> restoreChange(
        target: IsDataStore, model: DM, key: Key<DM>, revision: ULong, change: Change,
    ) {
        val result = target.processUpdate(UpdateResponse(model, ChangeUpdate(key, revision, 0, listOf(change))))
        assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(result.result).statuses.single())
    }
    try {
        val owners = listOf(7u to "shared", 11u to "other").map { (id, code) ->
            assertIs<AddSuccess<SourceOwner>>(source.execute(SourceOwner.add(SourceOwner.create {
                this.id with id
                this.code with code
            })).statuses.single())
        }
        val link = assertIs<AddSuccess<SourceLink>>(source.execute(SourceLink.add(
            SourceLink.create { owner with owners[0].key },
        )).statuses.single())
        val release = assertIs<ChangeSuccess<SourceOwner>>(source.execute(SourceOwner.change(
            owners[0].key.change(Change(SourceOwner.ref { code } with "released")),
        )).statuses.single())
        val claim = assertIs<ChangeSuccess<SourceOwner>>(source.execute(SourceOwner.change(
            owners[1].key.change(Change(SourceOwner.ref { code } with "shared")),
        )).statuses.single())
        val retarget = assertIs<ChangeSuccess<SourceLink>>(source.execute(SourceLink.change(
            link.key.change(Change(SourceLink.ref { owner } with owners[1].key)),
        )).statuses.single())

        val keyMap = source.execute(SourceOwner.scan(allowTableScan = true)).values.associate { row ->
            row.key to TargetOwner.key(TargetOwner.create { id with row.values { id }!!; code with row.values { code }!! })
        }
        require(keyMap.values.toSet().size == keyMap.size) { "Target key collision" }
        val newLink = TargetLink.key(link.key.bytes)
        assertNotEquals(owners[0].key.bytes.size, keyMap.getValue(owners[0].key).bytes.size)

        val target = open("target", targetModels)
        try {
            for (owner in owners) {
                val row = source.execute(SourceOwner.get(owner.key, toVersion = owner.version)).values.single()
                val values = TargetOwner.create { id with row.values { id }!!; code with row.values { code }!! }
                restoreCreation(target, TargetOwner, keyMap.getValue(owner.key), owner.version, values)
            }
            val oldLink = source.execute(SourceLink.get(link.key, toVersion = link.version)).values.single()
            restoreCreation(target, TargetLink, newLink, link.version, TargetLink.create {
                owner with keyMap.getValue(oldLink.values { owner }!!)
            })
            for ((index, revision) in listOf(release.version, claim.version).withIndex()) {
                val oldKey = owners[index].key
                val row = source.execute(SourceOwner.get(oldKey, toVersion = revision)).values.single()
                restoreChange(target, TargetOwner, keyMap.getValue(oldKey), revision, Change(TargetOwner.ref { code } with row.values { code }!!))
            }
            val finalLink = source.execute(SourceLink.get(link.key)).values.single()
            restoreChange(target, TargetLink, newLink, retarget.version,
                Change(TargetLink.ref { owner } with keyMap.getValue(finalLink.values { owner }!!)))
        } finally { target.close() }

        val reopened = open("target", targetModels)
        try {
            for (revision in listOf(link.version, release.version, claim.version, retarget.version, null)) {
                val old = source.execute(SourceLink.get(link.key, toVersion = revision)).values.single()
                val new = reopened.execute(TargetLink.get(newLink, toVersion = revision)).values.single()
                assertEquals(old.firstVersion, new.firstVersion)
                assertEquals(old.lastVersion, new.lastVersion)
                val sourceReference = old.values { owner }!!
                val targetReference = new.values { owner }!!
                assertEquals(keyMap.getValue(sourceReference), targetReference)
                assertEquals(source.execute(SourceOwner.get(sourceReference, toVersion = revision)).values.single().values { code },
                    reopened.execute(TargetOwner.get(targetReference, toVersion = revision)).values.single().values { code })
                val ownersAtCut = source.execute(SourceOwner.scan(
                    where = Equals(SourceOwner.ref { code } with "shared"), toVersion = revision,
                )).values.map { keyMap.getValue(it.key) }
                assertEquals(ownersAtCut, reopened.execute(TargetOwner.scan(
                    where = Equals(TargetOwner.ref { code } with "shared"), toVersion = revision,
                )).values.map { it.key })
            }
            val currentOwner = keyMap.getValue(owners[1].key)
            assertTrue(reopened.execute(TargetOwner.add(TargetOwner.create { id with 19u; code with "shared" }))
                .statuses.single() !is AddSuccess<*>)
            assertIs<ChangeSuccess<TargetOwner>>(reopened.execute(TargetOwner.change(
                currentOwner.change(Change(TargetOwner.ref { code } with "moved")),
            )).statuses.single())
            assertIs<AddSuccess<TargetOwner>>(reopened.execute(TargetOwner.add(
                TargetOwner.create { id with 19u; code with "shared" },
            )).statuses.single())
            assertEquals(currentOwner, reopened.execute(TargetLink.get(newLink)).values.single().values { owner })
        } finally { reopened.close() }
    } finally { source.close() }
}
