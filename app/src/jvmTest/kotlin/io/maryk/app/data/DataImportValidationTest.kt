package io.maryk.app.data

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.exceptions.ValidationException
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private object ImportPreflightModel : RootDataModel<ImportPreflightModel>(
    keyDefinition = { ImportPreflightModel.id.ref() },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val number by number(index = 2u, type = UInt32)
}

class DataImportValidationTest {
    @Test
    fun lateMissingRequiredValueIsRejectedBeforeTheFirstBatchWrites() = runBlocking {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to ImportPreflightModel))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ImportPreflightModel))
        val folder = Files.createTempDirectory("maryk-import-preflight-")
        try {
            source.execute(ImportPreflightModel.add(*Array(101) { index ->
                ImportPreflightModel.create {
                    id with index.toUInt()
                    number with index.toUInt()
                }
            }))
            exportModelDataToFolder(source, ImportPreflightModel, DataExportFormat.JSON, folder.toString())
            val path = folder.resolve(dataExportFileName(ImportPreflightModel, DataExportFormat.JSON, false))
            assertEquals(ImportPreview(101), ImportSnapshot.read(path.toString()).preview(
                ImportPreflightModel, DataExportFormat.JSON, DataImportScope.MULTIPLE,
            ))
            val export = Files.readString(path)
            val lastNumber = Regex(",\\s*\"number\"\\s*:\\s*100(?=\\s*})")
            check(lastNumber.containsMatchIn(export))
            Files.writeString(path, export.replaceFirst(lastNumber, ""))

            val snapshot = ImportSnapshot.read(path.toString())
            assertFailsWith<ValidationException> { snapshot.preview(ImportPreflightModel, DataExportFormat.JSON, DataImportScope.MULTIPLE) }
            assertFailsWith<ValidationException> {
                importDataFromSnapshot(destination, ImportPreflightModel, DataExportFormat.JSON, DataImportScope.MULTIPLE, snapshot)
            }
            assertTrue(destination.execute(ImportPreflightModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            destination.close()
            source.close()
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun recordKeyMustMatchItsEncodedKeyPropertiesBeforeImport() = runBlocking {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to ImportPreflightModel))
        val destination = InMemoryDataStore.open(dataModelsById = mapOf(1u to ImportPreflightModel))
        val folder = Files.createTempDirectory("maryk-import-key-preflight-")
        try {
            source.execute(ImportPreflightModel.add(ImportPreflightModel.create {
                id with 0u
                number with 7u
            }))
            exportModelDataToFolder(source, ImportPreflightModel, DataExportFormat.JSON, folder.toString())
            val path = folder.resolve(dataExportFileName(ImportPreflightModel, DataExportFormat.JSON, false))
            val export = Files.readString(path)
            val idField = Regex("\"id\"\\s*:\\s*0(?=\\s*[,}])")
            check(idField.containsMatchIn(export))
            Files.writeString(path, export.replaceFirst(idField, "\"id\":1"))

            val snapshot = ImportSnapshot.read(path.toString())
            assertFailsWith<ValidationException> { snapshot.preview(ImportPreflightModel, DataExportFormat.JSON, DataImportScope.MULTIPLE) }
            assertFailsWith<ValidationException> {
                importDataFromSnapshot(destination, ImportPreflightModel, DataExportFormat.JSON, DataImportScope.MULTIPLE, snapshot)
            }
            assertTrue(destination.execute(ImportPreflightModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            destination.close()
            source.close()
            folder.toFile().deleteRecursively()
        }
    }
}
