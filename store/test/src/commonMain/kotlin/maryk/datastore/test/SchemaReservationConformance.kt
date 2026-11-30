package maryk.datastore.test

import maryk.core.exceptions.StorageException
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Version
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Exists
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object ObsoleteReferenceTarget : RootDataModel<ObsoleteReferenceTarget>(name = "ReferenceSchemaTarget") {
    val payload by flexBytes(1u)
}

private object CurrentReferenceTarget : RootDataModel<CurrentReferenceTarget>(name = "ReferenceSchemaTarget") {
    val payload by string(1u)
}

private object ObsoleteReferenceOwner : RootDataModel<ObsoleteReferenceOwner>() {
    val target by reference(1u, dataModel = { ObsoleteReferenceTarget })
}

private object CurrentReferenceOwner : RootDataModel<CurrentReferenceOwner>() {
    val target by reference(1u, dataModel = { CurrentReferenceTarget })
}

/** A key can be stored without resolving its target. A dereference must use the registered definition. */
suspend fun assertReferenceReadsUseRegisteredSchema(open: suspend (Map<UInt, IsRootDataModel>) -> IsDataStore) {
    val store = open(mapOf(1u to CurrentReferenceTarget, 2u to ObsoleteReferenceOwner, 3u to CurrentReferenceOwner))
    try {
        val payload = "bytes that also decode as UTF-8"
        val target = CurrentReferenceTarget
        val targetKey = assertIs<AddSuccess<CurrentReferenceTarget>>(store.execute(target.add(target.create {
            this.payload with payload
        })).statuses.single()).key
        val obsolete = ObsoleteReferenceOwner
        val obsoleteKey = assertIs<AddSuccess<ObsoleteReferenceOwner>>(store.execute(obsolete.add(obsolete.create {
            this.target with ObsoleteReferenceTarget.key(targetKey.bytes)
        })).statuses.single()).key
        val current = CurrentReferenceOwner
        val currentKey = assertIs<AddSuccess<CurrentReferenceOwner>>(store.execute(current.add(current.create {
            this.target with targetKey
        })).statuses.single()).key

        val matching = Equals(current.ref { this.target { this.payload } } with payload)
        assertEquals(currentKey, store.execute(current.get(currentKey, where = matching)).values.single().key)
        assertEquals(obsoleteKey, store.execute(obsolete.get(obsoleteKey)).values.single().key)

        val wrongReference = obsolete.ref { this.target { this.payload } }
        val incompatible = Equals(wrongReference with Bytes(payload.encodeToByteArray()))
        assertFailsWith<StorageException> { store.execute(obsolete.get(obsoleteKey, where = incompatible)) }
        assertFailsWith<StorageException> { store.execute(obsolete.scan(where = Exists(wrongReference), allowTableScan = true)) }
    } finally {
        store.close()
    }
}

private object OriginalChild : DataModel<OriginalChild>({ DataModelDefinition("SchemaReservationChild") }) {
    val retained by string(1u)
    val retired by string(2u)
}

private object RevisedChild : DataModel<RevisedChild>({
    DataModelDefinition("SchemaReservationChild", reservedIndices = listOf(2u), reservedNames = listOf("retired"))
}) {
    val retained by string(1u)
    val added by string(3u, required = false, default = "embedded default")
}

private object ConflictingChild : DataModel<ConflictingChild>({
    DataModelDefinition("SchemaReservationChild", reservedIndices = listOf(2u), reservedNames = listOf("retired"))
}) {
    val retained by string(1u)
    val replacement by string(2u, required = false)
}

private object OtherChild : DataModel<OtherChild>() {
    val value by string(2u)
}

private object OriginalParent : RootDataModel<OriginalParent>(name = "SchemaReservationParent") {
    val child by embed(1u, dataModel = { OriginalChild })
    val sibling by embed(2u, dataModel = { OtherChild })
}

