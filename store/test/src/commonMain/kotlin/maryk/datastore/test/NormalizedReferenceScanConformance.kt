package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.Not
import maryk.core.query.filters.Or
import maryk.core.query.filters.Prefix
import maryk.core.query.filters.RegEx
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

object NormalizedReferenceOwner : RootDataModel<NormalizedReferenceOwner>(
    indexes = { listOf(Normalize(NormalizedReferenceOwner.surname.ref())) },
) {
    val surname by string(1u)
    val target by reference(2u, dataModel = { LiveReferencedRecord })
}

val normalizedReferenceScanModels = mapOf(1u to NormalizedReferenceOwner, 2u to LiveReferencedRecord)

suspend fun assertNormalizedReferenceScan(store: IsDataStore) {
    val target = assertIs<AddSuccess<LiveReferencedRecord>>(
        store.execute(LiveReferencedRecord.add(LiveReferencedRecord.create { name with "José" })).statuses.single(),
    ).key
    val owner = assertIs<AddSuccess<NormalizedReferenceOwner>>(
        store.execute(NormalizedReferenceOwner.add(NormalizedReferenceOwner.create {
            surname with "García López"
            this.target with target
        })).statuses.single(),
    )

    val surname = NormalizedReferenceOwner.surname.ref()
    val targetName = NormalizedReferenceOwner.ref { this.target { name } }
    val surnameFilter = Equals(surname with "garcia lopez")
    val referenceFilter = Equals(targetName with "José")

    suspend fun scan(where: IsFilter, toVersion: ULong? = null) = store.execute(
        NormalizedReferenceOwner.scan(where = where, order = surname.ascending(), toVersion = toVersion),
    ).let { response ->
        assertContentEquals(
            NormalizedReferenceOwner.Meta.indexes!!.single().referenceStorageByteArray.bytes,
            assertIs<FetchByIndexScan>(response.dataFetchType).index,
        )
        response.values.map { it.key }
    }

    suspend fun getByTarget(where: IsFilter, toVersion: ULong? = null) = store.execute(
        NormalizedReferenceOwner.get(owner.key, where = where, toVersion = toVersion),
    ).values.map { it.key }

    val combined = And(surnameFilter, referenceFilter)
    val expected = listOf(owner.key)
    assertEquals(expected, scan(surnameFilter))
    assertEquals(expected, getByTarget(referenceFilter))
    assertEquals(expected, scan(combined))
    val garcia = RegEx(surname with Regex("garcia.*"))
    val jones = RegEx(surname with Regex("jones"))
    for (where in listOf(
        Equals(surname with "garcia lopez", targetName with "José"),
        Prefix(surname with "garcia", targetName with "Jos"),
        RegEx(surname with Regex("garcia.*"), targetName with Regex("José")),
        And(Or(jones, garcia), referenceFilter),
        And(Not(jones, Equals(targetName with "Ana")), referenceFilter),
    )) {
        assertEquals(expected, scan(where))
    }
    assertEquals(emptyList(), scan(And(jones, referenceFilter)))
    assertEquals(emptyList(), scan(And(surnameFilter, Equals(targetName with "Jose"))))

    val changed = assertIs<ChangeSuccess<LiveReferencedRecord>>(
        store.execute(LiveReferencedRecord.change(
            target.change(Change(LiveReferencedRecord.name.ref() with "Ana")),
        )).statuses.single(),
    )
    val after = Equals(targetName with "Ana")
    assertEquals(emptyList(), getByTarget(referenceFilter))
    assertEquals(expected, getByTarget(after))
    assertEquals(emptyList(), scan(combined))
    assertEquals(expected, scan(And(surnameFilter, after)))
    if (store.keepAllVersions) {
        assertEquals(expected, getByTarget(referenceFilter, owner.version))
        assertEquals(emptyList(), getByTarget(referenceFilter, changed.version))
        assertEquals(expected, scan(combined, owner.version))
        assertEquals(emptyList(), scan(combined, changed.version))
        assertEquals(expected, scan(And(surnameFilter, after), changed.version))
    }
}
