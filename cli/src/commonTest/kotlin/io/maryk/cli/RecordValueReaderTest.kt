package io.maryk.cli

import maryk.core.models.RootDataModel
import maryk.core.definitions.Definitions
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.DefinitionsContext
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.shared.ModelBoundProtoKind
import maryk.datastore.shared.modelBoundProtoHeader
import maryk.file.File
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.lib.exceptions.ParseException
import maryk.yaml.YamlWriter
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class RecordValueReaderTest {
    @Test
    fun legacyProtoAcceptsAnExportedSchemaWithIndexesAndCollections() {
        val model = IndexedRecordInputModel
        val path = "cli-record-input-${Random.nextInt()}.proto"
        val schemaPath = "$path.yaml"
        try {
            File.writeBytes(path, byteArrayOf(8, 1, 18, 3, 111, 110, 101, 26, 3, 116, 97, 103))
            File.writeText(schemaPath, buildString {
                Definitions.Serializer.writeObjectAsJson(Definitions(listOf(model)),
                    YamlWriter { append(it) }, DefinitionsConversionContext(DefinitionsContext()), skip = null)
            })
            val legacy = readRecordValues(model, path, SaveFormat.PROTO, useMeta = false, legacyProtoSchemaPath = schemaPath)
            assertEquals(1u, legacy.values[model.id.ref()])
            assertEquals("one", legacy.values[model.label.ref()])
            assertEquals(listOf("tag"), legacy.values[model.tags.ref()])
        } finally {
            File.delete(path)
            File.delete(schemaPath)
        }
    }

    @Test
    fun protoRequiresTheOriginalSchemaEvenWhenTheFieldTagsMatch() {
        val path = "cli-record-input-${Random.nextInt()}.proto"
        val schemaPath = "$path.yaml"
        val raw = byteArrayOf(10, 3, 111, 110, 101) // field 1, UTF-8 "one"
        try {
            val header = runBlocking { modelBoundProtoHeader(RecordInputModel, ModelBoundProtoKind.SingleRecordValues) }
            File.writeBytes(path, header + raw)
            val loaded = readRecordValues(RecordInputModel, path, SaveFormat.PROTO, useMeta = false)
            assertEquals("one", loaded.values[RecordInputModel.label.ref()])
            assertFailsWith<IllegalArgumentException> {
                readRecordValues(OtherRecordInputModel, path, SaveFormat.PROTO, useMeta = false)
            }
            assertFailsWith<IllegalArgumentException> {
                readRecordValues(RecordInputModel, path, SaveFormat.PROTO, useMeta = true)
            }

            File.writeBytes(path, raw)
            assertFailsWith<IllegalArgumentException> {
                readRecordValues(RecordInputModel, path, SaveFormat.PROTO, useMeta = false)
            }
            File.writeText(schemaPath, buildString {
                Definitions.Serializer.writeObjectAsJson(Definitions(listOf(RecordInputModel)),
                    YamlWriter { append(it) }, DefinitionsConversionContext(DefinitionsContext()), skip = null)
            })
            val legacy = readRecordValues(RecordInputModel, path, SaveFormat.PROTO, useMeta = false, legacyProtoSchemaPath = schemaPath)
            assertEquals(loaded, legacy)
            assertFailsWith<IllegalArgumentException> {
                readRecordValues(OtherRecordInputModel, path, SaveFormat.PROTO, useMeta = false, legacyProtoSchemaPath = schemaPath)
            }
        } finally {
            File.delete(path)
            File.delete(schemaPath)
        }
    }

    @Test
    fun countsAnnotatedYamlDocumentStarts() {
        val path = "cli-record-input-${Random.nextInt()}.yaml"
        try {
            File.writeText(path, "# Import notes\r--- # record\rlabel: one\r")
            val record = readRecordValues(RecordInputModel, path, SaveFormat.YAML, useMeta = false)
            assertEquals("one", record.values[RecordInputModel.label.ref()])

            File.writeText(path, "# Import notes\r--- # first\rlabel: one\r--- # second\rlabel: two\r")
            val error = assertFailsWith<IllegalArgumentException> {
                readRecordValues(RecordInputModel, path, SaveFormat.YAML, useMeta = false)
            }
            assertEquals("Expected one YAML record document, found 2.", error.message)
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun yamlRecordPreservesTrailingScalarWhitespace() {
        val path = "cli-record-input-${Random.nextInt()}.yaml"
        try {
            File.writeText(path, "---\nlabel: |+\n  retain me  \n\n")
            val record = readRecordValues(RecordInputModel, path, SaveFormat.YAML, useMeta = false)
            assertEquals("retain me  \n\n", record.values[RecordInputModel.label.ref()])
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun recordInputRejectsUnknownFieldsAndInvalidUtf8() {
        val path = "cli-record-input-${Random.nextInt()}.json"
        try {
            for (content in listOf("{\"label\":\"one\",\"extra\":\"two\"}", "[{\"label\":\"one\",\"extra\":\"two\"}]")) {
                File.writeText(path, content)
                assertFailsWith<ParseException> { readRecordValuesInput(RecordInputModel, path, SaveFormat.JSON) }
            }
            File.writeBytes(path, "{\"label\":\"".encodeToByteArray() + byteArrayOf(0xc0.toByte()) + "\"}".encodeToByteArray())
            assertFails { readRecordValuesInput(RecordInputModel, path, SaveFormat.JSON) }
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun jsonInputEndAllowsWhitespaceOnly() {
        val reader = readerAfterEmptyObject("{} \n")
        ensureJsonInputEnded(reader)
    }

    @Test
    fun jsonInputEndRejectsTrailingToken() {
        val reader = readerAfterEmptyObject("{} []")
        assertFails {
            ensureJsonInputEnded(reader)
        }
    }

    @Test
    fun protoInputReaderRejectsTrailingBytes() {
        assertFailsWith<IllegalArgumentException> {
            readProtoInputPayload(byteArrayOf(1, 2), "test") { reader ->
                reader()
            }
        }
    }

    @Test
    fun protoInputReaderRejectsOverread() {
        assertFailsWith<IllegalArgumentException> {
            readProtoInputPayload(byteArrayOf(1), "test") { reader ->
                val _ = reader()
                reader()
            }
        }
    }

    @Test
    fun fileInputIsReadWithTheConfiguredByteLimit() {
        val path = "cli-record-input-${Random.nextInt()}.json"
        try {
            File.writeText(path, "123456")

            val error = assertFailsWith<IllegalArgumentException> {
                readBytesInput(path, maxBytes = 5)
            }

            assertEquals("input file exceeds max size: 6 > 5 bytes", error.message)
        } finally {
            File.delete(path)
        }
    }
}

private object RecordInputModel : RootDataModel<RecordInputModel>() {
    val label by string(1u)
}

private object OtherRecordInputModel : RootDataModel<OtherRecordInputModel>() {
    val accountName by string(1u)
}

private object IndexedRecordInputModel : RootDataModel<IndexedRecordInputModel>(
    keyDefinition = { IndexedRecordInputModel.id.ref() },
    indexes = { listOf(IndexedRecordInputModel.label.ref()) },
) {
    val id by number(1u, type = UInt32, final = true)
    val label by string(2u)
    val tags by list(3u, required = false, valueDefinition = StringDefinition())
}

private fun readerAfterEmptyObject(content: String): JsonReader {
    val iterator = content.iterator()
    val reader = JsonReader { if (iterator.hasNext()) iterator.nextChar() else null }
    assertIs<JsonToken.StartObject>(reader.nextToken())
    assertIs<JsonToken.EndObject>(reader.nextToken())
    return reader
}
