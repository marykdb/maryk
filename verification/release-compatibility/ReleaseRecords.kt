package maryk.releasecompat

import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationContext
import maryk.core.models.migration.MigrationOutcome
import maryk.core.models.migration.MigrationPhase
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
import kotlin.test.assertNotNull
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

internal object PhasedUpgrade : ReleaseRecord<PhasedUpgrade>(Version(2), {
    listOf(PhasedUpgrade.rank.ref(), PhasedUpgrade.label.ref())
})

internal class PhasedMigration(phase: String, private val interrupt: suspend (String) -> Nothing) {
    private val parts = phase.split('-')
    val action = parts[1]
    private val first = parts.getOrNull(2)?.let { name ->
        MigrationPhase.entries.single { it.name.equals(name, ignoreCase = true) }
    }
    private var next = first ?: MigrationPhase.Expand

    fun <T> configuration(): MigrationConfiguration<T> = MigrationConfiguration(
        migrationExpandHandler = { visit(MigrationPhase.Expand, it) },
        migrationHandler = { visit(MigrationPhase.Backfill, it) },
        migrationVerifyHandler = { visit(MigrationPhase.Verify, it) },
        migrationContractHandler = { visit(MigrationPhase.Contract, it) },
    )

    private suspend fun visit(phase: MigrationPhase, context: MigrationContext<*>): MigrationOutcome {
        check(action != "reopen") { "Published schema unexpectedly entered $phase" }
        assertEquals(next, phase, "Migration did not start or progress at the expected durable phase")
        if (phase == first) {
            assertEquals(phase, assertNotNull(context.previousState).phase)
            assertTrue(context.attempt > 1u, "Interrupted phase must resume from its persisted attempt")
        }
        if (action.equals(phase.name, ignoreCase = true)) interrupt(phase.name.lowercase())
        if (phase != MigrationPhase.Contract) next = MigrationPhase.entries[phase.ordinal + 1]
        return MigrationOutcome.Success
    }
}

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

internal suspend fun <DM : ReleaseRecord<DM>> verifyCurrentState(
    store: IsDataStore,
    model: DM,
    revisions: Revisions,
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
    val rankOrder = model.rank.ref().ascending()
    val present = store.execute(model.scan(order = rankOrder))
    assertIs<FetchByIndexScan>(present.dataFetchType)
    assertEquals(listOf(second, first), present.values.map { it.key })
}

internal suspend fun <DM : ReleaseRecord<DM>> verify(
    store: IsDataStore,
    model: DM,
    revisions: Revisions,
    newIndex: Boolean,
    nextAllocation: ULong? = null,
) {
    verifyCurrentState(store, model, revisions, nextAllocation)
    val first = model.key(firstKey.bytes)
    val second = model.key(secondKey.bytes)
    val deleted = model.key(deletedKey.bytes)
    val rankOrder = model.rank.ref().ascending()
    val history = store.execute(model.getChanges(first, maxVersions = 10u)).changes.single().changes
    assertEquals(listOfNotNull(revisions.added, revisions.allocated, revisions.updated, nextAllocation), history.map { it.version })
    val past = store.execute(model.get(first, toVersion = revisions.allocated)).values.single()
    assertEquals("a", past.values { rank })
    assertEquals(mapOf(1u to "retained", 2u to "removed"), past.values { entries })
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

internal suspend fun <DM : ReleaseRecord<DM>> allocateAfterUpgrade(store: IsDataStore, model: DM): ULong {
    val key = model.key(firstKey.bytes)
    return assertIs<ChangeSuccess<*>>(store.execute(model.change(key.change(
        IncMapChange(model.entries.ref().change(addValues = listOf("after upgrade"))),
    ))).statuses.single()).version
}
