package io.maryk.app.data

import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.pairs.with
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SnapshotVersionProvider
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ManagedDataExportTest {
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
            assertTrue(Files.exists(revisionPath.resolve("${ManagedExportOne.Meta.name}.data.json")))
            assertTrue(Files.exists(revisionPath.resolve("${ManagedExportTwo.Meta.name}.data.json")))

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
