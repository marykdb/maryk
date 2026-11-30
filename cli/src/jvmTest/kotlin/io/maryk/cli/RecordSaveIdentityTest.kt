package io.maryk.cli

import io.maryk.cli.commands.FakeDataStore
import java.nio.file.Files
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RecordSaveIdentityTest {
    @Test
    fun directRecordSavesKeepCaseDistinctKeysAndModelsSeparate() {
        val folder = Files.createTempDirectory("maryk-cli-save-identities-")
        val first = RecordSaveModel("FirstSaveModel")
        val second = RecordSaveModel("SecondSaveModel")
        val stores = FakeDataStore(dataModelsById = mapOf(1u to first, 2u to second))
        val keyA = "AAAAAAAAAAAAAAAAAAAAAA"
        val keyB = "aAAAAAAAAAAAAAAAAAAAAA"
        try {
            val documents = listOf(
                Triple(first, keyA, "first"),
                Triple(first, keyB, "second"),
                Triple(second, keyA, "other model"),
                Triple(first, keyA, "revised first"),
            )
            for ((model, token, text) in documents) {
                @Suppress("UNCHECKED_CAST")
                val values = model.create { label with text } as Values<IsRootDataModel>
                val untypedModel: IsRootDataModel = model
                val key = untypedModel.key(token)
                val metadata = ValuesWithMetaData(key, values, 1uL, 1uL, false)
                val result = runRecordSubcommand(
                    tokens = listOf("save", folder.toString(), "--json"),
                    saveContext = buildSaveContext(model, token, values, metadata),
                    loadContext = LoadContext(model.Meta.name, model, key, stores),
                    deleteContext = null,
                )
                assertIs<RecordSubcommandResult.Success>(result)
            }
            val files = Files.list(folder).use { it.toList() }
            assertEquals(3, files.map { it.fileName.toString().lowercase() }.toSet().size)
            val recordText = files.map(Files::readString).toSet()
            assertEquals(
                setOf("{\"label\":\"revised first\"}", "{\"label\":\"second\"}", "{\"label\":\"other model\"}"),
                recordText,
            )
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
}

private class RecordSaveModel(name: String) : RootDataModel<RecordSaveModel>(name = name) {
    val label by string(1u)
}
