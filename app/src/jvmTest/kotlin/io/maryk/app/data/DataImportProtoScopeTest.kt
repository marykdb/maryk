package io.maryk.app.data

import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.RequestException
import maryk.core.models.RootDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.asValues
import maryk.core.models.key
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.createRequestContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.scan
import maryk.core.protobuf.WriteCache
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.json.JsonWriter
import maryk.yaml.YamlWriter
import java.nio.file.Files
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DataImportProtoScopeTest {
    @Test
    fun detectsAndImportsEmptyProtoModelExports() = runBlocking {
        val model = ProtoScopeModel
        val format = DataExportFormat.PROTO
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-empty-proto-export-")
        try {
            for (history in listOf(false, true)) {
                exportModelDataToFolder(source, model, format, folder.toString(), includeVersionHistory = history)
                val path = folder.resolve(dataExportFileName(model, format, includeVersionHistory = history))
                val context = buildRequestContext(model)
                val snapshot = ImportSnapshot.read(path.toString())
                val scope = detectImportScope(snapshot, format, context)
                assertEquals(DataImportScope.MULTIPLE, scope, "history=$history")
                assertEquals(history, detectVersionedImport(snapshot, format, context))
                val beforeWrite = { error("An empty import dispatched a write") }
                val result = if (history) {
                    importVersionedDataFromSnapshot(source, model, format, scope, snapshot, beforeWrite)
                } else {
                    importDataFromSnapshot(source, model, format, scope, snapshot, beforeWrite)
                }
                assertEquals(ImportResult(0, 0), result)
                val legacyMarker = "\u0000Maryk-data".encodeToByteArray() + (if (history) 2 else 1).toByte()
                Files.write(path, legacyMarker)
                val legacySnapshot = ImportSnapshot.read(path.toString())
                val legacyResult = if (history) {
                    importVersionedDataFromSnapshot(source, model, format, scope, legacySnapshot, beforeWrite)
                } else {
                    importDataFromSnapshot(source, model, format, scope, legacySnapshot, beforeWrite)
                }
                assertEquals(ImportResult(0, 0), legacyResult)
            }
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsInvalidEmptyProtoModelCorpus() = runBlocking {
        val model = ProtoScopeModel
        val format = DataExportFormat.PROTO
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-invalid-empty-proto-export-")
        val invalid = folder.resolve("invalid.proto")
        try {
            assertFailsWith<IllegalArgumentException> {
                Files.write(invalid, byteArrayOf())
                importDataFromFile(source, model, format, DataImportScope.MULTIPLE, invalid.toString())
            }
            for (history in listOf(false, true)) {
                exportModelDataToFolder(source, model, format, folder.toString(), includeVersionHistory = history)
                val path = folder.resolve(dataExportFileName(model, format, includeVersionHistory = history))
                val marker = Files.readAllBytes(path)
                suspend fun importEmpty(scope: DataImportScope, versioned: Boolean = history) {
                    if (versioned) {
                        importVersionedDataFromFile(source, model, format, scope, invalid.toString())
                    } else {
                        importDataFromFile(source, model, format, scope, invalid.toString())
                    }
                }
                for (malformed in listOf(byteArrayOf(), marker.copyOf(marker.size - 1), marker + 0.toByte())) {
                    Files.write(invalid, malformed)
                    assertFailsWith<IllegalArgumentException> { importEmpty(DataImportScope.MULTIPLE) }
                }
                Files.write(invalid, marker)
                assertFailsWith<IllegalArgumentException> { importEmpty(DataImportScope.SINGLE) }
                assertFailsWith<IllegalArgumentException> { importEmpty(DataImportScope.MULTIPLE, versioned = !history) }
            }
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun importsExportedYamlWithAnnotatedDocumentStarts() = runBlocking {
        val model = ProtoScopeModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-import-annotated-yaml-")
        try {
            source.execute(model.add(model.create { id with 1u; number with 10u }, model.create { id with 2u; number with 20u }))
            for (history in listOf(false, true)) {
                exportModelDataToFolder(source, model, DataExportFormat.YAML, folder.toString(), includeVersionHistory = history)
                val path = folder.resolve(dataExportFileName(model, DataExportFormat.YAML, history))
                val annotated = "# Export notes\n" + Files.readString(path).replace("---\n", "--- # record\n")
                assertTrue(annotated.contains("--- # record"))
                Files.writeString(path, annotated)
                val snapshot = ImportSnapshot.read(path.toString())
                assertEquals(DataImportScope.MULTIPLE, detectImportScope(snapshot, DataExportFormat.YAML))
                val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
                try {
                    val result = if (history) {
                        importVersionedDataFromSnapshot(target, model, DataExportFormat.YAML, DataImportScope.MULTIPLE, snapshot)
                    } else {
                        importDataFromSnapshot(target, model, DataExportFormat.YAML, DataImportScope.MULTIPLE, snapshot)
                    }
                    assertEquals(ImportResult(imported = 2, failed = 0), result)
                    val rows = target.execute(model.scan(allowTableScan = true)).values
                    assertEquals(listOf(10u, 20u), rows.map { it.values[model.number.ref()] })
                } finally {
                    target.close()
                }
            }
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun singleYamlImportRejectsExtraDocumentsBeforeWriting() = runBlocking {
        val model = ProtoScopeModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-import-extra-document-")
        try {
            source.execute(model.add(model.create { id with 1u; number with 10u }, model.create { id with 2u; number with 20u }))
            for (history in listOf(false, true)) {
                exportModelDataToFolder(source, model, DataExportFormat.YAML, folder.toString(), includeVersionHistory = history)

                val path = folder.resolve(dataExportFileName(model, DataExportFormat.YAML, history)).toString()
                val failure = assertFailsWith<IllegalArgumentException> {
                    if (history) importVersionedDataFromFile(target, model, DataExportFormat.YAML, DataImportScope.SINGLE, path)
                    else importDataFromFile(target, model, DataExportFormat.YAML, DataImportScope.SINGLE, path)
                }
                assertEquals("Expected a single YAML record", failure.message)
                assertTrue(target.execute(model.scan(allowTableScan = true)).values.isEmpty())
            }
        } finally {
            source.close()
            target.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun currentRowImportRejectsFieldsMissingFromTheTargetModel() = runBlocking {
        val sourceModel = AmbiguousProtoScopeModel
        val targetModel = ProtoScopeModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to sourceModel))
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to targetModel))
        val folder = Files.createTempDirectory("maryk-import-unmapped-field-")
        try {
            source.execute(sourceModel.add(sourceModel.create { id with 7u; number with 42u; label with "retain me" }))
            for (format in DataExportFormat.entries) {
                exportModelDataToFolder(source, sourceModel, format, folder.toString())
                val path = folder.resolve(dataExportFileName(sourceModel, format, false))
                val failure = assertFailsWith<Exception>(format.label) {
                    importDataFromFile(target, targetModel, format, DataImportScope.MULTIPLE, path.toString())
                }
                assertTrue(generateSequence<Throwable>(failure) { it.cause }.any {
                    it.message.orEmpty().contains(if (format == DataExportFormat.PROTO) "schema does not match" else "without data loss")
                }, format.label)
                assertTrue(target.execute(targetModel.scan(allowTableScan = true)).values.isEmpty(), format.label)
            }
        } finally {
            source.close()
            target.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyImportRejectsARecordWithoutCreationEvidence() = runBlocking {
        val model = ProtoScopeModel
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val path = Files.createTempFile("maryk-incomplete-history-", ".json")
        try {
            val key = model.key(model.create { id with 7u; number with 42u })
            val incomplete = DataObjectVersionedChange<IsRootDataModel>(key, changes = listOf(
                VersionedChanges(102uL, listOf(Change(model.id.ref() with 7u, model.number.ref() with 42u))),
            ))
            val context = model.createRequestContext()
            Files.writeString(path, buildString {
                DataObjectVersionedChange.Serializer.writeJson(
                    DataObjectVersionedChange.asValues(incomplete, context),
                    JsonWriter { append(it) },
                    context,
                )
            })

            assertFailsWith<RequestException> {
                importVersionedDataFromFile(store, model, DataExportFormat.JSON, DataImportScope.SINGLE, path.toString())
            }
            assertTrue(store.execute(model.get(key)).values.isEmpty())
        } finally {
            store.close()
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun historyImportAppliesCollectionDeltasAtCreation() = runBlocking {
        val model = CollectionHistoryImportModel
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val path = Files.createTempFile("maryk-collection-history-", ".json")
        try {
            val key = model.key(model.create { id with 7u })
            val items = model.items.ref()
            val members = model.members.ref()
            val record = DataObjectVersionedChange(key, changes = listOf(
                VersionedChanges(102uL, listOf(
                    ObjectCreate,
                    Change(model.id.ref() with 7u, items with listOf("first"), members with setOf("first")),
                    ListChange(items.change(addValuesToEnd = listOf("second"))),
                    SetChange(members.change(addValues = setOf("second"))),
                )),
            ))
            val context = model.createRequestContext()
            Files.writeString(path, buildString {
                DataObjectVersionedChange.Serializer.writeJson(
                    DataObjectVersionedChange.asValues(record, context),
                    JsonWriter { append(it) },
                    context,
                )
            })

            assertTrue(detectVersionedImport(path.toString(), DataExportFormat.JSON, context))
            assertEquals(ImportResult(1, 0), importVersionedDataFromFile(
                store, model, DataExportFormat.JSON, DataImportScope.SINGLE, path.toString(),
            ))
            val restored = store.execute(model.get(key, toVersion = 102uL)).values.single()
            assertEquals(102uL, restored.firstVersion)
            assertEquals(102uL, restored.lastVersion)
            assertEquals(
                listOf("first", "second") to setOf("first", "second"),
                restored.values[items] to restored.values[members],
            )
        } finally {
            store.close()
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun importingASoftDeletedRowPreservesDeletionOrFailsBeforeWriting() = runBlocking {
        val model = ProtoScopeModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val values = model.create { id with 7u; number with 42u }
        val key = model.key(values)
        try {
            source.processUpdate(UpdateResponse(model, AdditionUpdate(key, 10uL, 10uL, 0, true, values)))
            for (format in DataExportFormat.entries) {
                val destination = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
                val folder = Files.createTempDirectory("maryk-deleted-row-")
                try {
                    fun exportedPath() = Files.list(folder).use { it.findFirst().get().toString() }
                    exportRowDataToFolder(source, model, key, "7", format, folder.toString())
                    assertFailsWith<IllegalArgumentException> {
                        importDataFromFile(destination, model, format, DataImportScope.SINGLE, exportedPath())
                    }
                    assertTrue(destination.execute(model.get(key, filterSoftDeleted = false)).values.isEmpty())
                    Files.delete(folder.resolve(exportedPath()))
                    exportRowDataToFolder(source, model, key, "7", format, folder.toString(), includeVersionHistory = true)
                    assertEquals(ImportResult(1, 0), importVersionedDataFromFile(destination, model, format, DataImportScope.SINGLE, exportedPath()))
                    assertTrue(destination.execute(model.get(key, filterSoftDeleted = false)).values.single().isDeleted)
                } finally {
                    destination.close()
                    folder.toFile().deleteRecursively()
                }
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun writeGuardRejectsCurrentAndVersionedImportsAfterPreflightForEveryFormat() = runBlocking {
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to ProtoScopeModel))
        val destination = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to ProtoScopeModel))
        val folder = Files.createTempDirectory("maryk-import-write-guard-")
        try {
            source.execute(ProtoScopeModel.add(ProtoScopeModel.create { id with 7u; number with 42u }))
            for (format in DataExportFormat.entries) for (history in listOf(false, true)) {
                exportModelDataToFolder(source, ProtoScopeModel, format, folder.toString(), includeVersionHistory = history)

                val snapshot = ImportSnapshot.read(folder.resolve(dataExportFileName(ProtoScopeModel, format, history)).toString())
                var checks = 0
                val beforeWrite = { checks += 1; error("Time travel mode active.") }
                val failure = assertFailsWith<IllegalStateException> {
                    if (history) {
                        importVersionedDataFromSnapshot(destination, ProtoScopeModel, format, DataImportScope.MULTIPLE, snapshot, beforeWrite)
                    } else {
                        importDataFromSnapshot(destination, ProtoScopeModel, format, DataImportScope.MULTIPLE, snapshot, beforeWrite)
                    }
                }
                assertEquals("Time travel mode active.", failure.message)
                assertEquals(1, checks)
                assertTrue(destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values.isEmpty())
            }
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun versionedImportsUseAtomicVersionGroupsAndPreserveHistoryForEveryFormat() = runBlocking {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val folder = Files.createTempDirectory("maryk-import-versioned-routing-")
        try {
            val values = ProtoScopeModel.create {
                id with 7u
                number with 42u
            }
            val key = ProtoScopeModel.key(values)
            source.execute(ProtoScopeModel.add(values))
            source.execute(ProtoScopeModel.delete(key))
            val deletion = source.execute(ProtoScopeModel.get(key, filterSoftDeleted = false)).values.single().lastVersion
            val watermark = deletion + 2uL
            source.processUpdate(UpdateResponse(ProtoScopeModel, ChangeUpdate(key, watermark, 0, emptyList())))
            val expectedHistory = loadCompleteChangesForKey(source, ProtoScopeModel, key)
            assertEquals(watermark, expectedHistory?.changes?.last()?.version)

            DataExportFormat.entries.forEach { format ->
                val destination = InMemoryDataStore.open(
                    keepAllVersions = true,
                    dataModelsById = mapOf(1u to ProtoScopeModel),
                )
                try {
                    val restoredVersions = mutableListOf<ULong>()
                    val importStore = object : IsDataStore by destination, VersionedRestoreDataStore by destination {
                        override suspend fun restoreVersion(request: RestoreVersionRequest) {
                            destination.restoreVersion(request)
                            restoredVersions += request.version
                        }
                    }
                    exportModelDataToFolder(
                        dataStore = source,
                        model = ProtoScopeModel,
                        format = format,
                        folder = folder.toString(),
                        includeVersionHistory = true,
                    )
                    val path = folder.resolve(dataExportFileName(ProtoScopeModel, format, true))

                    assertEquals(
                        ImportResult(imported = 1, failed = 0),
                        importVersionedDataFromFile(
                            dataStore = importStore,
                            model = ProtoScopeModel,
                            format = format,
                            scope = DataImportScope.MULTIPLE,
                            path = path.toString(),
                        ),
                        format.label,
                    )
                    destination.processUpdate(UpdateResponse(ProtoScopeModel,
                        ChangeUpdate(key, watermark - 1uL, 0, listOf(Change(ProtoScopeModel.number.ref() with 73u)))))
                    val restored = destination.execute(ProtoScopeModel.get(key, filterSoftDeleted = false)).values.single()
                    assertEquals(42u to watermark, restored.values { number } to restored.lastVersion, format.label)
                    assertEquals(expectedHistory?.changes?.map { it.version }, restoredVersions, format.label)
                    assertEquals(expectedHistory, loadCompleteChangesForKey(destination, ProtoScopeModel, key), format.label)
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
    fun importsTheHighestAdmittedRecordRevision() = runBlocking {
        val model = ProtoScopeModel
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-history-exclusive-boundary-")
        try {
            val values = model.create { id with 17u; number with 90u }
            val key = model.key(values)
            val version = ULong.MAX_VALUE - 2uL
            source.processUpdate(UpdateResponse(model, AdditionUpdate(key, version, version, 0, false, values)))
            val original = source.execute(model.get(key, toVersion = version)).values
            assertEquals(version, original.single().lastVersion)
            for (format in DataExportFormat.entries) {
                val destination = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
                try {
                    exportModelDataToFolder(source, model, format, folder.toString(), includeVersionHistory = true, snapshotVersion = version)
                    val path = folder.resolve(dataExportFileName(model, format, true))
                    assertEquals(ImportResult(1, 0), importVersionedDataFromFile(
                        destination, model, format, DataImportScope.MULTIPLE, path.toString(),
                    ))
                    assertEquals(original, destination.execute(model.get(key, toVersion = version)).values)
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
    fun cancellationAfterDispatchDoesNotClaimSuccessOrDuplicateARecord() = runBlocking {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val folder = Files.createTempDirectory("maryk-cancelled-import-")
        try {
            val values = ProtoScopeModel.create { id with 1u; number with 1u }
            source.execute(ProtoScopeModel.add(values))
            exportModelDataToFolder(source, ProtoScopeModel, DataExportFormat.JSON, folder = folder.toString())
            val path = folder.resolve(dataExportFileName(ProtoScopeModel, DataExportFormat.JSON, false)).toString()
            val interrupted = object : IsDataStore by destination {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = destination.execute(request)
                    if (request is AddRequest<*>) throw CancellationException("cancelled after commit")
                    return response
                }
            }
            assertFailsWith<CancellationException> {
                importDataFromFile(interrupted, ProtoScopeModel, DataExportFormat.JSON, DataImportScope.MULTIPLE, path)
            }
            val original = destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values.single()
            assertEquals(ProtoScopeModel.key(values), original.key)
            assertEquals(ImportResult(imported = 0, failed = 1),
                importDataFromFile(destination, ProtoScopeModel, DataExportFormat.JSON, DataImportScope.MULTIPLE, path))
            assertEquals(listOf(original), destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values)
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun lostHistoryReplyReportsOnlyConfirmedCreations() = runBlocking {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val destination = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val folder = Files.createTempDirectory("maryk-import-versioned-partial-outcome-")
        try {
            source.execute(ProtoScopeModel.add(ProtoScopeModel.create { id with 1u; number with 1u }))
            source.execute(ProtoScopeModel.add(ProtoScopeModel.create { id with 2u; number with 2u }))
            exportModelDataToFolder(
                dataStore = source,
                model = ProtoScopeModel,
                format = DataExportFormat.JSON,
                folder = folder.toString(),
                includeVersionHistory = true,
            )
            val failingStore = object : IsDataStore by destination, VersionedRestoreDataStore by destination {
                var versionedUpdates = 0

                override suspend fun restoreVersion(request: RestoreVersionRequest) {
                    versionedUpdates += 1
                    destination.restoreVersion(request)
                    if (versionedUpdates == 2) error("second version group reply lost")
                }
            }
            val path = folder.resolve(dataExportFileName(ProtoScopeModel, DataExportFormat.JSON, true))

            val failure = assertFailsWith<ImportPartialFailure> {
                importVersionedDataFromFile(
                    dataStore = failingStore,
                    model = ProtoScopeModel,
                    format = DataExportFormat.JSON,
                    scope = DataImportScope.MULTIPLE,
                    path = path.toString(),
                )
            }

            assertEquals(ImportResult(imported = 1, failed = 0), failure.outcome)
            assertTrue(failure.outcomeUncertain)
            assertEquals(2, destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values.size)
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun restoresUniqueValueTransferInSourceVersionOrder() = runBlocking {
        val model = HistoryTransferModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val destination = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = models)
        val folder = Files.createTempDirectory("maryk-import-unique-transfer-")
        try {
            val original = model.create { id with 2u; name with "shared" }
            val next = model.create { id with 1u; name with "shared" }
            source.execute(model.add(original))
            source.execute(model.change(model.key(original).change(Change(model.name.ref() with "released"))))
            source.execute(model.add(next))
            exportModelDataToFolder(source, model, DataExportFormat.JSON, folder.toString(), includeVersionHistory = true)
            val path = folder.resolve(dataExportFileName(model, DataExportFormat.JSON, true))

            assertEquals(ImportResult(2, 0), importVersionedDataFromFile(
                destination, model, DataExportFormat.JSON, DataImportScope.MULTIPLE, path.toString(),
            ))
            assertEquals(listOf("shared", "released"), destination.execute(model.scan(allowTableScan = true)).values.map { it.values[model.name.ref()] })
            for (values in listOf(original, next)) {
                val key = model.key(values)
                assertEquals(loadCompleteChangesForKey(source, model, key), loadCompleteChangesForKey(destination, model, key))
            }
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun swappedAcknowledgementsKeepTheBatchUnconfirmed() = runBlocking {
        val model = ProtoScopeModel
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(dataModelsById = models)
        val destination = InMemoryDataStore.open(dataModelsById = models)
        val folder = Files.createTempDirectory("maryk-import-acknowledgements-")
        try {
            source.execute(model.add(model.create { id with 1u; number with 10u }, model.create { id with 2u; number with 20u }))
            exportModelDataToFolder(source, model, DataExportFormat.JSON, folder.toString())
            val mismatchedStore = object : IsDataStore by destination {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = destination.execute(request)
                    if (response !is AddResponse<*>) return response
                    @Suppress("UNCHECKED_CAST")
                    val typed = response as AddResponse<DM>
                    @Suppress("UNCHECKED_CAST")
                    return typed.copy(statuses = typed.statuses.reversed()) as RP
                }
            }
            val path = folder.resolve(dataExportFileName(model, DataExportFormat.JSON, false))
            val failure = assertFailsWith<ImportPartialFailure> {
                importDataFromFile(mismatchedStore, model, DataExportFormat.JSON, DataImportScope.MULTIPLE, path.toString())
            }
            assertEquals(ImportResult(0, 0), failure.outcome)
            assertTrue(failure.outcomeUncertain)
            assertEquals(2, destination.execute(model.scan(allowTableScan = true)).values.size)
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun lostReplyReportsUnconfirmedBatchAndRetryKeepsRecordIdentity() = runBlocking {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val folder = Files.createTempDirectory("maryk-import-partial-outcome-")
        try {
            source.execute(
                ProtoScopeModel.add(*Array(101) { index ->
                    ProtoScopeModel.create {
                        id with index.toUInt()
                        number with index.toUInt()
                    }
                }),
            )
            exportModelDataToFolder(
                dataStore = source,
                model = ProtoScopeModel,
                format = DataExportFormat.JSON,
                folder = folder.toString(),
            )
            val failingStore = object : IsDataStore by destination {
                var addCalls = 0

                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                    request: RQ,
                ): RP {
                    if (request is AddRequest<*>) {
                        addCalls += 1
                        if (addCalls == 2) {
                            destination.execute<DM, RQ, RP>(request)
                            throw IllegalStateException("second batch reply lost")
                        }
                    }
                    return destination.execute(request)
                }
            }
            val path = folder.resolve(dataExportFileName(ProtoScopeModel, DataExportFormat.JSON, false))

            val failure = assertFailsWith<ImportPartialFailure> {
                importDataFromFile(
                    dataStore = failingStore,
                    model = ProtoScopeModel,
                    format = DataExportFormat.JSON,
                    scope = DataImportScope.MULTIPLE,
                    path = path.toString(),
                )
            }

            assertEquals(ImportResult(imported = 100, failed = 0), failure.outcome)
            assertTrue(failure.outcomeUncertain)
            val beforeRetry = destination.execute(ProtoScopeModel.scan(allowTableScan = true, limit = 200u)).values
            assertEquals(101, beforeRetry.size)
            assertEquals(ImportResult(imported = 0, failed = 101), importDataFromFile(
                dataStore = destination, model = ProtoScopeModel, format = DataExportFormat.JSON,
                scope = DataImportScope.MULTIPLE, path = path.toString(),
            ))
            assertEquals(beforeRetry, destination.execute(ProtoScopeModel.scan(allowTableScan = true, limit = 200u)).values)
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun trailingYamlRecordDoesNotMutateTheDestination() = runBlocking {
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val values = ProtoScopeModel.create {
            id with 7u
            number with 42u
        }
        val requestContext = buildRequestContext(ProtoScopeModel)
        val record = ValuesWithMetaData(
            key = ProtoScopeModel.key(values),
            values = values,
            firstVersion = 1uL,
            lastVersion = 1uL,
            isDeleted = false,
        )
        val yaml = buildString {
            val writer = YamlWriter { append(it) }
            ValuesWithMetaData.Serializer.writeJson(
                ValuesWithMetaData.asValues(record, requestContext),
                writer,
                requestContext,
            )
        } + "\n...\ntrailing"
        val path = Files.createTempFile("maryk-import-trailing-", ".yaml")
        try {
            Files.writeString(path, yaml)

            assertFailsWith<IllegalArgumentException> {
                importDataFromFile(
                    dataStore = destination,
                    model = ProtoScopeModel,
                    format = DataExportFormat.YAML,
                    scope = DataImportScope.SINGLE,
                    path = path.toString(),
                )
            }
            assertTrue(destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            destination.close()
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun implicitSecondYamlRootDoesNotMutateTheDestination() = runBlocking {
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val values = ProtoScopeModel.create {
            id with 7u
            number with 42u
        }
        val requestContext = buildRequestContext(ProtoScopeModel)
        val record = ValuesWithMetaData(
            key = ProtoScopeModel.key(values),
            values = values,
            firstVersion = 1uL,
            lastVersion = 1uL,
            isDeleted = false,
        )
        val validYaml = buildString {
            val writer = YamlWriter { append(it) }
            ValuesWithMetaData.Serializer.writeJson(
                ValuesWithMetaData.asValues(record, requestContext),
                writer,
                requestContext,
            )
        }
        val path = Files.createTempFile("maryk-import-second-root-", ".yaml")
        try {
            for (suffix in listOf("\n- trailing\n", "\n# comment\n- trailing\n")) {
                Files.writeString(path, validYaml + suffix)
                assertTrue(runCatching {
                    importDataFromFile(
                        dataStore = destination,
                        model = ProtoScopeModel,
                        format = DataExportFormat.YAML,
                        scope = DataImportScope.SINGLE,
                        path = path.toString(),
                    )
                }.isFailure, "suffix=$suffix")
                assertTrue(destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values.isEmpty())
            }
        } finally {
            destination.close()
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectsAndImportsUnframedVersionedProtoExport() = runBlocking {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val destination = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val folder = Files.createTempDirectory("maryk-import-unframed-versioned-export-")
        try {
            val values = ProtoScopeModel.create {
                id with 7u
                number with 42u
            }
            val key = ProtoScopeModel.key(values)
            source.execute(ProtoScopeModel.add(values))

            exportRowDataToFolder(
                dataStore = source,
                model = ProtoScopeModel,
                key = key,
                keyText = "7",
                format = DataExportFormat.PROTO,
                folder = folder.toString(),
                includeVersionHistory = true,
            )

            val path = folder.resolve(rowDataExportFileName(ProtoScopeModel, "7", DataExportFormat.PROTO, true))
            val requestContext = buildRequestContext(ProtoScopeModel)
            val scope = detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO)

            assertEquals(0, Files.readAllBytes(path).first().toInt())
            assertEquals(DataImportScope.SINGLE, scope)
            assertTrue(detectVersionedImport(path.toString(), DataExportFormat.PROTO, requestContext))
            assertEquals(
                ImportResult(imported = 1, failed = 0),
                importVersionedDataFromFile(
                    dataStore = destination,
                    model = ProtoScopeModel,
                    format = DataExportFormat.PROTO,
                    scope = scope,
                    path = path.toString(),
                ),
            )
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun importsAmbiguousUnframedProtoRecordAsSingleScope() = runBlocking {
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to AmbiguousProtoScopeModel))
        val ambiguousRecord = byteArrayOf(
            10, 4, 0, 0, 0, 7,
            18, 27, 8, 7, 16, 29, 26, 21,
            97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97, 97,
            24, 1, 32, 1, 40, 0,
        )
        val path = Files.createTempFile("maryk-import-ambiguous-unframed-", ".proto")
        try {
            Files.write(path, ambiguousRecord)
            assertEquals(41, ambiguousRecord.size)
            assertEquals(10, ambiguousRecord.first().toInt())
            assertEquals(29, ambiguousRecord[11].toInt())

            val scope = detectImportScopeFromPath(
                path.toString(),
                DataExportFormat.PROTO,
                buildRequestContext(AmbiguousProtoScopeModel),
            )

            assertEquals(DataImportScope.SINGLE, scope)
            assertFailsWith<IllegalArgumentException> {
                importDataFromFile(destination, AmbiguousProtoScopeModel, DataExportFormat.PROTO, scope, path.toString())
            }
            assertEquals(
                ImportResult(imported = 1, failed = 0),
                importDataFromFile(
                    dataStore = destination,
                    model = AmbiguousProtoScopeModel,
                    format = DataExportFormat.PROTO,
                    scope = scope,
                    path = path.toString(),
                    legacyProtoSource = AmbiguousProtoScopeModel,
                ),
            )
        } finally {
            destination.close()
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun importOneRecordFramedProtoExport() = runBlocking {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val folder = Files.createTempDirectory("maryk-import-one-framed-export-")
        try {
            source.execute(
                ProtoScopeModel.add(
                    ProtoScopeModel.create {
                        id with 7u
                        number with 42u
                    }
                )
            )

            exportModelDataToFolder(
                dataStore = source,
                model = ProtoScopeModel,
                format = DataExportFormat.PROTO,
                folder = folder.toString(),
            )

            val path = folder.resolve(dataExportFileName(ProtoScopeModel, DataExportFormat.PROTO, false))
            val scope = detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO)
            val result = importDataFromFile(
                dataStore = destination,
                model = ProtoScopeModel,
                format = DataExportFormat.PROTO,
                scope = scope,
                path = path.toString(),
            )

            assertEquals(DataImportScope.MULTIPLE, scope)
            assertEquals(ImportResult(imported = 1, failed = 0), result)
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun malformedTrailingFrameDoesNotImportValidPrefix() = runBlocking {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ProtoScopeModel))
        val folder = Files.createTempDirectory("maryk-import-malformed-prefix-")
        try {
            source.execute(
                ProtoScopeModel.add(*Array(101) { index ->
                    ProtoScopeModel.create {
                        id with index.toUInt()
                        number with index.toUInt()
                    }
                })
            )
            exportModelDataToFolder(
                dataStore = source,
                model = ProtoScopeModel,
                format = DataExportFormat.PROTO,
                folder = folder.toString(),
            )
            val path = folder.resolve(dataExportFileName(ProtoScopeModel, DataExportFormat.PROTO, false))
            Files.write(path, Files.readAllBytes(path) + byteArrayOf(0x80.toByte()))

            assertFailsWith<IllegalArgumentException> {
                importDataFromFile(
                    dataStore = destination,
                    model = ProtoScopeModel,
                    format = DataExportFormat.PROTO,
                    scope = DataImportScope.MULTIPLE,
                    path = path.toString(),
                )
            }
            assertTrue(
                destination.execute(ProtoScopeModel.scan(allowTableScan = true)).values.isEmpty(),
            )
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun importOneRecordFramedVersionedProtoExport() = runBlocking {
        val source = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val destination = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to ProtoScopeModel),
        )
        val folder = Files.createTempDirectory("maryk-import-one-framed-versioned-export-")
        try {
            source.execute(
                ProtoScopeModel.add(
                    ProtoScopeModel.create {
                        id with 7u
                        number with 42u
                    }
                )
            )

            exportModelDataToFolder(
                dataStore = source,
                model = ProtoScopeModel,
                format = DataExportFormat.PROTO,
                folder = folder.toString(),
                includeVersionHistory = true,
            )

            val path = folder.resolve(dataExportFileName(ProtoScopeModel, DataExportFormat.PROTO, true))
            val requestContext = buildRequestContext(ProtoScopeModel)
            val scope = detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO)
            assertEquals(DataImportScope.MULTIPLE, scope)
            assertEquals(
                true,
                detectVersionedImport(path.toString(), DataExportFormat.PROTO, requestContext),
            )
            val result = importVersionedDataFromFile(
                dataStore = destination,
                model = ProtoScopeModel,
                format = DataExportFormat.PROTO,
                scope = scope,
                path = path.toString(),
            )

            assertEquals(ImportResult(imported = 1, failed = 0), result)
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun detectSingleProtoScope() {
        val values = ProtoScopeModel.create {
            id with 7u
            number with 42u
        }
        val record = ValuesWithMetaData(
            key = ProtoScopeModel.key(values),
            values = values,
            firstVersion = 1uL,
            lastVersion = 1uL,
            isDeleted = false,
        )
        val requestContext = buildRequestContext(ProtoScopeModel)
        val bytes = serializeValuesWithMetaDataProto(record, requestContext)

        val path = Files.createTempFile("maryk-import-single-", ".proto")
        try {
            Files.write(path, bytes)
            assertEquals(
                DataImportScope.SINGLE,
                detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO),
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectMultiProtoScope() {
        val values = ProtoScopeModel.create {
            id with 7u
            number with 42u
        }
        val record = ValuesWithMetaData(
            key = ProtoScopeModel.key(values),
            values = values,
            firstVersion = 1uL,
            lastVersion = 1uL,
            isDeleted = false,
        )
        val requestContext = buildRequestContext(ProtoScopeModel)
        val single = serializeValuesWithMetaDataProto(record, requestContext)
        val framed = single.size.toVarBytes() + single + single.size.toVarBytes() + single

        val path = Files.createTempFile("maryk-import-multi-", ".proto")
        try {
            Files.write(path, framed)
            assertEquals(
                DataImportScope.MULTIPLE,
                detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO, requestContext),
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectOneFramedProtoRecordAsSingleScope() {
        val values = ProtoScopeModel.create {
            id with 7u
            number with 42u
        }
        val record = ValuesWithMetaData(
            key = ProtoScopeModel.key(values),
            values = values,
            firstVersion = 1uL,
            lastVersion = 1uL,
            isDeleted = false,
        )
        val requestContext = buildRequestContext(ProtoScopeModel)
        val recordBytes = serializeValuesWithMetaDataProto(record, requestContext)
        val framed = recordBytes.size.toVarBytes() + recordBytes

        val path = Files.createTempFile("maryk-import-one-framed-", ".proto")
        try {
            Files.write(path, framed)
            assertEquals(
                DataImportScope.SINGLE,
                detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO),
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun malformedHugeProtoLengthFallsBackToSingleScope() {
        val bytes = byteArrayOf(-1, -1, -1, -1, 7)
        val path = Files.createTempFile("maryk-import-huge-length-", ".proto")
        try {
            Files.write(path, bytes)
            assertEquals(
                DataImportScope.SINGLE,
                detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO),
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun truncatedProtoFrameFallsBackToSingleScope() {
        val bytes = byteArrayOf(10, 1, 2)
        val path = Files.createTempFile("maryk-import-truncated-", ".proto")
        try {
            Files.write(path, bytes)
            assertEquals(
                DataImportScope.SINGLE,
                detectImportScopeFromPath(path.toString(), DataExportFormat.PROTO),
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun protoPayloadReaderRejectsTrailingBytes() {
        assertFailsWith<IllegalArgumentException> {
            readProtoPayload(
                bytes = byteArrayOf(1, 2),
                start = 0,
                length = 2,
                label = "test",
            ) { reader ->
                reader()
            }
        }
    }

    @Test
    fun protoPayloadReaderRejectsOverread() {
        assertFailsWith<IllegalArgumentException> {
            readProtoPayload(
                bytes = byteArrayOf(1),
                start = 0,
                length = 1,
                label = "test",
            ) { reader ->
                val _ = reader()
                reader()
            }
        }
    }

    @Test
    fun protoPayloadReaderRethrowsCancellation() {
        assertFailsWith<CancellationException> {
            readProtoPayload(
                bytes = byteArrayOf(1),
                start = 0,
                length = 1,
                label = "test",
            ) {
                throw CancellationException("cancelled")
            }
        }
    }

    @Test
    fun exportsBindTheExactSourceSchemaAndDisambiguateTwoFrames() = runBlocking {
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to BoundSource))
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to BoundTarget))
        val copy = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to BoundSource))
        val folder = Files.createTempDirectory("maryk-bound-proto-")
        val format = DataExportFormat.PROTO
        try {
            val version = 116931476998717442uL
            for ((idValue, label) in listOf(336354442u to "A".repeat(323), 1327628889u to "B".repeat(324))) {
                val values = BoundSource.create { id with idValue; employeeName with label }
                source.processUpdate(UpdateResponse(BoundSource, AdditionUpdate(BoundSource.key(values), version, version, 0, false, values)))
            }
            for (history in listOf(true, false)) {
                exportModelDataToFolder(source, BoundSource, format, folder.toString(), includeVersionHistory = history)
                val snapshot = ImportSnapshot.read(folder.resolve(dataExportFileName(BoundSource, format, history)).toString())
                val scope = detectImportScope(snapshot, format)
                assertEquals(DataImportScope.MULTIPLE, scope)
                assertEquals(history, detectVersionedImport(snapshot, format, buildRequestContext(BoundTarget)))
                val error = assertFailsWith<IllegalArgumentException> {
                    if (history) importVersionedDataFromSnapshot(target, BoundTarget, format, scope, snapshot)
                    else importDataFromSnapshot(target, BoundTarget, format, scope, snapshot)
                }
                assertTrue(error.message.orEmpty().contains("schema does not match"))
                assertTrue(target.execute(BoundTarget.scan(allowTableScan = true)).values.isEmpty())
                if (history) {
                    assertEquals(ImportResult(2, 0), importVersionedDataFromSnapshot(copy, BoundSource, format, scope, snapshot))
                    assertEquals(2, copy.execute(BoundSource.scan(allowTableScan = true)).values.size)
                } else {
                    assertEquals(ImportResult(0, 2), importDataFromSnapshot(copy, BoundSource, format, scope, snapshot))
                }
            }
        } finally {
            source.close()
            target.close()
            copy.close()
            folder.toFile().deleteRecursively()
        }
    }
}

private fun serializeValuesWithMetaDataProto(
    record: ValuesWithMetaData<ProtoScopeModel>,
    requestContext: RequestContext,
): ByteArray {
    val values = ValuesWithMetaData.asValues(record, requestContext)
    val cache = WriteCache()
    val length = ValuesWithMetaData.Serializer.calculateProtoBufLength(values, cache, requestContext)
    val bytes = ByteArray(length)
    var index = 0
    ValuesWithMetaData.Serializer.writeProtoBuf(values, cache, { byte ->
        bytes[index++] = byte
    }, requestContext)
    return bytes
}

private object ProtoScopeModel : RootDataModel<ProtoScopeModel>(
    keyDefinition = {
        ProtoScopeModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val number by number(index = 2u, type = UInt32)
}

private object HistoryTransferModel : RootDataModel<HistoryTransferModel>(
    keyDefinition = { HistoryTransferModel.id.ref() },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val name by string(index = 2u, unique = true)
}

private object CollectionHistoryImportModel : RootDataModel<CollectionHistoryImportModel>(
    keyDefinition = { CollectionHistoryImportModel.id.ref() },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val items by list(index = 2u, required = false, valueDefinition = StringDefinition())
    val members by set(index = 3u, required = false, valueDefinition = StringDefinition())
}

private object AmbiguousProtoScopeModel : RootDataModel<AmbiguousProtoScopeModel>(
    keyDefinition = {
        AmbiguousProtoScopeModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val number by number(index = 2u, type = UInt32)
    val label by string(index = 3u)
}

private object BoundSource : RootDataModel<BoundSource>(name = "Account", keyDefinition = { BoundSource.id.ref() }) {
    val id by number(1u, UInt32, final = true)
    val employeeName by string(2u)
}

private object BoundTarget : RootDataModel<BoundTarget>(name = "Account", keyDefinition = { BoundTarget.id.ref() }) {
    val id by number(1u, UInt32, final = true)
    val bankAccount by string(2u)
}
