package maryk.datastore.memory

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Version
import maryk.core.properties.types.Key
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.MAX_SCAN_LIMIT
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.DataStoreRestoreOptions
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.restore
import maryk.datastore.test.assertStatusIs
import maryk.datastore.test.DataStoreBackupRoundTripTest
import maryk.datastore.test.NumericTableRecord
import maryk.datastore.test.AllocationDescriptorRecord
import maryk.datastore.test.StateAllocationRecord
import maryk.datastore.test.UniqueModel
import maryk.test.models.SimpleMarykModel
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.values.Values
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DataStoreBackupTest {
    @Test
    fun swallowedChunkFailurePreventsReplayOfEarlierHistory() = runTest {
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            source.execute(model.add(model.create { value with "ha staged" }))
            val archive = CollectingBackup()
            source.backup(archive)
            val reader = object : DataStoreBackupReader by archive {
                override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
                    archive.read(consumer)
                    assertFailsWith<RequestException> { consumer(archive.chunks.single().copy(modelName = "Undeclared")) }
                }
            }
            assertFailsWith<RequestException> { target.restore(reader) }
            assertTrue(target.execute(model.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyChunksCountPayloadBytesAndKeepCompleteRecords() = runTest {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val keys = (1..3).map { model.key(validUuidV4Bytes(it)) }
            val additions = keys.mapIndexed { index, key -> key to model.create { value with "ha$index${"x".repeat(700)}" } }
            source.execute(model.add(*additions.toTypedArray())).statuses.forEach { assertIs<AddSuccess<SimpleMarykModel>>(it) }
            for (batchSize in listOf(10u, MAX_SCAN_LIMIT + 1u)) {
                val archive = CollectingBackup()
                source.backup(archive, snapshotVersion = null, batchSize = batchSize, maxHistoryVersionsPerRecord = 10u,
                    maxHistoryBytesPerRecord = 1200)
                assertTrue(archive.completed)
                assertEquals(keys.map { listOf(it) }, archive.chunks.map { chunk -> chunk.records.map { it.key } })
                assertTrue(archive.chunks.all { it.records.single().changes.size == 1 })
            }
        } finally { source.close() }
    }

    @Test
    fun directHistoryBackupRestoresAcrossCompatibleOptionalFieldAddition() = runTest {
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to SignedArchiveRecord))
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to CatalogEditionArchive))
        try {
            val created = assertIs<AddSuccess<SignedArchiveRecord>>(
                source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 })).statuses.single(),
            )
            val key = Key<CatalogEditionArchive>(created.key.bytes)
            val edited = assertIs<ChangeSuccess<SignedArchiveRecord>>(
                source.execute(
                    SignedArchiveRecord.change(created.key.change(
                        Change(SignedArchiveRecord.ref { value } with -9),
                    )),
                ).statuses.single(),
            )

            val archive = CollectingBackup()
            source.backup(archive, snapshotVersion = edited.version + 1uL)

            assertEquals(1uL, target.restore(archive).records)
            val atCreation = target.execute(CatalogEditionArchive.get(key, toVersion = created.version)).values.single()
            assertEquals(created.version, atCreation.lastVersion)
            assertEquals(-4, atCreation.values { value })
            assertEquals(null, atCreation.values { shelf })

            val atEdit = target.execute(CatalogEditionArchive.get(key, toVersion = edited.version)).values.single()
            assertEquals(edited.version, atEdit.lastVersion)
            assertEquals(-9, atEdit.values { value })
            assertEquals(null, atEdit.values { shelf })
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun directHistoryBackupDoesNotReinterpretAFieldWithTheSameWireType() = runTest {
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to SignedArchiveRecord))
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to UnsignedArchiveRecord))
        try {
            val response = source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val added = assertIs<AddSuccess<SignedArchiveRecord>>(response.statuses.single())
            val archive = CollectingBackup()
            source.backup(archive, snapshotVersion = added.version + 1uL)
            assertFailsWith<RequestException> { target.restore(archive) }
            assertTrue(target.execute(UnsignedArchiveRecord.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun invalidLaterCreationValueIsRejectedBeforeAnyHistoryIsReplayed() = runTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val first = model.create { value with "haha valid" }
            val wrong = model.create { value with "invalid" }
            val firstKey = model.key(first)
            val archive = CollectingBackup()
            val name = model.Meta.name
            archive.begin(DataStoreBackupManifest(snapshotVersion = 30uL, modelNames = listOf(name),
                modelMajorVersions = mapOf(name to model.Meta.version.major)))
            archive.write(DataStoreBackupChunk(name, listOf(
                DataObjectVersionedChange(firstKey, changes = listOf(VersionedChanges(10uL, listOf(ObjectCreate) + first.toChanges()))),
                DataObjectVersionedChange(model.key(wrong), changes = listOf(VersionedChanges(20uL, listOf(ObjectCreate) + wrong.toChanges()))),
            )))
            assertFailsWith<RequestException> { store.restore(archive) }
            assertTrue(store.execute(model.get(firstKey)).values.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun mismatchedLaterCreationKeyIsRejectedBeforeAnyHistoryIsReplayed() = runTest {
        val model = NumericTableRecord
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val first = model.create { id with 1u }
            val second = model.create { id with 2u }
            val wrong = model.create { id with 3u }
            val firstKey = model.key(first)
            val archive = CollectingBackup()
            val name = model.Meta.name
            archive.begin(DataStoreBackupManifest(snapshotVersion = 30uL, modelNames = listOf(name),
                modelMajorVersions = mapOf(name to model.Meta.version.major)))
            archive.write(DataStoreBackupChunk(name, listOf(
                DataObjectVersionedChange(firstKey, changes = listOf(VersionedChanges(10uL, listOf(ObjectCreate) + first.toChanges()))),
                DataObjectVersionedChange(model.key(second), changes = listOf(VersionedChanges(20uL, listOf(ObjectCreate) + wrong.toChanges()))),
            )))
            assertFailsWith<RequestException> { store.restore(archive) }
            assertTrue(store.execute(model.get(firstKey)).values.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun aLateReplicatedCreationBehindTheCursorPreventsBackupPublication() = runTest {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val first = model.key(ByteArray(model.Meta.keyByteSize) { 2 })
            val last = model.key(ByteArray(model.Meta.keyByteSize) { 4 })
            val late = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
            val existing = model.create { value with "haha present" }
            val lastExistingVersion = source.execute(model.add(first to existing, last to existing)).statuses
                .maxOf { assertIs<AddSuccess<SimpleMarykModel>>(it).version }
            val lateVersion = lastExistingVersion + 1uL
            var injected = false
            var completed = false
            val archived = mutableListOf<Key<IsRootDataModel>>()
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) {
                    archived += chunk.records.map { it.key }
                    if (!injected) {
                        injected = true
                        source.processUpdate(UpdateResponse(model, AdditionUpdate(
                            late, lateVersion, lateVersion, 0, false, model.create { value with "haha late replication" },
                        )))
                        assertEquals(lateVersion, source.execute(model.get(late, toVersion = lateVersion)).values.single().lastVersion)
                    }
                }
                override suspend fun complete() { completed = true }
            }
            val failure = runCatching { source.backup(writer, snapshotVersion = lateVersion + 1uL, batchSize = 1u) }.exceptionOrNull()
            assertTrue(injected)
            assertFalse(completed, "Backup published keys $archived but its cutoff now includes $late")
            assertIs<RequestException>(failure)
        } finally { source.close() }
    }

    @Test
    fun aWriteAboveTheCutoffDoesNotPreventBackupPublication() = runTest {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val earlier = (1..129).map { id ->
                model.key(ByteArray(model.Meta.keyByteSize).apply { this[lastIndex] = id.toByte() }) to
                    model.create { value with "haha before cutoff $id" }
            }
            assertTrue(source.execute(model.add(*earlier.toTypedArray())).statuses.all { it is AddSuccess })
            val cutoff = source.captureSnapshotVersion()
            var completed = false
            var wroteLater = false
            val archived = mutableListOf<Key<IsRootDataModel>>()
            val writer = object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) {
                    archived += chunk.records.map { it.key }
                    if (!wroteLater) {
                        wroteLater = true
                        val later = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(model.add(
                            model.create { value with "haha above cutoff" },
                        )).statuses.single())
                        assertTrue(later.version >= cutoff)
                    }
                }
                override suspend fun complete() { completed = true }
            }
            source.backup(writer, snapshotVersion = cutoff, batchSize = 17u)
            assertTrue(completed)
            val expected: List<Key<IsRootDataModel>> = earlier.map { it.first }
            assertEquals(expected, archived)
        } finally { source.close() }
    }

    @Test
    fun portableBackupRoundTrip() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = models)
        try {
            DataStoreBackupRoundTripTest(source, target).restoresCurrentValueAndCompleteHistory()
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyMergeRejectsADifferentRecordLifetimeBeforeReplay() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val unrelatedKey = SimpleMarykModel.key(validUuidV4Bytes(1))
        val reusedKey = SimpleMarykModel.key(validUuidV4Bytes(2))
        try {
            source.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(
                key = unrelatedKey, version = 50uL, firstVersion = 50uL, insertionIndex = 0, isDeleted = false,
                values = SimpleMarykModel.create { value with "ha unrelated" },
            )))
            source.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(
                key = reusedKey, version = 100uL, firstVersion = 100uL, insertionIndex = 0, isDeleted = false,
                values = SimpleMarykModel.create { value with "ha original" },
            )))
            target.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(
                key = reusedKey, version = 200uL, firstVersion = 200uL, insertionIndex = 0, isDeleted = false,
                values = SimpleMarykModel.create { value with "ha replacement" },
            )))
            source.processUpdate(UpdateResponse(SimpleMarykModel, ChangeUpdate(
                reusedKey, 300uL, 0, listOf(Change(SimpleMarykModel.ref { value } with "ha original edited")),
            )))
            val backup = CollectingBackup()
            source.backup(backup, snapshotVersion = 301uL)

            val outcome = runCatching { target.restore(backup, requireEmpty = false) }
            val replacement = target.execute(SimpleMarykModel.get(reusedKey)).values.single()
            assertEquals(Triple("ha replacement", 200uL, 200uL),
                Triple(replacement.values { value }, replacement.firstVersion, replacement.lastVersion))
            assertTrue(target.execute(SimpleMarykModel.get(unrelatedKey)).values.isEmpty())
            assertIs<RequestException>(outcome.exceptionOrNull())

            target.processUpdate(UpdateResponse(SimpleMarykModel, ChangeUpdate(
                reusedKey, 400uL, 0, listOf(Change(SimpleMarykModel.ref { value } with "ha replacement edited")),
            )))
            assertFailsWith<RequestException> { target.restore(backup, requireEmpty = false) }
            assertTrue(target.execute(SimpleMarykModel.get(unrelatedKey)).values.isEmpty())

            val stale = CollectingBackup()
            source.backup(stale, snapshotVersion = 200uL)
            target.restore(stale, requireEmpty = false)
            val superseding = target.execute(SimpleMarykModel.get(reusedKey)).values.single()
            assertEquals(Triple("ha replacement edited", 200uL, 400uL),
                Triple(superseding.values { value }, superseding.firstVersion, superseding.lastVersion))
            assertEquals("ha unrelated", target.execute(SimpleMarykModel.get(unrelatedKey)).values.single().values { value })
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyMergeRejectsLateMissingRevisionBeforeAnyReplay() = runTest {
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val key = model.key(validUuidV4Bytes(2))
            val otherKey = model.key(validUuidV4Bytes(1))
            val starting = AdditionUpdate(key, 100uL, 100uL, 0, false, model.create { value with "ha original" })
            source.processUpdate(UpdateResponse(model, starting))
            target.processUpdate(UpdateResponse(model, starting))
            source.processUpdate(UpdateResponse(model, AdditionUpdate(
                otherKey, 150uL, 150uL, 0, false, model.create { value with "ha should not be replayed" },
            )))
            source.processUpdate(UpdateResponse(model, ChangeUpdate(
                key, 200uL, 0, listOf(Change(model.ref { value } with "ha missing")),
            )))
            val sharedHead = ChangeUpdate(key, 300uL, 0, listOf(Change(model.ref { value } with "ha head")))
            source.processUpdate(UpdateResponse(model, sharedHead))
            target.processUpdate(UpdateResponse(model, sharedHead))

            val backup = CollectingBackup()
            source.backup(backup, snapshotVersion = 301uL, batchSize = 1u)
            assertEquals(listOf(otherKey, key), backup.chunks.map { it.records.single().key })
            val before = target.execute(model.get(key, otherKey)).values
            val historyBefore = target.execute(model.getChanges(key, otherKey, maxVersions = 10u)).changes
            val rejected = assertFailsWith<RequestException> { target.restore(backup, requireEmpty = false) }
            assertTrue(rejected.message.orEmpty().contains("cannot verify revision 200"))
            assertEquals(before, target.execute(model.get(key, otherKey)).values)
            assertEquals(historyBefore, target.execute(model.getChanges(key, otherKey, maxVersions = 10u)).changes)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyMergeRejectsDifferentAllocationMaximaAtAnOverlappingRevision() = runTest {
        val model = StateAllocationRecord
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val key = assertIs<AddSuccess<StateAllocationRecord>>(source.execute(model.add(
                model.create { entries with emptyMap() },
            )).statuses.single()).key
            val updated = assertIs<ChangeSuccess<StateAllocationRecord>>(source.execute(model.change(
                key.change(Change(model.entries.ref() with mapOf(41u to "issued"))),
            )).statuses.single())
            val backup = CollectingBackup()
            source.backup(backup, snapshotVersion = updated.version + 1uL)
            target.restore(backup)

            val chunk = backup.chunks.single()
            val record = chunk.records.single()
            val oldAllocations = chunk.allocations.getValue(record.key)
            val edited = oldAllocations.getValue(updated.version).mapValues { (_, maximum) ->
                Bytes(maximum.bytes.copyOf().also { bytes -> bytes[bytes.lastIndex] = (bytes.last() + 1).toByte() })
            }
            backup.chunks[0] = chunk.copy(allocations = mapOf(
                record.key to (oldAllocations + (updated.version to edited)),
            ))
            val before = target.execute(model.get(key)).values
            val failure = assertFailsWith<RequestException> { target.restore(backup, requireEmpty = false) }
            assertTrue(failure.message.orEmpty().contains("conflicts with allocation history"), failure.message)
            assertEquals(before, target.execute(model.get(key)).values)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyMergeRejectsDifferentValuesAtAnOverlappingRevision() = runTest {
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val key = model.key(validUuidV4Bytes(1))
            val created = AdditionUpdate(key, 100uL, 100uL, 0, false, model.create { value with "ha original" })
            source.processUpdate(UpdateResponse(model, created))
            target.processUpdate(UpdateResponse(model, created))
            source.processUpdate(UpdateResponse(model, ChangeUpdate(
                key, 200uL, 0, listOf(Change(model.ref { value } with "ha source")),
            )))
            target.processUpdate(UpdateResponse(model, ChangeUpdate(
                key, 200uL, 0, listOf(Change(model.ref { value } with "ha target")),
            )))
            val sharedHead = ChangeUpdate(key, 300uL, 0, listOf(Change(model.ref { value } with "ha head")))
            source.processUpdate(UpdateResponse(model, sharedHead))
            target.processUpdate(UpdateResponse(model, sharedHead))

            val backup = CollectingBackup()
            source.backup(backup, snapshotVersion = 301uL)
            assertFailsWith<RequestException> { target.restore(backup, requireEmpty = false) }
            assertEquals("ha target", target.execute(model.get(key, toVersion = 200uL)).values.single().values { value })
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyMergeChecksTheSameArchiveContentThatWasStaged() = runTest {
        val model = SimpleMarykModel
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val key = model.key(validUuidV4Bytes(1))
            val values = model.create { value with "ha original" }
            val reference = model.ref { value }
            target.processUpdate(UpdateResponse(model, AdditionUpdate(key, 100uL, 100uL, 0, false, values)))
            target.processUpdate(UpdateResponse(model, ChangeUpdate(key, 200uL, 0, listOf(Change(reference with "ha target")))))

            val revisions = mutableListOf(
                VersionedChanges(100uL, listOf(ObjectCreate) + values.toChanges().toList()),
                VersionedChanges(200uL, listOf(Change(reference with "ha conflicting archive"))),
                VersionedChanges(300uL, listOf(Change(reference with "ha later"))),
            )
            val name = model.Meta.name
            val archive = CollectingBackup()
            archive.begin(DataStoreBackupManifest(
                snapshotVersion = 301uL, modelNames = listOf(name), modelMajorVersions = mapOf(name to model.Meta.version.major),
            ))
            archive.write(DataStoreBackupChunk(name, listOf(DataObjectVersionedChange(key, changes = revisions))))
            var mutated = false
            val wrapped = object : IsDataStore by target, VersionedRestoreDataStore by target {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request is GetRequest<*> && !mutated) {
                        // Simulate a reader-owned buffer being reused after the archive has been staged.
                        revisions[1] = VersionedChanges(200uL, listOf(Change(reference with "ha target")))
                        mutated = true
                    }
                    return target.execute(request)
                }
            }

            assertFailsWith<RequestException> { wrapped.restore(archive, requireEmpty = false) }
            assertTrue(mutated)
            assertEquals(200uL, target.execute(model.get(key)).values.single().lastVersion)
        } finally {
            target.close()
        }
    }

    @Test
    fun cancelledHistoryBackupDoesNotCompleteItsWriter() = runTest {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            source.execute(model.add(model.create { value with "ha cancelled backup" }))
            val archive = CollectingBackup()
            val task = launch {
                source.backup(object : DataStoreBackupWriter by archive {
                    override suspend fun write(chunk: DataStoreBackupChunk) {
                        archive.write(chunk)
                        currentCoroutineContext().cancel()
                    }
                })
            }
            task.join()
            assertTrue(task.isCancelled)
            assertEquals(1, archive.chunks.size)
            assertFalse(archive.completed)
        } finally {
            source.close()
        }
    }

    @Test
    fun cancellingHistoryRestoreDuringStagingDoesNotStartReplay() = runTest {
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            source.execute(model.add(model.create { value with "ha cancelled restore" }))
            val archive = CollectingBackup()
            source.backup(archive)
            var submissions = 0
            val trackedTarget = object : IsDataStore by target, VersionedRestoreDataStore by target {
                override suspend fun restoreVersion(request: RestoreVersionRequest) {
                    submissions++
                    target.restoreVersion(request)
                }
            }
            val task = launch {
                trackedTarget.restore(object : DataStoreBackupReader by archive {
                    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
                        archive.read(consumer)
                        currentCoroutineContext().cancel()
                    }
                })
            }
            task.join()
            assertTrue(task.isCancelled)
            assertEquals(0, submissions)
            assertTrue(target.execute(model.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun backupAndRestoreAcceptAnExclusiveBoundaryAboveTheWriteRange() = runTest {
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val values = model.create { value with "ha ordinary revision" }
            val added = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(model.add(values)).statuses.single())
            for (boundary in listOf(ULong.MAX_VALUE - 1uL, ULong.MAX_VALUE)) {
                val archive = CollectingBackup()
                assertEquals(boundary, source.backup(archive, snapshotVersion = boundary).snapshotVersion)
                assertTrue(archive.completed)
                val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
                try {
                    assertEquals(1uL, target.restore(archive).records)
                    assertEquals(values, target.execute(model.get(added.key)).values.single().values)
                } finally {
                    target.close()
                }
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun backupPreservesDeletionAtCreation() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val values = SimpleMarykModel.create { value with "ha deleted at creation" }
            val key = SimpleMarykModel.key(values)
            source.processUpdate(UpdateResponse(SimpleMarykModel, AdditionUpdate(
                key = key,
                version = 100uL,
                firstVersion = 100uL,
                insertionIndex = 0,
                isDeleted = true,
                values = values,
            )))
            assertTrue(source.execute(SimpleMarykModel.get(key, filterSoftDeleted = false)).values.single().isDeleted)
            val backup = CollectingBackup()
            source.backup(backup)
            target.restore(backup)
            assertTrue(target.execute(SimpleMarykModel.get(key)).values.isEmpty())
            assertTrue(target.execute(SimpleMarykModel.get(key, filterSoftDeleted = false)).values.single().isDeleted)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun allocationOnlyRevisionsFitLargerReplayByteBudgets() = runTest {
        val model = AllocationDescriptorRecord
        val key = model.key(validUuidV4Bytes(8))
        val reference = model.ref { unsigned32 }
        val maximum = Bytes(reference.propertyDefinition.definition.keyDefinition.toStorageBytes(41u))
        val revisions = listOf(
            VersionedChanges(1uL, listOf(ObjectCreate, Change(model.ref { marker } with "original"))),
            VersionedChanges(2uL, emptyList()),
        )
        val archive = CollectingBackup()
        archive.begin(DataStoreBackupManifest(
            snapshotVersion = 3uL,
            modelNames = listOf(model.Meta.name),
            modelMajorVersions = mapOf(model.Meta.name to model.Meta.version.major),
        ))
        archive.write(DataStoreBackupChunk(
            model.Meta.name,
            listOf(DataObjectVersionedChange(key, changes = revisions)),
            mapOf(key to mapOf(2uL to mapOf(Bytes(reference.toStorageByteArray()) to maximum))),
        ))
        archive.complete()

        // The allocation-only update and its watermark fit all of these budgets.
        for (budget in listOf(160, 192)) {
            val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
            try {
                assertEquals(1uL, target.restore(archive, true, DataStoreRestoreOptions(maxReplayBytes = budget)).records)
                assertIs<ChangeSuccess<AllocationDescriptorRecord>>(target.execute(model.change(key.change(
                    IncMapChange(reference.change(addValues = listOf("next"))),
                ))).statuses.single())
                assertEquals(mapOf(42u to "next"), target.execute(model.get(key)).values.single().values { unsigned32 })
            } finally {
                target.close()
            }
        }
    }

    @Test
    fun oversizedLateVersionIsRejectedBeforeAnyReplay() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha small" }))
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha ${"x".repeat(1024)}" }))
            val backup = CollectingBackup()
            source.backup(backup, batchSize = 1u)
            val stagedReader = object : DataStoreBackupReader {
                override val manifest get() = backup.manifest
                override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) = backup.read(consumer)
            }
            for (reader in listOf(backup, stagedReader)) {
                assertFailsWith<RequestException> {
                    target.restore(reader, true, DataStoreRestoreOptions(maxReplayBytes = 512))
                }
                assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
            }
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoreStagesReadersOnceAndBoundsRequests() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        var requests = 0
        var passes = 0
        val boundedTarget = object : IsDataStore by target, VersionedRestoreDataStore by target {
            override suspend fun restoreVersion(request: RestoreVersionRequest) {
                val updateResponse = request.updates.single()
                val size = UpdateResponse.Serializer.calculateObjectProtoBufLength(
                    updateResponse, WriteCache(),
                    RequestContext(DefinitionsContext(mutableMapOf(SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel))), SimpleMarykModel),
                )
                assertTrue(size <= 1024, "Restore exceeded transport bound: $size")
                requests++
                target.restoreVersion(request)
            }
        }
        try {
            repeat(25) { index ->
                source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha $index ${"x".repeat(200)}" }))
            }
            val backup = CollectingBackup()
            source.backup(backup, batchSize = 2u)
            val stagedReader = object : DataStoreBackupReader {
                override val manifest get() = backup.manifest
                override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
                    passes++
                    backup.read(consumer)
                }
            }
            assertEquals(25uL, boundedTarget.restore(stagedReader, true,
                DataStoreRestoreOptions(maxReplayBytes = 1024)).records)
            assertEquals(1, passes)
            assertTrue(requests > 1)
            assertEquals(25, target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun onePassRestoreRejectsStagingOverflowBeforeMutation() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            repeat(2) { index -> source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha $index" })) }
            val backup = CollectingBackup()
            source.backup(backup, batchSize = 1u)
            assertFailsWith<RequestException> {
                target.restore(backup, true, DataStoreRestoreOptions(maxStagedBytes = 1))
            }
            assertFailsWith<RequestException> {
                target.restore(backup, true, DataStoreRestoreOptions(maxStagedRecords = 1))
            }
            assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoreBoundsReplicationRequests() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        var requests = 0
        val boundedTarget = object : IsDataStore by target, VersionedRestoreDataStore by target {
            override suspend fun restoreVersion(request: RestoreVersionRequest) {
                val update = request.updates.single().update as InitialChangesUpdate
                assertTrue(update.changes.size <= 128, "Restore accumulated a whole model in one request")
                requests++
                target.restoreVersion(request)
            }
        }
        try {
            repeat(260) { index ->
                source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha $index" }))
            }
            val backup = CollectingBackup()
            source.backup(backup, batchSize = 10u)
            assertEquals(260uL, boundedTarget.restore(backup).records)
            assertTrue(requests >= 3)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun automaticSnapshotRequiresAuthoritativeProvider() = runTest {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val storeWithoutProvider = object : IsDataStore by source {}
            assertFailsWith<RequestException> {
                storeWithoutProvider.captureSnapshotVersion()
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun readsDoNotReserveAdditionalSnapshotVersions() = runTest {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            source.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha" })
            )
            val beforeRead = source.captureSnapshotVersion()

            source.execute(SimpleMarykModel.scan(allowTableScan = true))

            assertEquals(beforeRead + 1uL, source.captureSnapshotVersion())
        } finally {
            source.close()
        }
    }

    @Test
    fun snapshotReservationExcludesLaterMutation() = runTest {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val snapshotVersion = source.captureSnapshotVersion()
            val add = source.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "haha" })
            )
            val addVersion = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).version

            assertTrue(addVersion > snapshotVersion)
            assertTrue(
                source.execute(
                    SimpleMarykModel.scan(
                        toVersion = snapshotVersion,
                        allowTableScan = true,
                    )
                ).values.isEmpty()
            )
        } finally {
            source.close()
        }
    }

    @Test
    fun historyBackupExcludesMutationsAtTheExactSnapshotVersion() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val add = assertStatusIs<AddSuccess<SimpleMarykModel>>(source.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha original" })
            ).statuses.single())
            val update = assertStatusIs<ChangeSuccess<SimpleMarykModel>>(source.execute(
                SimpleMarykModel.change(add.key.change(Change(SimpleMarykModel.ref { value } with "ha updated")))
            ).statuses.single())
            val deletion = assertStatusIs<DeleteSuccess<SimpleMarykModel>>(source.execute(
                SimpleMarykModel.delete(add.key, hardDelete = true)
            ).statuses.single())

            for (boundary in listOf(0uL, add.version)) {
                val empty = CollectingBackup()
                source.backup(empty, snapshotVersion = boundary)
                assertTrue(empty.chunks.isEmpty())
            }
            val beforeChange = CollectingBackup()
            source.backup(beforeChange, snapshotVersion = update.version)
            target.restore(beforeChange)
            assertEquals("ha original", target.execute(SimpleMarykModel.get(add.key)).values.single().values { value })

            val beforeDelete = CollectingBackup()
            source.backup(beforeDelete, snapshotVersion = deletion.version)
            assertEquals(listOf(add.version, update.version), beforeDelete.chunks.single().records.single().changes.map { it.version })
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historyRestoreRejectsRecordsSuppressedByTargetTombstones() = runTest {
        suspend fun <DM : IsRootDataModel> check(model: DM, values: Values<DM>) {
            val models = mapOf(1u to model)
            val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
            val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
            try {
                val add = source.execute(model.add(values)).statuses.single() as AddSuccess<DM>
                val backup = CollectingBackup()
                source.backup(backup)
                target.execute(model.add(add.key to values))
                val deleted = target.execute(model.delete(add.key, hardDelete = true)).statuses.single() as DeleteSuccess<DM>
                assertTrue(deleted.version >= add.version)
                assertFailsWith<RequestException> { target.restore(backup) }
                assertTrue(target.execute(model.get(add.key, filterSoftDeleted = false)).values.isEmpty())
            } finally {
                source.close()
                target.close()
            }
        }
        check(SimpleMarykModel, SimpleMarykModel.create { value with "ha suppressed" })
        check(UniqueModel, UniqueModel.create { email with "deleted@example.com" })
    }

    @Test
    fun pointInTimeBackupRestoresCapturedVersion() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val add = source.execute(
                SimpleMarykModel.add(
                    SimpleMarykModel.create { value with "ha before backup" }
                )
            )
            val key = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).key
            val snapshotVersion = source.captureSnapshotVersion()

            source.execute(
                SimpleMarykModel.change(
                    key.change(Change(SimpleMarykModel.ref { value } with "ha after backup"))
                )
            )

            val writer = CollectingBackup()
            source.backup(writer, snapshotVersion = snapshotVersion, batchSize = 1u)
            val result = target.restore(writer)

            assertEquals(1uL, result.records)
            assertEquals(
                "ha before backup",
                target.execute(SimpleMarykModel.scan(allowTableScan = true))
                    .values.single().values { value },
            )
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoreRejectsMismatchedMajorModelVersion() = runTest {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val target = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to IncompatibleSimpleMarykModel),
        )
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha" }))
            val writer = CollectingBackup()
            source.backup(writer)

            assertFailsWith<RequestException> { target.restore(writer) }
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoreRejectsTargetWithoutVersionHistory() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = false, dataModelsById = models)
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha" }))
            val writer = CollectingBackup()
            source.backup(writer)

            assertFailsWith<RequestException> { target.restore(writer) }
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoreRejectsStoreWithoutAtomicReplaySupport() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val invalidTarget = object : IsDataStore by target {}
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha" }))
            val writer = CollectingBackup()
            source.backup(writer)

            assertFailsWith<RequestException> { invalidTarget.restore(writer) }
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun restoreRejectsHistoryAtOrBeyondSnapshotVersion() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha" }))
            val writer = CollectingBackup()
            source.backup(writer)
            val chunk = writer.chunks.single()
            val record = chunk.records.single()
            writer.chunks[0] = chunk.copy(
                records = listOf(
                    record.copy(
                        changes = record.changes.mapIndexed { index, change ->
                            if (index == record.changes.lastIndex) {
                                change.copy(version = writer.manifest.snapshotVersion)
                            } else {
                                change
                            }
                        }
                    )
                )
            )

            assertFailsWith<RequestException> { target.restore(writer) }
            assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun backupIncludesHistoryOlderThanMaxVersionsWindow() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val add = source.execute(
                SimpleMarykModel.add(
                    SimpleMarykModel.create { value with "ha initial" }
                )
            )
            val key = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).key
            repeat(1_001) { index ->
                source.execute(
                    SimpleMarykModel.change(
                        key.change(Change(SimpleMarykModel.ref { value } with "ha change $index"))
                    )
                )
            }

            val writer = CollectingBackup()
            source.backup(writer, batchSize = 1u)
            val history = writer.chunks.single().records.single().changes

            assertEquals(1_002, history.size)
            assertEquals(
                "ha initial",
                history.first().changes
                    .filterIsInstance<Change>()
                    .flatMap { it.referenceValuePairs }
                    .single { it.reference == SimpleMarykModel.ref { value } }
                    .value,
            )
        } finally {
            source.close()
        }
    }

    @Test
    fun backupRejectsRecordHistoryBeyondConfiguredLimit() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val add = source.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha initial" })
            )
            val key = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).key
            repeat(2) { index ->
                source.execute(
                    SimpleMarykModel.change(
                        key.change(Change(SimpleMarykModel.ref { value } with "ha change $index"))
                    )
                )
            }

            assertFailsWith<RequestException> {
                source.backup(CollectingBackup(), null, 250u, 2u)
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun backupIncludesRecordBeforeHardDeleteButExcludesItAfterward() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val beforeDeleteTarget = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val afterDeleteTarget = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val add = assertStatusIs<AddSuccess<SimpleMarykModel>>(
                source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha hard delete" })).statuses.single()
            )
            val beforeDeleteSnapshot = source.captureSnapshotVersion()
            val beforeDelete = CollectingBackup()
            val delete = assertStatusIs<DeleteSuccess<SimpleMarykModel>>(
                source.execute(SimpleMarykModel.delete(add.key, hardDelete = true)).statuses.single()
            )
            val afterDelete = CollectingBackup()

            source.backup(beforeDelete, snapshotVersion = beforeDeleteSnapshot)
            source.backup(afterDelete, snapshotVersion = delete.version + 1uL)

            assertEquals(1uL, beforeDeleteTarget.restore(beforeDelete).records)
            assertEquals(0uL, afterDeleteTarget.restore(afterDelete).records)
        } finally {
            source.close()
            beforeDeleteTarget.close()
            afterDeleteTarget.close()
        }
    }

    @Test
    fun backupRejectsHardDeletedAndRecreatedKeyBeforeCompletion() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val key = SimpleMarykModel.key(validUuidV4Bytes(1))
            source.execute(SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha original" }))
            source.execute(SimpleMarykModel.delete(key, hardDelete = true))
            source.execute(SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha replacement" }))
            val backup = CollectingBackup()

            assertFailsWith<RequestException> { source.backup(backup) }
            assertTrue(!backup.completed)
        } finally {
            source.close()
        }
    }

    @Test
    fun restoreReplaysUniqueValueTransferChronologicallyAcrossChunks() = runTest {
        val models = mapOf(1u to UniqueModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            val ownerKey = UniqueModel.key(validUuidV4Bytes(2))
            val receiverKey = UniqueModel.key(validUuidV4Bytes(1))
            source.execute(UniqueModel.add(ownerKey to UniqueModel.create { email with "transfer@test.com" }))
            source.execute(
                UniqueModel.change(ownerKey.change(Change(UniqueModel.ref { email } with "released@test.com")))
            )
            source.execute(UniqueModel.add(receiverKey to UniqueModel.create { email with "transfer@test.com" }))
            val backup = CollectingBackup()

            source.backup(backup, batchSize = 1u)

            assertEquals(2uL, target.restore(backup).records)
            assertEquals(
                "released@test.com",
                target.execute(UniqueModel.get(ownerKey)).values.single().values { email },
            )
            assertEquals(
                "transfer@test.com",
                target.execute(UniqueModel.get(receiverKey)).values.single().values { email },
            )
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun interruptedRestoreDoesNotApplyStagedChunks() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        try {
            source.execute(
                SimpleMarykModel.add(
                    SimpleMarykModel.create { value with "ha first chunk" },
                    SimpleMarykModel.create { value with "ha second chunk" },
                )
            )
            val backup = CollectingBackup()
            source.backup(backup, batchSize = 1u)
            assertEquals(2, backup.chunks.size)

            assertFailsWith<RequestException> {
                target.restore(FailAfterFirstChunkBackup(backup))
            }
            assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }
}

private object CatalogEditionArchive : RootDataModel<CatalogEditionArchive>(
    name = SignedArchiveRecord.Meta.name,
    version = Version(1),
) {
    val value by number(1u, type = SInt32)
    val shelf by string(2u, required = false)
}

private object IncompatibleSimpleMarykModel : RootDataModel<IncompatibleSimpleMarykModel>(
    name = SimpleMarykModel.Meta.name,
    version = Version(2),
) {
    val value by string(index = 1u, default = "haha", regEx = "ha.*")
}

private class CollectingBackup : DataStoreBackupWriter, DataStoreBackupReader {
    private lateinit var storedManifest: DataStoreBackupManifest
    val chunks = mutableListOf<DataStoreBackupChunk>()
    var completed = false

    override val manifest: DataStoreBackupManifest
        get() = storedManifest

    override suspend fun begin(manifest: DataStoreBackupManifest) {
        storedManifest = manifest
    }

    override suspend fun write(chunk: DataStoreBackupChunk) {
        chunks += chunk
    }

    override suspend fun complete() {
        completed = true
    }

    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
        chunks.forEach { consumer(it) }
    }
}

private fun validUuidV4Bytes(value: Int): ByteArray =
    ByteArray(16) { value.toByte() }.apply {
        this[6] = ((this[6].toInt() and 0x0F) or 0x40).toByte()
        this[8] = ((this[8].toInt() and 0x3F) or 0x80).toByte()
    }

private class FailAfterFirstChunkBackup(
    private val backup: CollectingBackup,
) : DataStoreBackupReader {
    override val manifest: DataStoreBackupManifest
        get() = backup.manifest

    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
        backup.chunks.forEachIndexed { index, chunk ->
            if (index == 1) throw RequestException("Simulated interruption while reading backup")
            consumer(chunk)
        }
    }
}
