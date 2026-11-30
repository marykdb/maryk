package maryk.releasecompat

import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal abstract class ReleaseRecord<DM : ReleaseRecord<DM>>(
    version: Version,
    indexes: () -> List<IsIndexable>,
) : RootDataModel<DM>(name = "ReleaseCompatibilityRecord", version = version, indexes = indexes) {
    val rank by string(1u)
    val label by string(2u)
    val entries by incrementingMap(3u, keyNumberDescriptor = UInt32, valueDefinition = StringDefinition())
}

internal object Original : ReleaseRecord<Original>(Version(1), { listOf(Original.rank.ref()) })
internal object Upgraded : ReleaseRecord<Upgraded>(Version(1, 1), {
    listOf(Upgraded.rank.ref(), Upgraded.label.ref())
})

internal val firstKey = Original.key(ByteArray(16) { 1 })
internal val secondKey = Original.key(ByteArray(16) { 2 })
private val deletedKey = Original.key(ByteArray(16) { 3 })

internal data class Revisions(
    val added: ULong,
    val allocated: ULong,
    val updated: ULong,
    val deleted: ULong,
) {
    fun encode() = listOf(added, allocated, updated, deleted).joinToString(",")

    companion object {
        fun decode(text: String): Revisions {
            val (added, allocated, updated, deleted) = text.trim().split(",").map { it.toULong() }
            return Revisions(added, allocated, updated, deleted)
        }
    }
}

internal suspend fun seed(store: IsDataStore): Revisions {
    val added = store.execute(Original.add(
        firstKey to Original.create { rank with "a"; label with "x"; entries with emptyMap() },
        secondKey to Original.create { rank with "b"; label with "y"; entries with emptyMap() },
        deletedKey to Original.create { rank with "c"; label with "z"; entries with emptyMap() },
    )).statuses.map { assertIs<AddSuccess<Original>>(it) }.first().version
    val ref = Original.entries.ref()
    val allocated = assertIs<ChangeSuccess<Original>>(store.execute(Original.change(firstKey.change(
        IncMapChange(ref.change(addValues = listOf("retained", "removed"))),
    ))).statuses.single()).version
    assertEquals(mapOf(1u to "retained", 2u to "removed"), store.execute(Original.get(firstKey)).values.single().values { entries })
    val updated = assertIs<ChangeSuccess<Original>>(store.execute(Original.change(firstKey.change(
        Change(ref with mapOf(1u to "retained"), Original.rank.ref() with "d"),
    ))).statuses.single()).version
    val deleted = assertIs<DeleteSuccess<Original>>(store.execute(Original.delete(deletedKey, hardDelete = false)).statuses.single()).version
    assertTrue(added < allocated && allocated < updated && updated < deleted)
    return Revisions(added, allocated, updated, deleted)
}

internal suspend fun <DM : ReleaseRecord<DM>> verify(
    store: IsDataStore,
    model: DM,
    revisions: Revisions,
    newIndex: Boolean,
    nextAllocation: ULong? = null,
) {
    val first = model.key(firstKey.bytes)
    val second = model.key(secondKey.bytes)
    val deleted = model.key(deletedKey.bytes)
    val live = store.execute(model.get(first, second))
    val current = live.values.single { it.key == first }
    val other = live.values.single { it.key == second }
    assertEquals("d", current.values { rank })
    assertEquals("x", current.values { label })
    val expectedEntries = mapOf(1u to "retained") + if (nextAllocation == null) emptyMap() else mapOf(3u to "after upgrade")
    assertEquals(expectedEntries, current.values { entries })
    assertEquals(revisions.added, current.firstVersion)
    assertEquals(nextAllocation ?: revisions.updated, current.lastVersion)
    assertFalse(current.isDeleted)
    assertEquals("b", other.values { rank })
    assertEquals("y", other.values { label })
    assertEquals(emptyMap(), other.values { entries })
    assertEquals(emptyList(), store.execute(model.get(deleted)).values)
    val tombstone = store.execute(model.get(deleted, filterSoftDeleted = false)).values.single()
    assertTrue(tombstone.isDeleted)
    assertEquals(revisions.deleted, tombstone.lastVersion)
    assertEquals("z", tombstone.values { label })
    val history = store.execute(model.getChanges(first, maxVersions = 10u)).changes.single().changes
    assertEquals(listOfNotNull(revisions.added, revisions.allocated, revisions.updated, nextAllocation), history.map { it.version })
    val past = store.execute(model.get(first, toVersion = revisions.allocated)).values.single()
    assertEquals("a", past.values { rank })
    assertEquals(mapOf(1u to "retained", 2u to "removed"), past.values { entries })
    val rankOrder = model.rank.ref().ascending()
    val present = store.execute(model.scan(order = rankOrder))
    assertIs<FetchByIndexScan>(present.dataFetchType)
    assertEquals(listOf(second, first), present.values.map { it.key })
    val historical = store.execute(model.scan(order = rankOrder, toVersion = revisions.allocated))
    assertIs<FetchByIndexScan>(historical.dataFetchType)
    assertEquals(listOf(first, second, deleted), historical.values.map { it.key })
    assertEquals(past, historical.values.first())
    if (newIndex) {
        val labelOrder = model.label.ref().ascending()
        val byLabel = store.execute(model.scan(order = labelOrder))
        assertIs<FetchByIndexScan>(byLabel.dataFetchType)
        assertEquals(listOf(first, second), byLabel.values.map { it.key })
        val pastByLabel = store.execute(model.scan(order = labelOrder, toVersion = revisions.allocated))
        assertIs<FetchByIndexScan>(pastByLabel.dataFetchType)
        assertEquals(listOf(first, second, deleted), pastByLabel.values.map { it.key })
        assertEquals(past, pastByLabel.values.first())
    }
}

internal suspend fun allocateAfterUpgrade(store: IsDataStore): ULong {
    val key = Upgraded.key(firstKey.bytes)
    return assertIs<ChangeSuccess<Upgraded>>(store.execute(Upgraded.change(key.change(
        IncMapChange(Upgraded.entries.ref().change(addValues = listOf("after upgrade"))),
    ))).statuses.single()).version
}
