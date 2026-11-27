package maryk.datastore.test

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.HistoryBackupAllocationSource
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.restore
import maryk.test.models.SimpleMarykModel
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

val atomicRestoreModels: Map<UInt, IsRootDataModel> = mapOf(1u to UniqueModel, 2u to SimpleMarykModel)
val allocationOnlyRestoreModels = atomicRestoreModels + (3u to StateAllocationRecord)

class AtomicRestoreBackup : DataStoreBackupReader, DataStoreBackupWriter {
    override lateinit var manifest: DataStoreBackupManifest
    val chunks = mutableListOf<DataStoreBackupChunk>()
    override suspend fun begin(manifest: DataStoreBackupManifest) { this.manifest = manifest }
    override suspend fun write(chunk: DataStoreBackupChunk) { chunks += chunk }
    override suspend fun complete() = Unit
    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) { chunks.forEach { consumer(it) } }
}

/** Runs against each backend; receiver/owner key order and chunk size cannot change replay semantics. */
suspend fun checkAtomicRestore(source: IsDataStore, target: IsDataStore, receiverFirst: Boolean, batchSize: UInt) {
    val owner = UniqueModel.key(ByteArray(16) { if (it == 15) (if (receiverFirst) 2 else 1).toByte() else 0 })
    val receiver = UniqueModel.key(ByteArray(16) { if (it == 15) (if (receiverFirst) 1 else 2).toByte() else 0 })
    source.execute(UniqueModel.add(owner to UniqueModel.create { email with "transfer@test.com" }))
    val atomic = source.executeAtomic(AtomicRequest("restore-transfer",
        UniqueModel.change(owner.change(Change(UniqueModel.ref { email } with "released@test.com"))),
        UniqueModel.add(receiver to UniqueModel.create { email with "transfer@test.com" }),
        SimpleMarykModel.add(SimpleMarykModel.create { value with "ha same atomic version" }),
    ))
    assertEquals(AtomicStatus.Committed, atomic.status)
    val version = source.execute(UniqueModel.get(receiver)).values.single().lastVersion
    val backup = AtomicRestoreBackup()
    source.backup(backup, snapshotVersion = version + 1uL, batchSize = batchSize)
    assertEquals(3uL, target.restore(backup).records)
    for (key in listOf(owner, receiver)) {
        assertEquals(source.execute(UniqueModel.getChanges(key)).changes, target.execute(UniqueModel.getChanges(key)).changes)
    }
    for (atVersion in listOf(null, version, version - 1uL)) {
        val actual = target.execute(UniqueModel.scan(where = Equals(UniqueModel.ref { email } with "transfer@test.com"), toVersion = atVersion))
        assertEquals(listOf(if (atVersion == version - 1uL) owner else receiver), actual.values.map { it.key })
    }
    assertEquals(1, target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
}

/** A repeated-key source transaction can swap values, so sorting dependencies alone is insufficient. */
suspend fun checkAtomicRestoreSwap(source: IsDataStore, target: IsDataStore) {
    val first = UniqueModel.key(ByteArray(16) { if (it == 15) 1 else 0 })
    val second = UniqueModel.key(ByteArray(16) { if (it == 15) 2 else 0 })
    source.execute(UniqueModel.add(first to UniqueModel.create { email with "a@test.com" }, second to UniqueModel.create { email with "b@test.com" }))
    val transaction = source.beginTransaction()
    transaction.execute(UniqueModel.change(first.change(Change(UniqueModel.ref { email } with "temporary@test.com"))))
    transaction.execute(UniqueModel.change(second.change(Change(UniqueModel.ref { email } with "a@test.com"))))
    transaction.execute(UniqueModel.change(first.change(Change(UniqueModel.ref { email } with "b@test.com"))))
    assertEquals(TransactionStatus.Committed, transaction.commit().status)
    val backup = AtomicRestoreBackup()
    source.backup(backup, snapshotVersion = source.execute(UniqueModel.get(first)).values.single().lastVersion + 1uL, batchSize = 1u)
    target.restore(backup)
    assertEquals("b@test.com", target.execute(UniqueModel.get(first)).values.single().values { email })
    assertEquals("a@test.com", target.execute(UniqueModel.get(second)).values.single().values { email })
    for (key in listOf(first, second)) assertEquals(source.execute(UniqueModel.getChanges(key)).changes, target.execute(UniqueModel.getChanges(key)).changes)
}

/** A malformed group's first record must not be published when a later record conflicts. */
suspend fun checkInvalidAtomicRestore(source: IsDataStore, target: IsDataStore) {
    source.execute(UniqueModel.add(UniqueModel.create { email with "a@test.com" }, UniqueModel.create { email with "b@test.com" }))
    val backup = AtomicRestoreBackup()
    source.backup(backup, snapshotVersion = source.execute(UniqueModel.scan(allowTableScan = true)).values.maxOf { it.lastVersion } + 1uL)
    val duplicate = backup.chunks.single().records.map { record ->
        record.copy(changes = record.changes.map { version -> version.copy(changes = version.changes.map {
            if (it is Change) Change(UniqueModel.ref { email } with "duplicate@test.com") else it
        }) })
    }
    backup.chunks[0] = backup.chunks.single().copy(records = duplicate)
    assertFails { target.restore(backup) }
    assertTrue(target.execute(UniqueModel.scan(allowTableScan = true)).values.isEmpty())
}

/** A rejected revision leaves the earlier prefix intact and can be retried after repair. */
suspend fun checkCrossModelRestoreFailureAndRetry(source: IsDataStore, target: IsDataStore) {
    val earlier = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(
        SimpleMarykModel.add(SimpleMarykModel.create { value with "ha earlier" })
    ).statuses.single())
    val committed = source.executeAtomic(AtomicRequest(
        "restore-multi-model-revision",
        SimpleMarykModel.add(SimpleMarykModel.create { value with "ha shared revision" }),
        UniqueModel.add(UniqueModel.create { email with "first@test.com" }),
        UniqueModel.add(UniqueModel.create { email with "second@test.com" }),
    ))
    assertEquals(AtomicStatus.Committed, committed.status)
    val revision = source.execute(UniqueModel.scan(allowTableScan = true)).values.map { it.lastVersion }.distinct().single()
    val backup = AtomicRestoreBackup()
    source.backup(backup, snapshotVersion = revision + 1uL, batchSize = 1u)
    val valid = backup.chunks.sortedBy { it.modelName != SimpleMarykModel.Meta.name }
    backup.chunks.clear()
    backup.chunks += valid.map { chunk ->
        if (chunk.modelName != UniqueModel.Meta.name) chunk else chunk.copy(records = chunk.records.map { record ->
            record.copy(changes = record.changes.map { version ->
                version.copy(changes = version.changes.map { change ->
                    if (change is Change) Change(UniqueModel.ref { email } with "duplicate@test.com") else change
                })
            })
        })
    }

    assertFails { target.restore(backup) }
    assertEquals(listOf(earlier.key), target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.map { it.key })
    assertTrue(target.execute(UniqueModel.scan(allowTableScan = true)).values.isEmpty())

    backup.chunks.clear()
    backup.chunks += valid
    assertEquals(4uL, target.restore(backup, requireEmpty = false).records)
    for (cut in listOf(revision - 1uL, revision)) {
        val simple = SimpleMarykModel.scan(allowTableScan = true, toVersion = cut)
        val unique = UniqueModel.scan(allowTableScan = true, toVersion = cut)
        assertEquals(source.execute(simple).values, target.execute(simple).values)
        assertEquals(source.execute(unique).values, target.execute(unique).values)
    }
    val earlierHistory = SimpleMarykModel.getChanges(earlier.key)
    assertEquals(source.execute(earlierHistory).changes, target.execute(earlierHistory).changes)
}


