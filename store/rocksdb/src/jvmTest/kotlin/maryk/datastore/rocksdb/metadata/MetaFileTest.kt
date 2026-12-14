package maryk.datastore.rocksdb.metadata

import kotlin.text.CharacterCodingException
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.file.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MetaFileTest {
    private lateinit var path: String

    @BeforeTest
    fun setUp() {
        path = createTestDBFolder("meta-file")
    }

    @AfterTest
    fun tearDown() {
        deleteFolder(path)
    }

    @Test
    fun writesAndReadsMetaFileRoundTrip() {
        val metas = linkedMapOf<UInt, ModelMeta>(
            1u to ModelMeta("ModelName", 16),
            2u to ModelMeta("Another Model", 8),
        )

        writeStoreMetaFile(path, StoreMeta(metas, CURRENT_INDEX_KEY_FORMAT_VERSION))

        // Verify exact YAML structure
        val expected = """
            |version: 3
            |indexKeyFormatVersion: 2
            |models:
            |  1:
            |    name: ModelName
            |    keySize: 16
            |  2:
            |    name: Another Model
            |    keySize: 8
            |
        """.trimMargin()

        val stored = File.readText("$path/MARYK_META.yml")
        assertEquals(expected, stored)

        val readBack = readMetaFile(path)
        assertEquals(metas, readBack)
        assertEquals(CURRENT_INDEX_KEY_FORMAT_VERSION, readStoreMetaFile(path).indexKeyFormatVersion)
    }

    @Test
    fun invalidCataloguesCannotReplaceReadableMetadata() {
        val original = mapOf(1u to ModelMeta("Original", 16))
        writeMetaFile(path, original)
        for (invalid in listOf(
            mapOf(1u to ModelMeta("Same", 8), 2u to ModelMeta("Same", 16)),
            mapOf(0u to ModelMeta("Reserved", 8)),
            mapOf(1u to ModelMeta(" ", 8)),
            mapOf(1u to ModelMeta("one\ntwo", 8)),
            mapOf(1u to ModelMeta("é".repeat(2 * 1024 * 1024), 8)),
        )) {
            assertFailsWith<IllegalArgumentException> { writeMetaFile(path, invalid) }
            assertEquals(original, readMetaFile(path))
        }
    }

    @Test
    fun rejectsInvalidStoredIdentities() {
        for (row in listOf("0: {name: Reserved, keySize: 8}", "1: {name: ' ', keySize: 8}")) {
            assertFailsWith<IllegalArgumentException> { parseStoreMeta("models: {$row}") }
        }
    }

    @Test
    fun replacesExistingCompleteMetaFile() {
        writeMetaFile(path, mapOf(1u to ModelMeta("Old", 8)))

        writeMetaFile(path, mapOf(2u to ModelMeta("New", 16)))

        assertEquals(mapOf(2u to ModelMeta("New", 16)), readMetaFile(path))
    }

    @Test
    fun rejectsMalformedUtf8InStoredModelName() {
        val prefix = "version: 3\nindexKeyFormatVersion: 2\nmodels:\n  1:\n    name: ".encodeToByteArray()
        val suffix = "\n    keySize: 16\n".encodeToByteArray()
        File.writeBytes("$path/MARYK_META.yml", prefix + byteArrayOf(0xc3.toByte(), 0x28) + suffix)

        assertFailsWith<CharacterCodingException> { readStoreMetaFile(path) }
    }

    @Test
    fun readsModelNamesAndKeySizes() {
        val metas = mapOf<UInt, ModelMeta>(
            5u to ModelMeta("Fancy", 12),
            9u to ModelMeta("Other", 24),
        )
        writeMetaFile(path, metas)

        val readBack = readMetaFile(path)
        assertEquals(metas, readBack)

        val names = readModelNames(path)
        val keySizes = readModelKeySizes(path)

        assertEquals(mapOf(5u to "Fancy", 9u to "Other"), names)
        assertEquals(mapOf(5u to 12, 9u to 24), keySizes)
    }

    @Test
    fun returnsEmptyMapWhenFileMissing() {
        val readBack = readMetaFile(path)
        assertTrue(readBack.isEmpty())
        assertTrue(readModelNames(path).isEmpty())
        assertTrue(readModelKeySizes(path).isEmpty())
    }

    @Test
    fun rejectsInvalidKeySizes() {
        File.writeText(
            "$path/MARYK_META.yml",
            """
                |version: 1
                |indexKeyFormatVersion: 2
                |models:
                |  1:
                |    name: Broken
                |    keySize: 0
                |
            """.trimMargin()
        )

        assertFailsWith<IllegalArgumentException> {
            readMetaFile(path)
        }

        assertFailsWith<IllegalArgumentException> {
            ModelMeta("Broken", -1)
        }
    }

    @Test
    fun rejectsOverflowingKeySizes() {
        File.writeText(
            "$path/MARYK_META.yml",
            """
                |version: 1
                |indexKeyFormatVersion: 2
                |models:
                |  1:
                |    name: Broken
                |    keySize: 4294967297
                |
            """.trimMargin()
        )

        assertFailsWith<IllegalArgumentException> {
            readMetaFile(path)
        }
    }

    @Test
    fun rejectsNonIntegerKeySizes() {
        File.writeText(
            "$path/MARYK_META.yml",
            """
                |version: 1
                |indexKeyFormatVersion: 2
                |models:
                |  1:
                |    name: Broken
                |    keySize: 1.5
                |
            """.trimMargin()
        )

        assertFailsWith<IllegalArgumentException> {
            readMetaFile(path)
        }
    }

    @Test
    fun rejectsIncompleteModelInsteadOfDroppingItFromTheInventory() {
        File.writeText("$path/MARYK_META.yml", """
            version: 3
            indexKeyFormatVersion: 2
            models:
              1:
                name: Unreadable
        """.trimIndent())

        assertFailsWith<IllegalArgumentException> { readStoreMetaFile(path) }
    }

    @Test
    fun rejectsASecondSpellingOfTheSameModelId() {
        File.writeText("$path/MARYK_META.yml", """
            version: 3
            indexKeyFormatVersion: 2
            models:
              1:
                name: First
                keySize: 16
              01:
                name: Second
                keySize: 8
        """.trimIndent())

        assertFailsWith<IllegalArgumentException> { readStoreMetaFile(path) }
    }

    @Test
    fun rejectsTheSameModelNameBoundToTwoStoredIds() {
        File.writeText("$path/MARYK_META.yml", """
            version: 3
            indexKeyFormatVersion: 2
            models:
              1:
                name: ReusedName
                keySize: 16
              2:
                name: ReusedName
                keySize: 16
        """.trimIndent())

        assertFailsWith<IllegalArgumentException> { readStoreMetaFile(path) }
    }

    @Test
    fun defaultsMissingIndexKeyFormatVersionToLegacy() {
        File.writeText(
            "$path/MARYK_META.yml",
            """
                |version: 1
                |models:
                |  1:
                |    name: Legacy
                |    keySize: 8
                |
            """.trimMargin()
        )

        val storeMeta = readStoreMetaFile(path)
        assertEquals(LEGACY_INDEX_KEY_FORMAT_VERSION, storeMeta.indexKeyFormatVersion)
        assertEquals(mapOf(1u to ModelMeta("Legacy", 8)), storeMeta.models)
    }

    @Test
    fun unknownFieldsDoNotHideFollowingMetadata() {
        File.writeText("$path/MARYK_META.yml", """
            extension: {ignored: true}
            indexKeyFormatVersion: 2
            models:
              1:
                extension: {ignored: true}
                name: KnownModel
                keySize: 16
        """.trimIndent())
        assertEquals(StoreMeta(mapOf(1u to ModelMeta("KnownModel", 16)), 2), readStoreMetaFile(path))

        File.writeText("$path/MARYK_META.yml", "extension: true\nversion: 4\nmodels: {}")
        assertFailsWith<IllegalArgumentException> { readStoreMetaFile(path) }
    }

    @Test
    fun rejectsUnsupportedFutureMetaFileVersion() {
        File.writeText(
            "$path/MARYK_META.yml",
            """
                |version: 4
                |indexKeyFormatVersion: 2
                |models: {}
                |
            """.trimMargin()
        )

        assertFailsWith<IllegalArgumentException> {
            readStoreMetaFile(path)
        }
    }
}
