package maryk.datastore.test

import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.change
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.HistoryBackupAllocations
import maryk.core.properties.types.Key
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.test.models.SimpleMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Portable backup contract exercised by persistent datastore implementations. */
class DataStoreBackupRoundTripTest(
    private val source: IsDataStore,
    private val target: IsDataStore,
    private val useAutomaticSnapshot: Boolean = true,
) {
    suspend fun restoresCurrentValueAndCompleteHistory() {
        val add = source.execute(
            SimpleMarykModel.add(SimpleMarykModel.create { value with "ha before backup" })
        )
        val key = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).key
        val change = source.execute(
            SimpleMarykModel.change(
                key.change(Change(SimpleMarykModel.ref { value } with "ha after backup"))
            )
        )
        assertStatusIs<ChangeSuccess<SimpleMarykModel>>(change.statuses.single())
        val softDeleted = assertStatusIs<AddSuccess<SimpleMarykModel>>(
            source.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha soft deleted" })
            ).statuses.single()
        )
        val delete = assertStatusIs<DeleteSuccess<SimpleMarykModel>>(
            source.execute(SimpleMarykModel.delete(softDeleted.key)).statuses.single()
        )
        assertStatusIs<ChangeSuccess<SimpleMarykModel>>(
            source.execute(
                SimpleMarykModel.change(softDeleted.key.change(ObjectSoftDeleteChange(false)))
            ).statuses.single()
        )
        val finalDelete = assertStatusIs<DeleteSuccess<SimpleMarykModel>>(
            source.execute(SimpleMarykModel.delete(softDeleted.key)).statuses.single()
        )
        val retained = assertStatusIs<AddSuccess<SimpleMarykModel>>(
            source.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha retained" })
            ).statuses.single()
        )
        assertEquals(
            listOf(true, false, true),
            source.execute(
                SimpleMarykModel.getChanges(
                    softDeleted.key,
                    toVersion = retained.version + 1uL,
                    maxVersions = 100u,
                    filterSoftDeleted = false,
                )
            ).changes.single().changes.flatMap { versioned ->
                versioned.changes.filterIsInstance<ObjectSoftDeleteChange>().map(ObjectSoftDeleteChange::isDeleted)
            },
        )

        val acknowledgedVersion = retained.version + 2uL
        source.processUpdate(UpdateResponse(SimpleMarykModel,
            ChangeUpdate(retained.key, acknowledgedVersion, 0, listOf(
                Change(SimpleMarykModel.ref { value } with "ha retained"),
            ))))
        assertEquals(acknowledgedVersion,
            source.execute(SimpleMarykModel.get(retained.key)).values.single().lastVersion)
        assertIndexedWatermark(source, retained.key, acknowledgedVersion)

        val backup = SerializedBackup(source)
        source.backup(
            backup,
            snapshotVersion = if (useAutomaticSnapshot) null else acknowledgedVersion + 1uL,
            batchSize = 1u,
        )

        assertEquals(3, backup.chunkCount)
        assertEquals(3uL, target.restore(backup).records)
        assertEquals(3uL, target.restore(backup, requireEmpty = false).records)
        assertEquals(
            "ha after backup",
            target.execute(SimpleMarykModel.get(key)).values.single().values { value },
        )
        assertEquals(
            2,
            target.execute(SimpleMarykModel.getChanges(key)).changes.single().changes.size,
        )

        val restored = target.execute(
            SimpleMarykModel.scan(filterSoftDeleted = false, allowTableScan = true)
        ).values.associateBy { it.key }
        assertEquals(true, restored.getValue(softDeleted.key).isDeleted)
        assertEquals(false, restored.getValue(retained.key).isDeleted)
        target.processUpdate(UpdateResponse(SimpleMarykModel,
            ChangeUpdate(retained.key, retained.version + 1uL, 0, listOf(Change(SimpleMarykModel.ref { value } with "ha stale")))))
        val replayed = target.execute(SimpleMarykModel.get(retained.key)).values.single()
        assertEquals("ha retained" to acknowledgedVersion, replayed.values { value } to replayed.lastVersion)
        assertIndexedWatermark(target, retained.key, acknowledgedVersion)
        assertEquals(4, target.execute(SimpleMarykModel.getChanges(softDeleted.key, maxVersions = 100u, filterSoftDeleted = false))
            .changes.single().changes.size)
        assertEquals(finalDelete.version, target.execute(SimpleMarykModel.getChanges(softDeleted.key, maxVersions = 100u, filterSoftDeleted = false))
            .changes.single().changes.last().version)

        val atCutoff = assertStatusIs<AddSuccess<SimpleMarykModel>>(
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha at cutoff" })).statuses.single()
        )
        val cutoffDelete = assertStatusIs<DeleteSuccess<SimpleMarykModel>>(
            source.execute(SimpleMarykModel.delete(atCutoff.key)).statuses.single()
        )
        val cutoffWatermark = cutoffDelete.version + 2uL
        source.processUpdate(UpdateResponse(SimpleMarykModel,
            ChangeUpdate(atCutoff.key, cutoffWatermark, 0, emptyList())))
        source.processUpdate(UpdateResponse(SimpleMarykModel,
            ChangeUpdate(atCutoff.key, cutoffWatermark + 2uL, 0, listOf(
                Change(SimpleMarykModel.ref { value } with "ha after cutoff"),
            ))))
        val afterCutoff = source.execute(SimpleMarykModel.get(atCutoff.key, filterSoftDeleted = false)).values.single()
        assertEquals("ha after cutoff" to true, afterCutoff.values { value } to afterCutoff.isDeleted)
        assertEquals(listOf(cutoffDelete.version, cutoffWatermark),
            source.execute(SimpleMarykModel.getChanges(
                atCutoff.key, fromVersion = cutoffDelete.version, toVersion = cutoffWatermark,
                filterSoftDeleted = false, maxVersions = 2u,
            )).changes.single().changes.map { it.version })
        val atSourceCutoff = source.execute(SimpleMarykModel.get(
            atCutoff.key, toVersion = cutoffWatermark, filterSoftDeleted = false,
        )).values.single()
        assertEquals(true to cutoffWatermark, atSourceCutoff.isDeleted to atSourceCutoff.lastVersion)
        val earlierBackup = SerializedBackup(source)
        source.backup(earlierBackup, snapshotVersion = cutoffWatermark + 1uL)
        target.restore(earlierBackup, requireEmpty = false)
        target.processUpdate(UpdateResponse(SimpleMarykModel,
            ChangeUpdate(atCutoff.key, cutoffWatermark - 1uL, 0, listOf(Change(SimpleMarykModel.ref { value } with "ha stale at cutoff")))))
        val earlier = target.execute(SimpleMarykModel.get(atCutoff.key, filterSoftDeleted = false)).values.single()
        assertEquals(true, earlier.isDeleted)
        assertEquals("ha at cutoff" to cutoffWatermark, earlier.values { value } to earlier.lastVersion)
        assertIncrementalWatermark(source, retained.key, acknowledgedVersion)

        // A projected read still supplies the record's token for the next guarded write.
        for (selection in listOf(SimpleMarykModel.graph { emptyList() }, SimpleMarykModel.graph { listOf(value) })) {
            val projected = target.execute(SimpleMarykModel.get(retained.key, select = selection)).values.single()
            val scanned = target.execute(SimpleMarykModel.scan(select = selection, allowTableScan = true))
                .values.single { it.key == retained.key }
            assertEquals(acknowledgedVersion, projected.lastVersion, "Projected Get lost the current record revision")
            assertEquals(acknowledgedVersion, scanned.lastVersion, "Projected Scan lost the current record revision")
        }
        val revision = target.execute(SimpleMarykModel.get(retained.key, select = SimpleMarykModel.graph { emptyList() }))
            .values.single().lastVersion
        val guardedWrite = assertStatusIs<ChangeSuccess<SimpleMarykModel>>(target.execute(SimpleMarykModel.change(
            retained.key.change(Change(SimpleMarykModel.ref { value } with "ha guarded"), lastVersion = revision),
        )).statuses.single())

        assertReplayMovesHistoryWindow(target, SimpleMarykModel, key, retained.key, guardedWrite.version + 2uL)
    }

    private suspend fun assertIndexedWatermark(store: IsDataStore, key: Key<SimpleMarykModel>, version: ULong) {
        val byModel = store.execute(SimpleMarykModel.scanUpdateHistory(fromVersion = version, toVersion = version))
        val byKey = store.execute(SimpleMarykModel.getUpdateHistory(key, fromVersion = version, toVersion = version))
        for (response in listOf(byModel, byKey)) {
            assertEquals(1, response.updates.size, "Expected history to contain the accepted revision $version")
            val update = assertIs<ChangeUpdate<SimpleMarykModel>>(response.updates.single())
            assertEquals(key, update.key)
            assertEquals(version, update.version)
            assertEquals(emptyList(), update.changes)
        }
    }

    private suspend fun assertIncrementalWatermark(store: IsDataStore, key: Key<SimpleMarykModel>, version: ULong) {
        val updates = store.execute(SimpleMarykModel.getUpdates(key, fromVersion = version))
            .updates.filterIsInstance<ChangeUpdate<SimpleMarykModel>>()
        assertEquals(listOf(version), updates.map { it.version }, "Incremental updates missed the accepted revision")
        assertEquals(key, updates.single().key)
        assertEquals(emptyList(), updates.single().changes)
    }
}

