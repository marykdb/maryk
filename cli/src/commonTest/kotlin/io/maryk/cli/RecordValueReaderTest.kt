package io.maryk.cli

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.file.File
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.lib.exceptions.ParseException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class RecordValueReaderTest {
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

private fun readerAfterEmptyObject(content: String): JsonReader {
    val iterator = content.iterator()
    val reader = JsonReader { if (iterator.hasNext()) iterator.nextChar() else null }
    assertIs<JsonToken.StartObject>(reader.nextToken())
    assertIs<JsonToken.EndObject>(reader.nextToken())
    return reader
}
