package io.maryk.app.data

import kotlinx.coroutines.runBlocking
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.get
import maryk.datastore.memory.InMemoryDataStore
import maryk.json.JsonWriter
import maryk.yaml.YamlWriter
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataImportDetectionTest {
    @Test
    fun detectsAndImportsCurrentJsonExports() = runBlocking {
        assertCurrentExportsImport(DataExportFormat.JSON)
    }

    @Test
    fun detectsAndImportsCurrentYamlExports() = runBlocking {
        assertCurrentExportsImport(DataExportFormat.YAML)
    }

    @Test
    fun detectsEmptyTextModelExportsAsMultipleWithoutDispatchingWrites() = runBlocking {
        val model = VersionedImportModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val folder = Files.createTempDirectory("maryk-import-empty-text-")
        try {
            for (format in listOf(DataExportFormat.JSON, DataExportFormat.YAML)) {
                for (history in listOf(false, true)) {
                    exportModelDataToFolder(store, model, format, folder.toString(), includeVersionHistory = history)
                    val name = dataExportFileName(model, format, includeVersionHistory = history)
                    val snapshot = ImportSnapshot.read(folder.resolve(name).toString())
                    val context = buildRequestContext(model)
                    val scope = detectImportScope(snapshot, format, context)
                    assertEquals(DataImportScope.MULTIPLE, scope, "${format.label} history=$history")
                    assertFalse(detectVersionedImport(snapshot, format, context))
                    val beforeWrite = { error("An empty model export dispatched a write") }
                    val result = if (history) {
                        importVersionedDataFromSnapshot(store, model, format, scope, snapshot, beforeWrite)
                    } else importDataFromSnapshot(store, model, format, scope, snapshot, beforeWrite)
                    assertEquals(ImportResult(0, 0), result)
                }
            }
            val edited = folder.resolve("manual.yaml")
            Files.writeString(edited, "  []\n\n")
            assertEquals(DataImportScope.MULTIPLE, detectImportScope(ImportSnapshot.read(edited.toString()), DataExportFormat.YAML))
            Files.writeString(edited, "")
            assertEquals(DataImportScope.SINGLE, detectImportScope(ImportSnapshot.read(edited.toString()), DataExportFormat.YAML))
            Files.writeString(edited, "# A stream with no documents\n")
            assertEquals(DataImportScope.SINGLE, detectImportScope(ImportSnapshot.read(edited.toString()), DataExportFormat.YAML))
        } finally {
            store.close()
            folder.toFile().deleteRecursively()
        }
    }

    private suspend fun assertCurrentExportsImport(format: DataExportFormat) {
        val model = VersionedImportModel
        val context = buildRequestContext(model)
        val records = listOf(
            model.create {
                id with 7u
                number with 42u
            },
            model.create {
                id with 8u
                number with 43u
            },
        ).map { values -> ValuesWithMetaData(model.key(values), values, 1uL, 2uL, false) }
        val documents = records.map { record ->
            buildString {
                val writer = when (format) {
                    DataExportFormat.JSON -> JsonWriter(pretty = true) { append(it) }
                    DataExportFormat.YAML -> YamlWriter { append(it) }
                    DataExportFormat.PROTO -> error("Expected a text export format")
                }
                ValuesWithMetaData.Serializer.writeObjectAsJson(record, writer, context)
            }
        }
        val multiple = when (format) {
            DataExportFormat.JSON -> documents.joinToString(separator = ",", prefix = "[", postfix = "]")
            DataExportFormat.YAML -> documents.joinToString(separator = "\n---\n", prefix = "---\n")
            DataExportFormat.PROTO -> error("Expected a text export format")
        }
        val path = Files.createTempFile("maryk-import-current-", ".${format.extension}")
        try {
            for ((content, expected) in listOf(documents.first() to records.take(1), multiple to records)) {
                Files.writeString(path, content)
                val snapshot = ImportSnapshot.read(path.toString())
                assertFalse(detectVersionedImport(snapshot, format, context), format.label)
                val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
                try {
                    val scope = detectImportScope(snapshot, format, context)
                    assertEquals(
                        ImportResult(imported = expected.size, failed = 0),
                        importDataFromSnapshot(store, model, format, scope, snapshot),
                    )
                    for (record in expected) {
                        assertEquals(record.values, store.execute(model.get(record.key)).values.single().values)
                    }
                } finally {
                    store.close()
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun recognizesExplicitEmptyHistoryInTextExports() {
        val model = VersionedImportModel
        val context = buildRequestContext(model)
        val values = model.create {
            id with 7u
            number with 42u
        }
        val record = DataObjectVersionedChange(model.key(values), changes = emptyList())
        val json = buildString {
            DataObjectVersionedChange.Serializer.writeObjectAsJson(record, JsonWriter { append(it) }, context)
        }
        val yaml = buildString {
            DataObjectVersionedChange.Serializer.writeObjectAsJson(record, YamlWriter { append(it) }, context)
        }
        val path = Files.createTempFile("maryk-import-empty-history-", ".txt")
        try {
            for ((content, format) in listOf(json to DataExportFormat.JSON, yaml to DataExportFormat.YAML)) {
                Files.writeString(path, content)
                assertTrue(detectVersionedImport(path.toString(), format, context), format.label)
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectVersionedImportReturnsTrueForVersionedJsonArray() {
        val values = VersionedImportModel.create {
            id with 7u
            number with 42u
        }
        val record = DataObjectVersionedChange(
            key = VersionedImportModel.key(values),
            changes = listOf(
                VersionedChanges(
                    version = 1uL,
                    changes = listOf(ObjectCreate),
                )
            )
        )
        val requestContext = buildRequestContext(VersionedImportModel)
        val json = buildString {
            val writer = JsonWriter(pretty = true) { append(it) }
            DataObjectVersionedChange.Serializer.writeObjectAsJson(
                record,
                writer,
                requestContext,
            )
        }
        val path = Files.createTempFile("maryk-import-versioned-", ".json")
        try {
            Files.writeString(path, "[$json]")
            assertTrue(
                detectVersionedImport(path.toString(), DataExportFormat.JSON, requestContext)
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun importSnapshotRemainsStableWhenSourcePathChanges() {
        val values = VersionedImportModel.create {
            id with 7u
            number with 42u
        }
        val record = DataObjectVersionedChange(
            key = VersionedImportModel.key(values),
            changes = listOf(VersionedChanges(version = 1uL, changes = listOf(ObjectCreate))),
        )
        val requestContext = buildRequestContext(VersionedImportModel)
        val versionedJson = buildString {
            val writer = JsonWriter(pretty = true) { append(it) }
            DataObjectVersionedChange.Serializer.writeObjectAsJson(record, writer, requestContext)
        }
        val path = Files.createTempFile("maryk-import-snapshot-", ".json")
        try {
            Files.writeString(path, "[$versionedJson]")
            val snapshot = ImportSnapshot.read(path.toString())
            Files.writeString(
                path,
                """[{"key":"AAACKwEAAw","values":{"number":1},"firstVersion":1,"lastVersion":1,"isDeleted":false}]""",
            )

            assertTrue(detectVersionedImport(snapshot, DataExportFormat.JSON, requestContext))
            assertFalse(detectVersionedImport(path.toString(), DataExportFormat.JSON, requestContext))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectVersionedImportReturnsTrueForVersionedYamlDocument() {
        val values = VersionedImportModel.create {
            id with 7u
            number with 42u
        }
        val record = DataObjectVersionedChange(
            key = VersionedImportModel.key(values),
            changes = listOf(
                VersionedChanges(
                    version = 1uL,
                    changes = listOf(ObjectCreate),
                )
            )
        )
        val requestContext = buildRequestContext(VersionedImportModel)
        val yaml = buildString {
            val writer = YamlWriter { append(it) }
            DataObjectVersionedChange.Serializer.writeObjectAsJson(
                record,
                writer,
                requestContext,
            )
        }
        val path = Files.createTempFile("maryk-import-versioned-", ".yaml")
        try {
            Files.writeString(path, yaml)
            assertTrue(
                detectVersionedImport(path.toString(), DataExportFormat.YAML, requestContext)
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectVersionedImportReturnsFalseForPlainJsonRecords() {
        val path = Files.createTempFile("maryk-import-plain-", ".json")
        try {
            Files.writeString(
                path,
                """[{"key":"AAACKwEAAw","values":{"number":1},"firstVersion":1,"lastVersion":1,"isDeleted":false}]"""
            )
            val requestContext = RequestContext(
                DefinitionsContext(mutableMapOf(PlainImportModel.Meta.name to DataModelReference(PlainImportModel))),
                dataModel = PlainImportModel,
            )

            assertFalse(
                detectVersionedImport(path.toString(), DataExportFormat.JSON, requestContext)
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun detectVersionedImportReturnsFalseForPlainYamlRecords() {
        val path = Files.createTempFile("maryk-import-plain-", ".yaml")
        try {
            Files.writeString(
                path,
                """
                ---
                key: AAACKwEAAw
                values:
                  number: 1
                firstVersion: 1
                lastVersion: 1
                isDeleted: false
                """.trimIndent()
            )
            val requestContext = RequestContext(
                DefinitionsContext(mutableMapOf(PlainImportModel.Meta.name to DataModelReference(PlainImportModel))),
                dataModel = PlainImportModel,
            )

            assertFalse(
                detectVersionedImport(path.toString(), DataExportFormat.YAML, requestContext)
            )
        } finally {
            Files.deleteIfExists(path)
        }
    }

}

private object PlainImportModel : RootDataModel<PlainImportModel>() {
    val number by number(index = 1u, type = UInt32)
}

private object VersionedImportModel : RootDataModel<VersionedImportModel>(
    keyDefinition = {
        VersionedImportModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val number by number(index = 2u, type = UInt32)
}
