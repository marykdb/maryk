package maryk.datastore.test

import maryk.core.exceptions.RequestException
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.delete
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.backupHistoryArchive
import maryk.datastore.shared.restore
import maryk.datastore.shared.restoreHistoryArchive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

suspend fun assertSameRequestAllocationWatermark(store: IsDataStore) {
    val model = StateAllocationRecord
    val reference = model.entries.ref()
    val key = assertIs<AddSuccess<StateAllocationRecord>>(store.execute(
        model.add(model.create { entries with emptyMap() })
    ).statuses.single()).key
    assertIs<ChangeSuccess<StateAllocationRecord>>(store.execute(model.change(key.change(
        IncMapChange(reference.change(addValues = listOf("discarded"))),
        Change(reference with emptyMap<UInt, String>()),
        IncMapChange(reference.change(addValues = listOf("visible"))),
    ))).statuses.single())
    assertEquals(mapOf(2u to "visible"), store.execute(model.get(key)).values.single().values { entries })

    assertIs<ChangeSuccess<StateAllocationRecord>>(store.execute(model.change(key.change(
        Change(reference with mapOf(101u to "explicit")),
        Change(reference with emptyMap<UInt, String>()),
        IncMapChange(reference.change(addValues = listOf("after explicit"))),
    ))).statuses.single())
    assertEquals(mapOf(102u to "after explicit"), store.execute(model.get(key)).values.single().values { entries })

    val beforeExhaustion = store.execute(model.get(key)).values.single()
    assertIs<ServerFail<StateAllocationRecord>>(store.execute(model.change(key.change(
        Change(reference with mapOf(UInt.MAX_VALUE to "last key")),
        Change(reference with emptyMap<UInt, String>()),
        IncMapChange(reference.change(addValues = listOf("would wrap"))),
    ))).statuses.single())
    assertEquals(beforeExhaustion, store.execute(model.get(key)).values.single())
    assertIs<ChangeSuccess<StateAllocationRecord>>(store.execute(model.change(key.change(
        IncMapChange(reference.change(addValues = listOf("after rejection"))),
    ))).statuses.single())
    assertEquals(
        mapOf(102u to "after explicit", 103u to "after rejection"),
        store.execute(model.get(key)).values.single().values { entries },
    )

    assertIs<ChangeSuccess<StateAllocationRecord>>(store.execute(model.change(key.change(
        Change(reference with mapOf(200u to "temporary"), reference with emptyMap<UInt, String>()),
        IncMapChange(reference.change(addValues = listOf("after both assignments"))),
    ))).statuses.single())
    assertEquals(mapOf(201u to "after both assignments"),
        store.execute(model.get(key)).values.single().values { entries })

    val retained = mapOf(201u to "after both assignments")
    assertIs<ChangeSuccess<StateAllocationRecord>>(store.execute(model.change(key.change(
        Change(reference with mapOf(300u to "temporary across requests"), reference with retained),
    ))).statuses.single())
    assertEquals(retained, store.execute(model.get(key)).values.single().values { entries })
    assertIs<ChangeSuccess<StateAllocationRecord>>(store.execute(model.change(key.change(
        IncMapChange(reference.change(addValues = listOf("later request"))),
    ))).statuses.single())
    assertEquals(retained + (301u to "later request"), store.execute(model.get(key)).values.single().values { entries })
}

/** The live map is empty after the issuing revision, with a different next ID on either side. */
suspend fun assertHistoryAllocationRoundTrip(source: IsDataStore, target: IsDataStore) {
    val record = StateAllocationRecord
    val reference = record.ref { entries }
    val added = assertIs<AddSuccess<StateAllocationRecord>>(source.execute(record.add(record.create {
        entries with emptyMap()
    })).statuses.single())
    val key = added.key
    val issued = assertIs<ChangeSuccess<StateAllocationRecord>>(source.execute(record.change(key.change(
        IncMapChange(reference.change(addValues = listOf("issued then removed"))),
        Change(reference with emptyMap<UInt, String>()),
    ))).statuses.single())
    assertTrue(issued.version > added.version)
    assertEquals(emptyMap(), source.execute(record.get(key)).values.single().values { entries })

    val later = assertIs<ChangeSuccess<StateAllocationRecord>>(source.execute(record.change(key.change(
        IncMapChange(reference.change(addValues = listOf("next"))),
    ))).statuses.single())
    assertEquals(mapOf(2u to "next"), source.execute(record.get(key)).values.single().values { entries })

    val before = InMemoryHistoryArchive()
    source.backup(before, snapshotVersion = issued.version)
    assertTrue(before.chunks.single().allocations.values.single().isEmpty())
    val after = InMemoryHistoryArchive()
    source.backup(after, snapshotVersion = later.version)
    assertEquals(setOf(issued.version), after.chunks.single().allocations.values.single().keys)
    val legacy = object : DataStoreBackupReader by after {
        override val manifest = after.manifest.copy(formatVersion = 3u)
    }
    assertFailsWith<RequestException> { target.restore(legacy) }
    val incomplete = object : DataStoreBackupReader by after {
        override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
            after.read { consumer(it.copy(allocations = emptyMap())) }
        }
    }
    assertFailsWith<RequestException> { target.restore(incomplete) }
    var archive = byteArrayOf()
    source.backupHistoryArchive({ archive += it }, {}, snapshotVersion = later.version)
    var offset = 0
    target.restoreHistoryArchive { requested ->
        val end = minOf(offset + requested, archive.size)
        archive.copyOfRange(offset, end).also { offset = end }
    }
    target.restore(after, requireEmpty = false)
    assertEquals(emptyMap(), target.execute(record.get(key)).values.single().values { entries })

    val repeated = InMemoryHistoryArchive()
    target.backup(repeated, snapshotVersion = later.version)
    assertEquals(after.chunks.single().allocations, repeated.chunks.single().allocations)

    assertIs<ChangeSuccess<StateAllocationRecord>>(target.execute(record.change(key.change(
        IncMapChange(reference.change(addValues = listOf("next"))),
    ))).statuses.single())
    assertEquals(mapOf(2u to "next"), target.execute(record.get(key)).values.single().values { entries })

    assertIs<DeleteSuccess<StateAllocationRecord>>(target.execute(record.delete(key, hardDelete = true)).statuses.single())
    val recreated = assertIs<AddSuccess<StateAllocationRecord>>(target.execute(record.add(
        key to record.create { entries with emptyMap() },
    )).statuses.single())
    assertTrue(recreated.version > issued.version)
    target.restore(after, requireEmpty = false)
    assertIs<ChangeSuccess<StateAllocationRecord>>(target.execute(record.change(key.change(
        IncMapChange(reference.change(addValues = listOf("new lifetime"))),
    ))).statuses.single())
    assertEquals(mapOf(1u to "new lifetime"), target.execute(record.get(key)).values.single().values { entries })
}

private class InMemoryHistoryArchive : DataStoreBackupWriter, DataStoreBackupReader {
    override lateinit var manifest: DataStoreBackupManifest
    val chunks = mutableListOf<DataStoreBackupChunk>()
    override suspend fun begin(manifest: DataStoreBackupManifest) { this.manifest = manifest }
    override suspend fun write(chunk: DataStoreBackupChunk) { chunks += chunk }
    override suspend fun complete() = Unit
    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) { for (chunk in chunks) consumer(chunk) }
}