/**
 * Test transport which forces backup records through the same protobuf model encoding used by
 * portable consumers. This prevents the contract test from accidentally restoring object refs.
 */
internal class SerializedBackup(
    private val source: IsDataStore,
) : DataStoreBackupWriter, DataStoreBackupReader {
    private lateinit var storedManifest: DataStoreBackupManifest
    private val chunks = mutableListOf<SerializedBackupChunk>()
    val chunkCount get() = chunks.size

    override val manifest: DataStoreBackupManifest
        get() = storedManifest

    override suspend fun begin(manifest: DataStoreBackupManifest) {
        storedManifest = manifest.copy(
            modelNames = manifest.modelNames.toList(),
            modelMajorVersions = manifest.modelMajorVersions.toMap(),
        )
    }

    override suspend fun write(chunk: DataStoreBackupChunk) {
        chunks += SerializedBackupChunk(
            modelName = chunk.modelName,
            records = chunk.records.map { encode(it, chunk.modelName) },
            allocations = chunk.allocations.mapValues { (_, events) -> events.mapValues { it.value.toMap() } },
        )
    }

    override suspend fun complete() = Unit

    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
        chunks.forEach { chunk ->
            consumer(
                DataStoreBackupChunk(
                    modelName = chunk.modelName,
                    records = chunk.records.map { decode(it, chunk.modelName) },
                    allocations = chunk.allocations,
                )
            )
        }
    }

    private fun context(modelName: String): RequestContext {
        val dataModels = source.dataModelsById.values.associateBy(
            keySelector = { it.Meta.name },
            valueTransform = ::DataModelReference,
        )
        val model = dataModels[modelName]?.get?.invoke()
            ?: error("Backup model `$modelName` is not registered")
        return RequestContext(DefinitionsContext(dataModels.toMutableMap()), model)
    }

    private fun encode(
        record: DataObjectVersionedChange<IsRootDataModel>,
        modelName: String,
    ): ByteArray {
        val context = context(modelName)
        val cache = WriteCache()
        val size = DataObjectVersionedChange.Serializer.calculateObjectProtoBufLength(record, cache, context)
        var index = 0
        return ByteArray(size).also { bytes ->
            DataObjectVersionedChange.Serializer.writeObjectProtoBuf(record, cache, { bytes[index++] = it }, context)
        }
    }

    private fun decode(bytes: ByteArray, modelName: String): DataObjectVersionedChange<IsRootDataModel> {
        var index = 0
        return DataObjectVersionedChange.Serializer.readProtoBuf(bytes.size, { bytes[index++] }, context(modelName))
            .toDataObject()
    }
}

private data class SerializedBackupChunk(
    val modelName: String,
    val records: List<ByteArray>,
    val allocations: Map<Key<IsRootDataModel>, HistoryBackupAllocations>,
)
