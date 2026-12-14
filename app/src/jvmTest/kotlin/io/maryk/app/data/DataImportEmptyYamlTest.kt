package io.maryk.app.data

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import maryk.datastore.memory.InMemoryDataStore
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DataImportEmptyYamlTest {
    @Test
    fun blankOrCommentOnlyYamlCannotReportAnEmptySuccessfulImport() = runBlocking {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val path = Files.createTempFile("maryk-empty-yaml-import", ".yaml")
        try {
            for (content in listOf("", "  \n\t", "# no records\n")) {
                Files.writeString(path, content)
                val snapshot = ImportSnapshot.read(path.toString())
                for (scope in DataImportScope.entries) {
                    assertFailsWith<IllegalArgumentException> { snapshot.preview(model, DataExportFormat.YAML, scope) }
                    assertFailsWith<IllegalArgumentException> {
                        importDataFromSnapshot(store, model, DataExportFormat.YAML, scope, snapshot) {
                            error("An invalid import reached the write phase")
                        }
                    }
                }
            }
            Files.writeString(path, "[]\n")
            val empty = ImportSnapshot.read(path.toString())
            assertFailsWith<IllegalArgumentException> { empty.preview(model, DataExportFormat.YAML, DataImportScope.SINGLE) }
            assertEquals(ImportPreview(0), empty.preview(model, DataExportFormat.YAML, DataImportScope.MULTIPLE))
            assertEquals(ImportResult(0, 0), importDataFromSnapshot(store, model, DataExportFormat.YAML, DataImportScope.MULTIPLE, empty) {
                error("An empty import reached the write phase")
            })
        } finally {
            Files.deleteIfExists(path)
            store.close()
        }
    }
}