private object RevisedParent : RootDataModel<RevisedParent>(name = "SchemaReservationParent") {
    val child by embed(1u, dataModel = { RevisedChild })
    val sibling by embed(2u, dataModel = { OtherChild })
}

private object ConflictingParent : RootDataModel<ConflictingParent>(name = "SchemaReservationParent") {
    val child by embed(1u, dataModel = { ConflictingChild })
    val sibling by embed(2u, dataModel = { OtherChild })
}

suspend fun assertEmbeddedReservationsArePublished(open: suspend (IsRootDataModel) -> IsDataStore) {
    val original = open(OriginalParent)
    val (created, changed) = try {
        val values = OriginalParent.create {
            child with OriginalChild.create { retained with "survives"; retired with "retired value" }
            sibling with OtherChild.create { value with "sibling" }
        }
        val added = assertIs<AddSuccess<OriginalParent>>(original.execute(OriginalParent.add(values)).statuses.single())
        val change = assertIs<ChangeSuccess<OriginalParent>>(original.execute(OriginalParent.change(added.key.change(
            Change(
                OriginalChild.ref(OriginalParent.child.ref()) { retired } with "hidden edit",
                OriginalChild.ref(OriginalParent.child.ref()) { retained } with "surviving edit",
                OtherChild.ref(OriginalParent.sibling.ref()) { value } with "sibling edit",
            )
        ))).statuses.single())
        added to change.version
    } finally {
        original.close()
    }

    repeat(2) {
        val revised = open(RevisedParent)
        try {
            val key = RevisedParent.key(created.key.bytes)
            val select = RevisedParent.graph { listOf(child, sibling) }
            for (version in listOf(created.version, changed, null)) {
                val row = revised.execute(RevisedParent.get(key, toVersion = version, select = select)).values.single()
                val expected = if (version == created.version) "survives" else "surviving edit"
                val child = row.values { child }
                assertEquals(RevisedChild.create(setDefaults = false) { retained with expected }, child)
                assertNull(child?.original(RevisedChild.added.index))
                assertEquals("embedded default", child?.invoke { added })
                val expectedSibling = if (version == created.version) "sibling" else "sibling edit"
                assertEquals(OtherChild.create { value with expectedSibling }, row.values { sibling })
                assertEquals(version ?: changed, row.lastVersion)
            }
            val history = revised.execute(RevisedParent.getChanges(key, fromVersion = changed, toVersion = changed))
            val retained = RevisedChild.ref(RevisedParent.child.ref()) { retained }
            val sibling = OtherChild.ref(RevisedParent.sibling.ref()) { value }
            assertEquals(listOf(Change(retained with "surviving edit", sibling with "sibling edit")),
                history.changes.single().changes.single().changes)
        } finally {
            revised.close()
        }
    }

    val failure = assertFails { open(OriginalParent).close() }
    assertTrue(failure.message.orEmpty().contains("Previously reserved property index 2"))
    val conflict = assertFails { open(ConflictingParent).close() }
    assertTrue(conflict.message.orEmpty().contains("2 defined in option replacement while it is reserved"))
}

private object OriginalSchema : RootDataModel<OriginalSchema>(name = "SchemaReservationRecord") {
    val retained by string(1u)
    val retired by string(2u, alternativeNames = setOf("legacyField"))
}

private object RevisedSchema : RootDataModel<RevisedSchema>(
    name = "SchemaReservationRecord",
    version = Version(1, 1),
    reservedIndices = listOf(2u),
    reservedNames = listOf("retired", "legacyField"),
) {
    val retained by string(1u)
    val added by string(3u, required = false, default = "new default")
}

private object ReusesRetiredIndex : RootDataModel<ReusesRetiredIndex>(
    name = "SchemaReservationRecord",
    version = Version(1, 2),
    reservedNames = listOf("retired", "legacyField"),
) {
    val retained by string(1u)
    val replacement by string(2u, required = false)
    val added by string(3u, required = false, default = "new default")
}

