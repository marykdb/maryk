package io.maryk.app.data

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.maryk.app.state.ModelEntry
import io.maryk.app.state.resolveModelIdFromImportPath
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.fixedBytes
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.pairs.with
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SnapshotVersionProvider
import maryk.datastore.shared.TransactionalDataStore
import java.nio.file.FileSystems
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ManagedDataExportTest {
    @Test
    fun validLookingEditsToManagedDataAreRejectedBeforeTheFirstWrite() = runBlocking {
        val folder = Files.createTempDirectory("maryk-import-managed-")
        val model = ManagedExportOne
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val format = DataExportFormat.JSON
        val scope = DataImportScope.MULTIPLE
        try {
            val row = model.create { id with 1u; label with "original" }
            val key = model.key(row)
            source.execute(model.add(row))
            exportAllDataToManagedRevision(source, listOf(model), format, folder.toString())
            val root = folder.resolve(".maryk-export")
            val revision = Files.readString(root.resolve("current")).trim()
            val file = root.resolve("revisions/$revision").resolve(dataExportFileName(model, format, false))
            val path = file.toString()
            val snapshot = ImportSnapshot.read(path)
            assertEquals(revision, snapshot.preview(model, format, scope).verifiedRevision)
            val original = Files.readString(file)
            assertTrue(original.contains("original"))
            Files.writeString(file, original.replace("original", "modified"))

            val error = assertFailsWith<IllegalArgumentException> {
                importDataFromFile(destination, model, format, scope, path)
            }
            assertTrue(error.message.orEmpty().contains("checksum", ignoreCase = true))
            assertTrue(destination.execute(model.get(key)).values.isEmpty())
            assertEquals(ImportResult(1, 0), importDataFromSnapshot(destination, model, format, scope, snapshot))
            assertEquals("original", destination.execute(model.get(key)).values.single().values { label })
        } finally {
            source.close()
            destination.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun looseExportsPreserveLiteralTrailingBackslashesOnPosix() = runBlocking {
        if (FileSystems.getDefault().separator != "/") return@runBlocking
        val model = ManagedExportOne
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-export-backslash-")
        try {
            val requested = Files.createDirectory(folder.resolve("exports\\"))
            val neighbor = Files.createDirectory(folder.resolve("exports"))
            val record = model.create { id with 1u; label with "exported row" }
            val key = model.key(record)
            assertIs<AddSuccess<*>>(store.execute(model.add(record)).statuses.single())
            val format = DataExportFormat.JSON
            val files = listOf(
                rowDataExportFileName(model, key.toString(), format, includeVersionHistory = false),
                dataExportFileName(model, format, includeVersionHistory = false),
                singleModelExportFileName(model.Meta.name, ModelExportFormat.JSON),
            )
            files.forEach { Files.writeString(neighbor.resolve(it), "neighbor") }

            exportRowDataToFolder(store, model, key, key.toString(), format, requested.toString())
            exportModelDataToFolder(store, model, format, requested.toString())
            exportModelToFolder(model, ModelExportFormat.JSON, requested.toString(), mapOf(model.Meta.name to model))

            assertEquals(files.toSet(), Files.list(requested).use { paths -> paths.map { it.fileName.toString() }.toList().toSet() })
            files.forEach { assertEquals("neighbor", Files.readString(neighbor.resolve(it))) }
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun currentExportWithoutSnapshotProviderRequiresAStableTransactionRevision() = runBlocking {
        val model = ManagedExportOne
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val folder = Files.createTempDirectory("maryk-export-transaction-revision-")
        val format = DataExportFormat.JSON
        try {
            source.execute(model.add(model.create { id with 1u; label with "original" }))
            var changeDuringScan = false
            val store = object : IsDataStore by source, TransactionalDataStore by source {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (changeDuringScan && request is ScanRequest<*>) {
                        changeDuringScan = false
                        source.execute(model.add(model.create { id with 2u; label with "changed during scan" }))
                    }
                    return source.execute(request)
                }
            }
            val destination = folder.resolve(dataExportFileName(model, format, includeVersionHistory = false))
            exportModelDataToFolder(store, model, format, folder.toString())
            val original = Files.readString(destination)
            assertTrue(original.contains("original"))

            changeDuringScan = true
            assertFailsWith<RequestException> { exportModelDataToFolder(store, model, format, folder.toString()) }
            assertEquals(original, Files.readString(destination))
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun schemaExportCannotReplaceAnotherModelsRecordOrDataFile() = runBlocking {
        val models = mapOf(1u to PortableRowExportModel, 2u to DataNamedSchema, 3u to RowNamedSchema)
        val store = InMemoryDataStore.open(dataModelsById = models)
        val modelsByName = models.values.associateBy { it.Meta.name }
        val folder = Files.createTempDirectory("maryk-artifact-collision-")
        try {
            val model = PortableRowExportModel
            val key = assertIs<AddSuccess<PortableRowExportModel>>(
                store.execute(model.add(model.create { id with Bytes("aaaa") })).statuses.single(),
            ).key
            exportModelDataToFolder(store, model, DataExportFormat.JSON, folder.toString())
            exportRowDataToFolder(store, model, key, key.toString(), DataExportFormat.JSON, folder.toString())
            val originals = Files.list(folder).use { paths -> paths.toList().associateWith(Files::readAllBytes) }
            assertEquals(2, originals.size)
            for (schema in listOf(DataNamedSchema, RowNamedSchema)) {
                exportModelToFolder(schema, ModelExportFormat.JSON, folder.toString(), modelsByName)
            }
            for ((path, bytes) in originals) assertContentEquals(bytes, Files.readAllBytes(path))
            assertEquals(4L, Files.list(folder).use { it.count() })
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun separatelyExportedModelsWithCaseDistinctNamesKeepTheirOwnFiles() = runBlocking {
        val models = mapOf(1u to UpperCaseExportModel, 2u to LowerCaseExportModel)
        val entries = models.map { (id, model) -> ModelEntry(model.Meta.name, id) }
        val upperStore = InMemoryDataStore.open(dataModelsById = mapOf(1u to UpperCaseExportModel))
        val lowerStore = InMemoryDataStore.open(dataModelsById = mapOf(2u to LowerCaseExportModel))
        val folder = Files.createTempDirectory("maryk-case-distinct-models-")
        try {
            val upper = assertIs<AddSuccess<UpperCaseExportModel>>(
                upperStore.execute(UpperCaseExportModel.add(UpperCaseExportModel.create { keyBytes with Bytes("aaaa") })).statuses.single(),
            )
            val lower = assertIs<AddSuccess<LowerCaseExportModel>>(
                lowerStore.execute(LowerCaseExportModel.add(LowerCaseExportModel.create { keyBytes with Bytes("aaaa") })).statuses.single(),
            )
            exportRowDataToFolder(upperStore, UpperCaseExportModel, upper.key, upper.key.toString(), DataExportFormat.JSON, folder.toString())
            exportRowDataToFolder(lowerStore, LowerCaseExportModel, lower.key, lower.key.toString(), DataExportFormat.JSON, folder.toString())
            for (model in models.values) {
                exportModelToFolder(model, ModelExportFormat.JSON, folder.toString(), mapOf(model.Meta.name to model))
                exportModelDataToFolder(if (model == UpperCaseExportModel) upperStore else lowerStore,
                    model, DataExportFormat.JSON, folder.toString())
            }
            val names = Files.list(folder).use { paths -> paths.toList().map { it.fileName.toString() } }
            assertEquals(6, names.map { it.lowercase() }.toSet().size)
            assertEquals(listOf(1u, 1u, 1u, 2u, 2u, 2u), names.mapNotNull { resolveModelIdFromImportPath(it, entries) }.sorted())
        } finally {
            upperStore.close()
            lowerStore.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun longRowExportUsesAShortIndependentTemporaryFileName() = runBlocking {
        val model = LongRowExportModel
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        val folder = Files.createTempDirectory("maryk-long-row-export-")
        try {
            val key = assertIs<AddSuccess<LongRowExportModel>>(
                store.execute(model.add(model.create { id with Bytes(ByteArray(96)) })).statuses.single(),
            ).key
            for (history in listOf(false, true)) {
                exportRowDataToFolder(store, model, key, key.toString(), DataExportFormat.JSON, folder.toString(), history)
                val destination = folder.resolve(rowDataExportFileName(model, key.toString(), DataExportFormat.JSON, history))
                assertTrue(Files.size(destination) > 0L)
            }
            assertEquals(2L, Files.list(folder).use { it.count() })
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun individualRowExportsPreserveTheModelExportAndCaseDistinctKeys() = runBlocking {
        val model = PortableRowExportModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val folder = Files.createTempDirectory("maryk-portable-row-export-")
        try {
            val keys = listOf("data", "DATA", "aaaa", "AAAA").map { text ->
                val added = assertIs<AddSuccess<PortableRowExportModel>>(
                    store.execute(model.add(model.create { id with Bytes(text) })).statuses.single(),
                )
                assertEquals(text, added.key.toString())
                added.key
            }
            for (history in listOf(false, true)) {
                exportModelDataToFolder(store, model, DataExportFormat.JSON, folder.toString(), history)
                val path = folder.resolve(dataExportFileName(model, DataExportFormat.JSON, history))
                val original = Files.readAllBytes(path)
                for (key in keys) {
                    exportRowDataToFolder(store, model, key, key.toString(), DataExportFormat.JSON, folder.toString(), history)
                }
                assertContentEquals(original, Files.readAllBytes(path))
            }
            val names = Files.list(folder).use { paths -> paths.toList().map { it.fileName.toString().lowercase() } }
            assertEquals(10, names.toSet().size)
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun canceledRowExportKeepsThePreviousFileImportable() = runBlocking {
        val model = ManagedExportOne
        val models = mapOf(1u to model)
        val source = InMemoryDataStore.open(dataModelsById = models)
        val target = InMemoryDataStore.open(dataModelsById = models)
        val folder = Files.createTempDirectory("maryk-canceled-row-export-")
        try {
            val original = model.create { id with 1u; label with "original" }
            val key = assertIs<AddSuccess<ManagedExportOne>>(source.execute(model.add(original)).statuses.single()).key
            suspend fun export(store: IsDataStore) = exportRowDataToFolder(
                store, model, key, key.toString(), DataExportFormat.JSON, folder.toString(),
            )
            export(source)
            val file = Files.list(folder).use { it.toList().single() }
            val previous = Files.readAllBytes(file)
            assertIs<ChangeSuccess<ManagedExportOne>>(
                source.execute(model.change(key.change(Change(model.ref { label } with "replacement")))).statuses.single(),
            )
            val interrupted = object : IsDataStore by source {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = source.execute(request)
                    if (request is GetRequest<*>) currentCoroutineContext().cancel()
                    return response
                }
            }
            val attempt = launch { export(interrupted) }
            attempt.join()

            assertTrue(attempt.isCancelled)
            assertEquals(listOf(file), Files.list(folder).use { it.toList() })
            assertContentEquals(previous, Files.readAllBytes(file))
            assertEquals(
                ImportResult(imported = 1, failed = 0),
                importDataFromFile(target, model, DataExportFormat.JSON, DataImportScope.SINGLE, file.toString()),
            )
            assertEquals(original, target.execute(model.get(key)).values.single().values)
        } finally {
            source.close()
            target.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun historicalRowExportKeepsThePreviousFileWhenAnIntermediateRevisionChanges() = runBlocking {
        val model = ManagedExportOne
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val folder = Files.createTempDirectory("maryk-row-export-intermediate-revision-")
        val key = model.key(model.create { id with 1u })
        try {
            suspend fun install(intermediate: String) {
                val label = model.ref { label }
                val history = listOf(
                    VersionedChanges(8uL, listOf(ObjectCreate, Change(model.ref { id } with 1u, label with "first"))),
                    VersionedChanges(9uL, listOf(Change(label with intermediate))),
                    VersionedChanges(10uL, listOf(Change(label with "same head"))),
                )
                source.processUpdate(UpdateResponse(model, InitialChangesUpdate(11uL,
                    listOf(DataObjectVersionedChange(key, changes = history)))))
                assertEquals(intermediate, source.execute(model.get(key, toVersion = 9uL)).values.single().values[label])
            }
            suspend fun export(store: IsDataStore) = exportRowDataToFolder(
                store, model, key, key.toString(), DataExportFormat.JSON, folder.toString(), true, 10uL,
            )
            install("original")
            export(source)
            val file = folder.toFile().listFiles()!!.single()
            val previous = file.readText()
            var replaced = false
            val raced = object : IsDataStore by source {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = source.execute(request)
                    if (!replaced && request is GetChangesRequest<*>) {
                        replaced = true
                        val deleted = assertIs<DeleteSuccess<ManagedExportOne>>(
                            source.execute(model.delete(key, hardDelete = true)).statuses.single(),
                        )
                        source.compactReplicationTombstones(deleted.version)
                        install("replacement")
                    }
                    return response
                }
            }
            assertFailsWith<RequestException> { export(raced) }
            assertTrue(replaced)
            assertEquals(previous, file.readText())
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun managedExportChecksEarlierModelsAgainBeforePublishing() = runBlocking {
        val models = listOf(ManagedExportOne, ManagedExportTwo)
        val model = ManagedExportOne
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model, 2u to ManagedExportTwo), keepAllVersions = true)
        val folder = Files.createTempDirectory("maryk-managed-export-late-model-")
        try {
            val added = source.execute(model.add(model.create { id with 2u })).statuses.single() as AddSuccess
            val cutoff = added.version + 1uL
            exportAllDataToManagedRevision(source, models, DataExportFormat.JSON, folder.toString(), true, cutoff)
            val current = folder.resolve(".maryk-export/current")
            val previous = Files.readString(current)
            val values = model.create { id with 1u }
            val key = model.key(values)
            var injected = false
            val store = object : IsDataStore by source {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request is ScanRequest<*> && request.dataModel == ManagedExportTwo && !injected) {
                        injected = true
                        source.processUpdate(UpdateResponse(model, AdditionUpdate(key, cutoff, cutoff, 0, false, values)))
                        assertEquals(cutoff, source.execute(model.get(key, toVersion = cutoff)).values.single().lastVersion)
                    }
                    return source.execute(request)
                }
            }
            assertFailsWith<RequestException> {
                exportAllDataToManagedRevision(store, models, DataExportFormat.JSON, folder.toString(), true, cutoff)
            }
            assertTrue(injected)
            assertEquals(previous, Files.readString(current))
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun managedExportCapturesOneBoundaryForAllModels() = runBlocking {
        val source = InMemoryDataStore.open(
            dataModelsById = mapOf(1u to ManagedExportOne, 2u to ManagedExportTwo),
            keepAllVersions = true,
        )
        val folder = Files.createTempDirectory("maryk-managed-export-boundary-")
        var captures = 0
        val store = object : SnapshotVersionProvider, IsDataStore by source {
            override suspend fun captureSnapshotVersion(): ULong {
                captures++
                return source.captureSnapshotVersion()
            }
        }
        try {
            exportAllDataToManagedRevision(
                dataStore = store,
                models = listOf(ManagedExportOne, ManagedExportTwo),
                format = DataExportFormat.JSON,
                folder = folder.toString(),
                includeVersionHistory = true,
            )
            assertEquals(1, captures)
        } finally {
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun anOversizedRevisionKeepsThePreviousRoundTrippableExport() = runBlocking {
        val model = ManagedExportOne
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = false)
        val folder = Files.createTempDirectory("maryk-oversized-data-export-")
        try {
            val format = DataExportFormat.PROTO
            exportAllDataToManagedRevision(store, listOf(model), format, folder.toString())
            val root = folder.resolve(".maryk-export")
            val current = root.resolve("current")
            val original = Files.readString(current)
            val oneMiB = "a".repeat(1024 * 1024)
            repeat(65) { index ->
                assertIs<AddSuccess<ManagedExportOne>>(store.execute(model.add(model.create {
                    id with (index + 1).toUInt()
                    label with oneMiB
                })).statuses.single())
            }
            val error = assertFailsWith<IllegalArgumentException> {
                exportAllDataToManagedRevision(store, listOf(model), format, folder.toString())
            }
            assertTrue(error.message.orEmpty().contains("exceeds the import limit"))
            assertEquals(original, Files.readString(current))
            val revisions = Files.list(root.resolve("revisions")).use { it.toList() }
            assertEquals(listOf(original.trim()), revisions.map { it.fileName.toString() })
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun managedMultiModelExportPublishesCompleteRevisionAndPreservesPriorCurrentOnFailure() = runBlocking {
        val store = InMemoryDataStore.open(
            dataModelsById = mapOf(1u to ManagedExportOne, 2u to ManagedExportTwo),
        )
        val folder = Files.createTempDirectory("maryk-managed-data-export-")
        try {
            exportAllDataToManagedRevision(
                dataStore = store,
                models = listOf(ManagedExportOne, ManagedExportTwo),
                format = DataExportFormat.JSON,
                folder = folder.toString(),
            )

            val currentPath = folder.resolve(".maryk-export/current")
            val firstRevision = Files.readString(currentPath).trim()
            val revisionPath = folder.resolve(".maryk-export/revisions/$firstRevision")
            assertTrue(Files.exists(revisionPath.resolve(dataExportFileName(ManagedExportOne, DataExportFormat.JSON, false))))
            assertTrue(Files.exists(revisionPath.resolve(dataExportFileName(ManagedExportTwo, DataExportFormat.JSON, false))))

            assertFailsWith<IllegalArgumentException> {
                exportAllDataToManagedRevision(
                    dataStore = store,
                    models = listOf(ManagedExportOne, ManagedExportOne),
                    format = DataExportFormat.JSON,
                    folder = folder.toString(),
                )
            }

            assertEquals(firstRevision, Files.readString(currentPath).trim())
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }
}

private object ManagedExportOne : RootDataModel<ManagedExportOne>(
    keyDefinition = { ManagedExportOne.run { id.ref() } },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val label by string(2u, required = false)
}

private object ManagedExportTwo : RootDataModel<ManagedExportTwo>(
    keyDefinition = { ManagedExportTwo.run { id.ref() } },
) {
    val id by number(index = 1u, type = UInt32, final = true)
}

private object PortableRowExportModel : RootDataModel<PortableRowExportModel>(
    keyDefinition = { PortableRowExportModel.id.ref() },
) {
    val id by fixedBytes(1u, byteSize = 3, final = true)
}

private object UpperCaseExportModel : RootDataModel<UpperCaseExportModel>(
    name = "Portable.Model",
    keyDefinition = { UpperCaseExportModel.keyBytes.ref() },
) {
    val keyBytes by fixedBytes(1u, byteSize = 3, final = true)
}

private object LowerCaseExportModel : RootDataModel<LowerCaseExportModel>(
    name = "portable.model",
    keyDefinition = { LowerCaseExportModel.keyBytes.ref() },
) {
    val keyBytes by fixedBytes(1u, byteSize = 3, final = true)
}

private object DataNamedSchema : RootDataModel<DataNamedSchema>(name = "PortableRowExportModel.data")

private object RowNamedSchema : RootDataModel<RowNamedSchema>(name = "PortableRowExportModel.aaaa")

private object LongRowExportModel : RootDataModel<LongRowExportModel>(
    name = "a".repeat(120),
    keyDefinition = { LongRowExportModel.id.ref() },
) {
    val id by fixedBytes(1u, byteSize = 96, final = true)
}