/** An allocation-only event belongs to the same atomic group as visible changes in other models. */
suspend fun checkAllocationOnlyRestoreGroup(source: IsDataStore, target: IsDataStore) {
    val allocations = StateAllocationRecord
    val created = assertIs<AddSuccess<StateAllocationRecord>>(source.execute(
        allocations.add(allocations.create { entries with emptyMap() }),
    ).statuses.single())
    val committed = source.executeAtomic(AtomicRequest(
        "restore-allocation-only",
        allocations.change(created.key.change(Change(allocations.ref { entries } with mapOf(41u to "issued")))),
        SimpleMarykModel.add(SimpleMarykModel.create { value with "ha same revision" }),
    ))
    assertEquals(AtomicStatus.Committed, committed.status)
    val simple = source.execute(SimpleMarykModel.scan(allowTableScan = true)).values.single()
    val backup = AtomicRestoreBackup()
    source.backup(backup, snapshotVersion = simple.lastVersion + 1uL, batchSize = 1u)
    val allocationChunkIndex = backup.chunks.indexOfFirst { it.modelName == allocations.Meta.name }
    val allocationChunk = backup.chunks[allocationChunkIndex]
    val record = allocationChunk.records.single()
    assertContains(allocationChunk.allocations.getValue(record.key).keys, simple.lastVersion)
    backup.chunks[allocationChunkIndex] = allocationChunk.copy(
        records = listOf(record.copy(changes = record.changes.filterNot { it.version == simple.lastVersion })),
        allocations = allocationChunk.allocations,
    )
    backup.chunks.reverse()

    val restore = assertIs<VersionedRestoreDataStore>(target)
    val history = assertIs<HistoryBackupAllocationSource>(target)
    val limited = object : IsDataStore by target, VersionedRestoreDataStore by restore, HistoryBackupAllocationSource by history {
        override val restoreCapabilities = requireNotNull(restore.restoreCapabilities).copy(maxMutations = 1u)
    }
    assertContains(assertFailsWith<RequestException> { limited.restore(backup) }.message.orEmpty(), "a version group cannot be split")
    assertTrue(target.execute(allocations.get(created.key)).values.isEmpty())
    assertTrue(target.execute(SimpleMarykModel.get(simple.key)).values.isEmpty())

    assertEquals(2uL, target.restore(backup).records)
    assertEquals(simple, target.execute(SimpleMarykModel.get(simple.key)).values.single())
    assertEquals(emptyMap(), target.execute(allocations.get(created.key)).values.single().values { entries })
    assertIs<ChangeSuccess<StateAllocationRecord>>(target.execute(allocations.change(created.key.change(
        IncMapChange(allocations.ref { entries }.change(addValues = listOf("next"))),
    ))).statuses.single())
    assertEquals(mapOf(42u to "next"), target.execute(allocations.get(created.key)).values.single().values { entries })
}