suspend fun assertSchemaReservationPreservesStoredValues(open: suspend (IsRootDataModel) -> IsDataStore) {
    val original = open(OriginalSchema)
    val (created, retiredOnly, mixed) = try {
        val added = assertIs<AddSuccess<OriginalSchema>>(original.execute(OriginalSchema.add(OriginalSchema.create {
            retained with "retained value"
            retired with "old field value"
        })).statuses.single())
        val retired = assertIs<ChangeSuccess<OriginalSchema>>(original.execute(
            OriginalSchema.change(added.key.change(Change(OriginalSchema.retired.ref() with "retired only"))),
        ).statuses.single())
        val both = assertIs<ChangeSuccess<OriginalSchema>>(original.execute(
            OriginalSchema.change(added.key.change(Change(
                OriginalSchema.retired.ref() with "retired mixed",
                OriginalSchema.retained.ref() with "retained mixed",
            ))),
        ).statuses.single())
        Triple(added, retired.version, both.version)
    } finally {
        original.close()
    }

    val key = RevisedSchema.key(created.key.bytes)
    val revised = open(RevisedSchema)
    try {
        val projection = RevisedSchema.graph { listOf(retained, added) }
        for (selection in listOf(null, projection)) {
            for (version in listOf(null, created.version, retiredOnly)) {
                val row = revised.execute(RevisedSchema.get(key, toVersion = version, select = selection)).values.single()
                assertEquals(if (version == null) "retained mixed" else "retained value", row.values.original { retained })
                assertNull(row.values.original { added })
                assertEquals("new default", row.values { added })
                assertEquals(version ?: mixed, row.lastVersion)
            }
        }
        val metadataOnly = revised.execute(RevisedSchema.get(
            key, toVersion = retiredOnly, select = RevisedSchema.graph { emptyList() },
        )).values.single()
        assertEquals(0, metadataOnly.values.size)
        assertEquals(retiredOnly, metadataOnly.lastVersion)

        val history = revised.execute(RevisedSchema.getChanges(key, toVersion = created.version, maxVersions = 10u))
        val recorded = history.changes.single().changes.single()
        assertEquals(created.version, recorded.version)
        val assignments = recorded.changes.filterIsInstance<Change>().single().referenceValuePairs
        assertEquals(listOf(RevisedSchema.retained.ref()), assignments.map { it.reference })
        val mixedHistory = revised.execute(RevisedSchema.getChanges(key, fromVersion = mixed, toVersion = mixed))
        val mixedRevision = mixedHistory.changes.single().changes.single()
        assertEquals(mixed, mixedRevision.version)
        assertEquals(listOf(Change(RevisedSchema.retained.ref() with "retained mixed")), mixedRevision.changes)

        val opening = revised.execute(RevisedSchema.getUpdates(key, toVersion = created.version))
        val snapshot = opening.updates.filterIsInstance<AdditionUpdate<RevisedSchema>>().single()
        assertEquals("retained value", snapshot.values.original { retained })
        assertNull(snapshot.values.original { added })
        assertIs<ChangeSuccess<RevisedSchema>>(revised.execute(
            RevisedSchema.change(key.change(Change(RevisedSchema.retained.ref() with "updated"))),
        ).statuses.single())
        val fresh = assertIs<AddSuccess<RevisedSchema>>(
            revised.execute(RevisedSchema.add(RevisedSchema.create { retained with "fresh" })).statuses.single(),
        )
        assertEquals("new default", revised.execute(RevisedSchema.get(fresh.key)).values.single().values.original { added })
    } finally {
        revised.close()
    }

    val failure = assertFails {
        open(ReusesRetiredIndex).close()
    }
    assertTrue(failure.message.orEmpty().contains("Previously reserved property index 2"))

    val reopened = open(RevisedSchema)
    try {
        val row = reopened.execute(RevisedSchema.get(key, toVersion = created.version)).values.single()
        assertEquals("retained value", row.values.original { retained })
        assertNull(row.values.original { added })
        assertEquals(created.version, row.lastVersion)
    } finally {
        reopened.close()
    }
}
