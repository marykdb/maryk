package io.maryk.app.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.ProcessResponse
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.rocksdb.RocksDBDataStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataExportVersionHistoryTest {
    @Test
    fun preservesNestedSetReplacementsAcrossAllHistoryFormats() = runBlocking {
        val model = NestedSetExportHistoryModel
        val models = mapOf(1u to model)
        val folder = Files.createTempDirectory("maryk-export-nested-set-history-")
        val source = RocksDBDataStore.open(relativePath = folder.resolve("source").toString(), keepAllVersions = true, dataModelsById = models)
        try {
            val initial = model.create { id with 1u; members with mapOf("slot" to setOf("old")) }
            val key = model.key(initial)
            val added = source.execute(model.add(initial)).statuses.single() as AddSuccess
            val replacement = mapOf("slot" to setOf("new"))
            val changed = source.execute(model.change(key.change(Change(model.members.ref() with replacement))))
                .statuses.single() as ChangeSuccess
            val history = loadCompleteChangesForKey(source, model, key)!!
            val nestedAddition = history.changes.last().changes.filterIsInstance<SetChange>().single().setValueChanges.single()
            assertTrue(nestedAddition.reference is MapValueReference<*, *, *>)
            assertEquals(setOf("new"), nestedAddition.addValues)
            val revisions = listOf(added.version, changed.version)
            val expected = revisions.map { source.execute(model.get(key, toVersion = it)).values.single() }
            assertEquals(listOf(mapOf("slot" to setOf("old")), replacement), expected.map { it.values { members } })

            for (format in DataExportFormat.entries) {
                val destination = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
                try {
                    exportModelDataToFolder(source, model, format, folder.toString(), includeVersionHistory = true)
                    val path = folder.resolve(dataExportFileName(model, format, includeVersionHistory = true)).toString()
                    val context = buildRequestContext(model)
                    val scope = detectImportScopeFromPath(path, format, context)
                    assertTrue(detectVersionedImport(path, format, context), format.label)
                    assertEquals(ImportResult(1, 0), importVersionedDataFromFile(destination, model, format, scope, path), format.label)
                    val restored = revisions.map { destination.execute(model.get(key, toVersion = it)).values.single() }
                    assertEquals(expected, restored, format.label)
                    assertEquals(expected.last(), destination.execute(model.get(key)).values.single(), format.label)
                } finally {
                    destination.close()
                }
            }
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun pagedHistoryExportRejectsARecordThatLandsBehindTheCursor() = runBlocking {
        checkPagedExportDuringReplication(history = true)
    }

    @Test
    fun pagedCurrentExportRejectsARecordThatLandsBehindTheCursor() = runBlocking {
        checkPagedExportDuringReplication(history = false)
    }

    @Test
    fun pagedExportCanPublishWhenTheNewRecordIsAboveTheCutoff() = runBlocking {
        checkPagedExportDuringReplication(history = true, aboveCutoff = true)
    }

    @Test
    fun currentRowExportFailsWhenTheRecordDisappeared() = runBlocking {
        val model = ExportHistoryModel
        val folder = Files.createTempDirectory("maryk-export-missing-row-")
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val key = model.key(model.create { id with 12u; number with 42u })
            val destination = folder.resolve(rowDataExportFileName(model, "12", DataExportFormat.YAML, false))
            Files.writeString(destination, "previous row export")
            assertFailsWith<RequestException> {
                exportRowDataToFolder(store, model, key, "12", DataExportFormat.YAML, folder.toString())
            }
            assertEquals("previous row export", Files.readString(destination))
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    private suspend fun checkPagedExportDuringReplication(history: Boolean, aboveCutoff: Boolean = false) {
        val model = ExportHistoryModel
        val folder = Files.createTempDirectory("maryk-export-late-record-")
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val records = (2u..252u).map { idValue -> model.create { id with idValue; number with idValue } }
            val existing = source.execute(model.add(*records.toTypedArray())).statuses.map { it as AddSuccess }
            val cutoff = existing.maxOf { it.version } + 1uL
            val replicationVersion = if (aboveCutoff) cutoff + 1uL else cutoff
            val late = model.create { id with 1u; number with 1u }
            val key = model.key(late)
            var injected = false
            val store = object : IsDataStore by source {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request !is ScanRequest<*>) return source.execute(request)
                    val page = source.execute(request)
                    if (!injected) {
                        injected = true
                        assertEquals(existing.first().key, page.values.first().key)
                        assertTrue(page.nextCursor != null)
                        source.processUpdate(UpdateResponse(model, AdditionUpdate(key, replicationVersion, replicationVersion, 0, false, late)))
                        assertEquals(replicationVersion, source.execute(model.get(key)).values.single().lastVersion)
                    }
                    return page as RP
                }
            }
            val destination = folder.resolve(dataExportFileName(model, DataExportFormat.YAML, history))
            Files.writeString(destination, "previous export")
            if (aboveCutoff) {
                exportModelDataToFolder(store, model, DataExportFormat.YAML, folder.toString(), history, cutoff)
                val exported = Files.readString(destination).lineSequence().map(String::trim).toList()
                assertTrue("id: 252" in exported)
                assertFalse("id: 1" in exported)
            } else {
                assertFailsWith<RequestException> {
                    exportModelDataToFolder(store, model, DataExportFormat.YAML, folder.toString(), history, cutoff)
                }
                assertEquals("previous export", Files.readString(destination))
            }
            assertTrue(injected)
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyExportExcludesARecordChangeAtTheCapturedBoundary() = runBlocking {
        val folder = Files.createTempDirectory("maryk-export-exclusive-boundary-")
        val model = ExportHistoryModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val added = source.execute(model.add(model.create { id with 15u; number with 2u })).statuses.single() as AddSuccess
            var boundary: ULong? = null
            val store = object : SnapshotVersionProvider, IsDataStore by source {
                override suspend fun captureSnapshotVersion(): ULong {
                    val cutoff = source.captureSnapshotVersion()
                    source.processUpdate(UpdateResponse(model, ChangeUpdate(
                        added.key, cutoff, 0, listOf(Change(model.number.ref() with 3u)),
                    )))
                    assertEquals(cutoff, source.execute(model.get(added.key)).values.single().lastVersion)
                    boundary = cutoff
                    return cutoff
                }
            }
            exportModelDataToFolder(store, model, DataExportFormat.YAML, folder.toString(), true)
            val output = Files.readString(folder.resolve(dataExportFileName(model, DataExportFormat.YAML, true)))
            assertTrue(output.contains("version: ${added.version}"))
            assertTrue(!output.contains("version: ${requireNotNull(boundary)}"), output)
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyModelExportChecksThatReadableRecordsAreCoveredByTheScan() = runBlocking {
        val folder = Files.createTempDirectory("maryk-export-missing-directory-")
        val model = ExportHistoryModel
        val delegate = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val added = delegate.execute(model.add(model.create { id with 15u; number with 2u })).statuses.single() as AddSuccess
            var verifiedAt: ULong? = null
            val store = object : HistoryBackupCoverage, IsDataStore by delegate {
                override suspend fun verifyHistoryBackupCoverage(model: IsRootDataModel, toVersion: ULong) {
                    verifiedAt = toVersion
                    throw StorageException("Readable record missing from the scan")
                }

                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = delegate.execute(request)
                    if (request is ScanRequest<*>) return (response as ValuesResponse<DM>).copy(values = emptyList()) as RP
                    return response
                }
            }
            val destination = folder.resolve(dataExportFileName(model, DataExportFormat.YAML, true))
            Files.writeString(destination, "previous export")
            assertFailsWith<StorageException> {
                exportModelDataToFolder(store, model, DataExportFormat.YAML, folder.toString(), true, added.version)
            }
            assertEquals(added.version, verifiedAt)
            assertEquals("previous export", Files.readString(destination))
        } finally {
            delegate.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun versionedExportKeepsDenseAndSparseChangesAtTheSameRevision() = runBlocking {
        val folder = Files.createTempDirectory("maryk-export-sparse-history-")
        val model = ExportHistoryModel
        val store = RocksDBDataStore.open(
            relativePath = folder.toString(),
            keepAllVersions = true,
            dataModelsById = mapOf(1u to model),
        )
        try {
            val created = store.execute(model.add(model.create {
                id with 13u
                number with 0u
            })).statuses.single() as AddSuccess
            val key = created.key
            val early = store.execute(model.change(key.change(Change(
                model.number.ref() with 1u, model.sparse.ref() with 11u,
            )))).statuses.single() as ChangeSuccess
            val versions = mutableListOf(created.version, early.version)
            for (n in 2u..1004u) {
                val result = store.execute(model.change(key.change(Change(model.number.ref() with n))))
                versions += (result.statuses.single() as ChangeSuccess).version
            }
            store.execute(model.delete(key))
            val history = loadCompleteChangesForKey(store, model, key, versions.last())!!
            assertEquals(versions, history.changes.map { it.version })
            val earlyFields = history.changes[1].changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }
            assertEquals(setOf(model.number.ref(), model.sparse.ref()), earlyFields.map { it.reference }.toSet())
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun aDiscoveredRecordWithMissingHistoryFailsWithoutReplacingTheExport() = runBlocking {
        val folder = Files.createTempDirectory("maryk-export-missing-history-")
        val model = ExportHistoryModel
        val delegate = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            delegate.execute(model.add(model.create { id with 15u; number with 2u }))
            val store = object : IsDataStore by delegate {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request is GetChangesRequest<*>) return ChangesResponse(request.dataModel, emptyList()) as RP
                    return delegate.execute(request)
                }
            }
            val destination = folder.resolve(dataExportFileName(model, DataExportFormat.YAML, true))
            Files.writeString(destination, "previous export")
            assertFailsWith<RequestException> {
                exportModelDataToFolder(store, model, DataExportFormat.YAML, folder.toString(), true, ULong.MAX_VALUE)
            }
            assertEquals("previous export", Files.readString(destination))

            val key = model.key(model.create { id with 15u; number with 2u })
            val rowDestination = folder.resolve(rowDataExportFileName(model, "15", DataExportFormat.YAML, true))
            Files.writeString(rowDestination, "previous row export")
            assertFailsWith<RequestException> {
                exportRowDataToFolder(store, model, key, "15", DataExportFormat.YAML, folder.toString(), true, ULong.MAX_VALUE)
            }
            assertEquals("previous row export", Files.readString(rowDestination))
        } finally {
            delegate.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyExportRejectsAMissingRevisionAtTheRequestedCutoff() = runBlocking {
        val folder = Files.createTempDirectory("maryk-export-cutoff-")
        val model = ExportHistoryModel
        val delegate = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val added = delegate.execute(model.add(model.create { id with 15u; number with 2u })).statuses.single() as AddSuccess
            val cutoff = (delegate.execute(model.change(
                added.key.change(Change(model.number.ref() with 3u)),
            )).statuses.single() as ChangeSuccess).version
            delegate.execute(model.change(added.key.change(Change(model.number.ref() with 4u))))
            val missingRevision = object : IsDataStore by delegate {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = delegate.execute(request)
                    if (request is GetChangesRequest<*>) {
                        val history = response as ChangesResponse<ExportHistoryModel>
                        return history.copy(changes = history.changes.map { record ->
                            record.copy(changes = record.changes.filter { it.version != cutoff })
                        }) as RP
                    }
                    return response
                }
            }
            val destination = folder.resolve(dataExportFileName(model, DataExportFormat.YAML, true))
            Files.writeString(destination, "previous export")
            assertFailsWith<RequestException> {
                exportModelDataToFolder(missingRevision, model, DataExportFormat.YAML, folder.toString(), true, cutoff)
            }
            assertEquals("previous export", Files.readString(destination))
        } finally {
            delegate.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun currentStateRowExportUsesExplicitVersionForEveryFormat() = runBlocking {
        val values = ExportHistoryModel.create {
            id with 5u
            number with 12u
        }
        val key = ExportHistoryModel.key(values)
        val requestedToVersions = mutableListOf<ULong?>()
        val store = object : IsDataStore {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions = true
            override val keepUpdateHistoryIndex = false
            override val supportsFuzzyQualifierFiltering = false
            override val supportsSubReferenceFiltering = false

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                check(request is GetRequest<*>)
                requestedToVersions += request.toVersion
                check(!request.filterSoftDeleted)
                return ValuesResponse(
                    dataModel = request.dataModel,
                    values = listOf(
                        ValuesWithMetaData(key, values, 1uL, 77uL, isDeleted = false),
                    ) as List<ValuesWithMetaData<DM>>,
                ) as RP
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }
        val folder = Files.createTempDirectory("maryk-export-row-version-")
        try {
            DataExportFormat.entries.forEach { format ->
                exportRowDataToFolder(
                    dataStore = store,
                    model = ExportHistoryModel,
                    key = key,
                    keyText = "5",
                    format = format,
                    folder = folder.toString(),
                    toVersion = 77uL,
                )
            }

            assertEquals(listOf<ULong?>(77uL, 77uL, 77uL), requestedToVersions)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun versionedRowExportUsesExplicitVersionWithoutCapturingSnapshot() = runBlocking {
        val values = ExportHistoryModel.create {
            id with 6u
            number with 11u
        }
        val key = ExportHistoryModel.key(values)
        var requestedToVersion: ULong? = null
        val store = object : IsDataStore, SnapshotVersionProvider {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString: Map<String, UInt> = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions = true
            override val keepUpdateHistoryIndex = false
            override val supportsFuzzyQualifierFiltering = false
            override val supportsSubReferenceFiltering = false

            override suspend fun captureSnapshotVersion(): ULong = error("Explicit boundary must not capture a snapshot")

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                if (request is GetRequest<*>) return ValuesResponse(
                    ExportHistoryModel, listOf(ValuesWithMetaData(key, values, 77uL, 77uL, isDeleted = false)),
                ) as RP
                check(request is GetChangesRequest<*>)
                requestedToVersion = request.toVersion
                return ChangesResponse(
                    dataModel = request.dataModel,
                    changes = listOf(
                        DataObjectVersionedChange(
                            key = key,
                            changes = listOf(VersionedChanges(77uL, listOf(ObjectCreate))),
                        )
                    ),
                ) as RP
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }
        val folder = Files.createTempDirectory("maryk-export-row-history-version-")
        try {
            exportRowDataToFolder(
                dataStore = store,
                model = ExportHistoryModel,
                key = key,
                keyText = "6",
                format = DataExportFormat.YAML,
                folder = folder.toString(),
                includeVersionHistory = true,
                toVersion = 77uL,
            )

            assertEquals(77uL, requestedToVersion)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedModelExportPreservesExistingDestination() = runBlocking {
        val store = object : IsDataStore {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions = false
            override val keepUpdateHistoryIndex = false
            override val supportsFuzzyQualifierFiltering = false
            override val supportsSubReferenceFiltering = false

            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP = throw IllegalStateException("Source scan failed")

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }
        val folder = Files.createTempDirectory("maryk-export-preserve-destination-")
        val destination = folder.resolve(dataExportFileName(ExportHistoryModel, DataExportFormat.JSON, false))
        try {
            Files.writeString(destination, "existing export\n")

            assertFailsWith<IllegalStateException> {
                exportModelDataToFolder(
                    dataStore = store,
                    model = ExportHistoryModel,
                    format = DataExportFormat.JSON,
                    folder = folder.toString(),
                )
            }

            assertEquals("existing export\n", Files.readString(destination))
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun completeHistoryRestoresCreationValuesAfterNormalizedChangePage() = runBlocking {
        val initialValues = ExportHistoryModel.create {
            id with 10u
            number with 50u
        }
        val key = ExportHistoryModel.key(initialValues)
        val store = object : IsDataStore {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions = true
            override val keepUpdateHistoryIndex = false
            override val supportsFuzzyQualifierFiltering = false
            override val supportsSubReferenceFiltering = false

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP = when (request) {
                is GetChangesRequest<*> -> ChangesResponse(
                    dataModel = request.dataModel,
                    changes = listOf(
                        DataObjectVersionedChange(
                            key = key,
                            changes = listOf(
                                VersionedChanges(1uL, listOf(ObjectCreate)),
                                VersionedChanges(
                                    2uL,
                                    listOf(Change(ExportHistoryModel.ref { number } with 51u)),
                                ),
                            ),
                        )
                    ),
                ) as RP
                is GetRequest<*> -> ValuesResponse(
                    dataModel = request.dataModel,
                    values = listOf(
                        ValuesWithMetaData(key, initialValues, 1uL, 1uL, isDeleted = true),
                    ) as List<ValuesWithMetaData<DM>>,
                ) as RP
                else -> throw NotImplementedError("Unexpected request: ${request::class.simpleName}")
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }

        val history = loadCompleteChangesForKey(store, ExportHistoryModel, key)

        assertTrue(ObjectSoftDeleteChange(true) in history!!.changes.first().changes)
        assertEquals(
            50u,
            history.changes.first().changes
                .filterIsInstance<Change>()
                .flatMap { it.referenceValuePairs }
                .single { it.reference == ExportHistoryModel.ref { number } }
                .value,
        )
    }

    @Test
    fun versionedRowExportUsesCapturedSnapshotVersion() = runBlocking {
        val values = ExportHistoryModel.create {
            id with 6u
            number with 11u
        }
        val key = ExportHistoryModel.key(values)
        var requestedToVersion: ULong? = null
        val store = object : IsDataStore, SnapshotVersionProvider {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString: Map<String, UInt> = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions: Boolean = true
            override val keepUpdateHistoryIndex: Boolean = false
            override val supportsFuzzyQualifierFiltering: Boolean = false
            override val supportsSubReferenceFiltering: Boolean = false

            override suspend fun captureSnapshotVersion() = 123uL

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                if (request is GetRequest<*>) return ValuesResponse(
                    ExportHistoryModel, listOf(ValuesWithMetaData(key, values, 1uL, 1uL, isDeleted = false)),
                ) as RP
                check(request is GetChangesRequest<*>)
                requestedToVersion = request.toVersion
                return ChangesResponse(
                    dataModel = request.dataModel,
                    changes = listOf(
                        DataObjectVersionedChange(
                            key = key,
                            changes = listOf(VersionedChanges(1uL, listOf(ObjectCreate))),
                        )
                    ),
                ) as RP
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }
        val folder = Files.createTempDirectory("maryk-export-row-snapshot-")
        try {
            exportRowDataToFolder(
                dataStore = store,
                model = ExportHistoryModel,
                key = key,
                keyText = "6",
                format = DataExportFormat.YAML,
                folder = folder.toString(),
                includeVersionHistory = true,
            )

            assertEquals(122uL, requestedToVersion)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun versionHistoryExportIncludesSoftDeletedRecords() = runBlocking {
        val store = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ExportHistoryModel),
        )
        val folder = Files.createTempDirectory("maryk-export-deleted-history-")
        try {
            val values = ExportHistoryModel.create {
                id with 8u
                number with 21u
            }
            val key = ExportHistoryModel.key(values)
            store.execute(ExportHistoryModel.add(values))
            store.execute(ExportHistoryModel.delete(key))

            exportModelDataToFolder(
                dataStore = store,
                model = ExportHistoryModel,
                format = DataExportFormat.YAML,
                folder = folder.toString(),
                includeVersionHistory = true,
            )

            val output = Files.readString(
                folder.resolve(dataExportFileName(ExportHistoryModel, DataExportFormat.YAML, true))
            )
            assertTrue(output.contains("!ObjectDelete"))
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun currentStateExportStillWorksWithoutVersionHistory() = runBlocking {
        val store = InMemoryDataStore.open(
            keepAllVersions = false,
            dataModelsById = mapOf(1u to ExportHistoryModel),
        )
        val folder = Files.createTempDirectory("maryk-export-current-")
        try {
            store.execute(
                ExportHistoryModel.add(
                    ExportHistoryModel.create {
                        id with 9u
                        number with 17u
                    }
                )
            )

            exportModelDataToFolder(
                dataStore = store,
                model = ExportHistoryModel,
                format = DataExportFormat.YAML,
                folder = folder.toString(),
            )

            val output = Files.readString(folder.resolve(dataExportFileName(ExportHistoryModel, DataExportFormat.YAML, false)))
            assertTrue(output.contains("number: 17"))
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun exportModelDataWithVersionHistoryWritesHistoricChanges() {
        val values = ExportHistoryModel.create {
            id with 7u
            number with 42u
        }
        val key = ExportHistoryModel.key(values)
        val store = object : IsDataStore {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString: Map<String, UInt> = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions: Boolean = true
            override val keepUpdateHistoryIndex: Boolean = false
            override val supportsFuzzyQualifierFiltering: Boolean = false
            override val supportsSubReferenceFiltering: Boolean = false

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                return when (request) {
                    is ScanRequest<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        val scanValues = listOf(
                            ValuesWithMetaData(
                                key = key,
                                values = values,
                                firstVersion = 1uL,
                                lastVersion = 1uL,
                                isDeleted = false,
                            )
                        ) as List<ValuesWithMetaData<DM>>
                        ValuesResponse(
                            dataModel = request.dataModel,
                            values = scanValues,
                        ) as RP
                    }
                    is GetRequest<*> -> ValuesResponse(
                        ExportHistoryModel, listOf(ValuesWithMetaData(key, values, 1uL, 1uL, isDeleted = false)),
                    ) as RP
                    is GetChangesRequest<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        ChangesResponse(
                            dataModel = request.dataModel,
                            changes = listOf(
                                DataObjectVersionedChange(
                                    key = key,
                                    changes = listOf(
                                        VersionedChanges(
                                            version = 1uL,
                                            changes = listOf(ObjectCreate),
                                        )
                                    )
                                )
                            )
                        ) as RP
                    }
                    else -> throw NotImplementedError("Unexpected request: ${request::class.simpleName}")
                }
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }

        val folder = Files.createTempDirectory("maryk-export-history-")
        try {
            runBlocking {
                exportModelDataToFolder(
                    dataStore = store,
                    model = ExportHistoryModel,
                    format = DataExportFormat.YAML,
                    folder = folder.toString(),
                    includeVersionHistory = true,
                    snapshotVersion = ULong.MAX_VALUE,
                )
            }

            val output = Files.readString(folder.resolve(dataExportFileName(ExportHistoryModel, DataExportFormat.YAML, true)))
            assertTrue(output.contains("changes:"))
            assertTrue(output.contains("!ObjectCreate"))
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun exportModelDataWithVersionHistoryFallsBackToSingleVersionRequest() {
        val values = ExportHistoryModel.create {
            id with 7u
            number with 42u
        }
        val key = ExportHistoryModel.key(values)
        val updatedValues = ExportHistoryModel.create {
            id with 7u
            number with 43u
        }
        val store = object : IsDataStore {
            override val dataModelsById: Map<UInt, IsRootDataModel> = mapOf(1u to ExportHistoryModel)
            override val dataModelIdsByString: Map<String, UInt> = mapOf(ExportHistoryModel.Meta.name to 1u)
            override val keepAllVersions: Boolean = true
            override val keepUpdateHistoryIndex: Boolean = false
            override val supportsFuzzyQualifierFiltering: Boolean = false
            override val supportsSubReferenceFiltering: Boolean = false

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                return when (request) {
                    is ScanRequest<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        ValuesResponse(
                            dataModel = request.dataModel,
                            values = listOf(
                                ValuesWithMetaData(
                                    key = key,
                                    values = updatedValues,
                                    firstVersion = 1uL,
                                    lastVersion = 2uL,
                                    isDeleted = false,
                                )
                            ) as List<ValuesWithMetaData<DM>>,
                        ) as RP
                    }
                    is GetRequest<*> -> {
                        val atCreation = request.toVersion == 1uL
                        val record = if (atCreation) ValuesWithMetaData(key, values, 1uL, 1uL, isDeleted = false)
                            else ValuesWithMetaData(key, updatedValues, 1uL, 2uL, isDeleted = false)
                        ValuesResponse(ExportHistoryModel, listOf(record)) as RP
                    }
                    is GetChangesRequest<*> -> {
                        if (request.maxVersions > 1u) {
                            throw IllegalStateException("backend only accepts maxVersions=1")
                        }
                        val history = listOf(
                            VersionedChanges(1uL, listOf(ObjectCreate)),
                            VersionedChanges(2uL, listOf(Change(ExportHistoryModel.ref { number } with 43u))),
                        )
                        val boundary = request.toVersion ?: ULong.MAX_VALUE
                        ChangesResponse(
                            ExportHistoryModel,
                            listOf(DataObjectVersionedChange(key, changes = history.filter { it.version <= boundary })),
                        ) as RP
                    }
                    else -> throw NotImplementedError("Unexpected request: ${request::class.simpleName}")
                }
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> = throw NotImplementedError("Not used")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>,
            ): ProcessResponse<DM> = throw NotImplementedError("Not used")

            override suspend fun close() = Unit
            override suspend fun closeAllListeners() = Unit
        }

        val folder = Files.createTempDirectory("maryk-export-history-fallback-")
        try {
            runBlocking {
                exportModelDataToFolder(
                    dataStore = store,
                    model = ExportHistoryModel,
                    format = DataExportFormat.YAML,
                    folder = folder.toString(),
                    includeVersionHistory = true,
                    snapshotVersion = ULong.MAX_VALUE,
                )
            }

            val output = Files.readString(folder.resolve(dataExportFileName(ExportHistoryModel, DataExportFormat.YAML, true)))
            assertTrue(output.contains("changes:"))
            assertTrue(output.contains("version: 1"))
            assertTrue(output.contains("version: 2"))
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
}

private object ExportHistoryModel : RootDataModel<ExportHistoryModel>(
    keyDefinition = {
        ExportHistoryModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val number by number(index = 2u, type = UInt32)
    val sparse by number(index = 3u, type = UInt32, required = false)
}

private object NestedSetExportHistoryModel : RootDataModel<NestedSetExportHistoryModel>(
    keyDefinition = { NestedSetExportHistoryModel.id.ref() },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val members by map(
        index = 2u,
        keyDefinition = StringDefinition(),
        valueDefinition = SetDefinition(valueDefinition = StringDefinition()),
    )
}
