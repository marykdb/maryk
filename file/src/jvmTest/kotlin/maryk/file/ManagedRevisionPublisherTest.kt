package maryk.file

import java.nio.file.Files
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManagedRevisionPublisherTest {
    @Test
    fun publishesFilesAndHashManifestBeforeCurrentPointer() {
        val output = Files.createTempDirectory("managed-export-")

        val revision = publishManagedRevision(
            output.toString(),
            listOf(
                ManagedExportFile("models/Person.json", "person".encodeToByteArray()),
                ManagedExportFile("schemas/Person.yaml", "schema".encodeToByteArray()),
            ),
            revisionId = "revision-1",
        )

        assertEquals(
            "person",
            Files.readString(output.resolve(".maryk-export/revisions/revision-1/models/Person.json")),
        )
        assertEquals(
            "revision-1\n",
            Files.readString(output.resolve(".maryk-export/current")),
        )
        assertEquals(
            "38a81e87e79631e602bf5fbd307ce2fcd382b1670c585ea09032aac778a80531  models/Person.json\n" +
                "df0ad6e43880f09c90ebf95f19110178aba6890df0010ebda7485029e2b543b4  schemas/Person.yaml\n",
            Files.readString(output.resolve(".maryk-export/revisions/revision-1/manifest.sha256")),
        )
        assertEquals(output.resolve(".maryk-export/revisions/revision-1").toString(), revision.directory)
    }

    @Test
    fun rejectsTraversalAndDuplicatePathsBeforeReplacingCurrentPointer() {
        val output = Files.createTempDirectory("managed-export-")
        publishManagedRevision(
            output.toString(),
            listOf(ManagedExportFile("safe.txt", "old".encodeToByteArray())),
            revisionId = "previous",
        )

        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(
                output.toString(),
                listOf(
                    ManagedExportFile("safe.txt", "first".encodeToByteArray()),
                    ManagedExportFile("safe.txt", "duplicate".encodeToByteArray()),
                ),
                revisionId = "failed",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(
                output.toString(),
                listOf(ManagedExportFile("../outside.txt", "outside".encodeToByteArray())),
                revisionId = "traversal",
            )
        }

        assertEquals("previous\n", Files.readString(output.resolve(".maryk-export/current")))
        assertTrue(Files.notExists(output.resolve("outside.txt")))
    }

    @Test
    fun rejectsCaseAliasesBeforeWritingRevision() {
        val output = Files.createTempDirectory("managed-export-")
        publishManagedRevision(
            output.toString(),
            listOf(ManagedExportFile("safe.txt", "old".encodeToByteArray())),
            revisionId = "previous",
        )

        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(
                output.toString(),
                listOf(
                    ManagedExportFile("A.json", "first".encodeToByteArray()),
                    ManagedExportFile("a.json", "second".encodeToByteArray()),
                ),
                revisionId = "case-alias",
            )
        }

        assertEquals("previous\n", Files.readString(output.resolve(".maryk-export/current")))
        assertTrue(Files.notExists(output.resolve(".maryk-export/revisions/case-alias")))
    }

    @Test
    fun preservesDistinctUnicodeOutputsOrRejectsFilesystemAliases() {
        val output = Files.createTempDirectory("managed-export-unicode-")
        try {
            val composed = "café.txt"
            val decomposed = "cafe\u0301.txt"
            Files.writeString(output.resolve(composed), "probe")
            val aliases = Files.exists(output.resolve(decomposed))
            publishManagedRevision(output.toString(), "original") { writeText("one.txt", "one") }
            fun publish() = publishManagedRevision(output.toString(), "unicode") {
                val first = path(composed)
                val second = path(decomposed)
                File.writeText(first, "first")
                File.writeText(second, "second")
            }
            if (aliases) {
                assertFailsWith<IllegalArgumentException> { publish() }
                assertEquals("original\n", Files.readString(output.resolve(".maryk-export/current")))
                assertTrue(Files.notExists(output.resolve(".maryk-export/revisions/unicode")))
            } else {
                val revision = publish()
                assertEquals("first", File.readText("${revision.directory}/$composed"))
                assertEquals("second", File.readText("${revision.directory}/$decomposed"))
            }
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsCaseAliasesWhileStagingStreamingWrites() {
        val output = Files.createTempDirectory("managed-export-")

        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(output.toString(), revisionId = "streaming-case-alias") {
                writeText("A.json", "first")
                writeText("a.json", "second")
            }
        }

        assertNull(File.readText(output.resolve(".maryk-export/current").toString()))
        assertTrue(Files.notExists(output.resolve(".maryk-export/revisions/streaming-case-alias")))
    }

    @Test
    fun rejectsCaseAliasesOfTheManagedManifestPath() {
        val output = Files.createTempDirectory("managed-export-")

        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(output.toString(), revisionId = "manifest-alias") {
                writeText("MANIFEST.SHA256", "forbidden")
            }
        }

        assertNull(File.readText(output.resolve(".maryk-export/current").toString()))
        assertTrue(Files.notExists(output.resolve(".maryk-export/revisions/manifest-alias")))
    }

    @Test
    fun rejectsExistingPartialRevisionDirectory() {
        val output = Files.createTempDirectory("managed-export-")
        Files.createDirectories(output.resolve(".maryk-export/revisions/partial"))
        Files.writeString(output.resolve(".maryk-export/revisions/partial/incomplete.json"), "{")

        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(output.toString(), listOf(ManagedExportFile("data.json", byteArrayOf())), revisionId = "partial")
        }
        assertEquals("{", Files.readString(output.resolve(".maryk-export/revisions/partial/incomplete.json")))
    }

    @Test
    fun rejectsBlankOutputAndWindowsReservedPathComponents() {
        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision("", listOf(ManagedExportFile("data.json", byteArrayOf())), revisionId = "blank")
        }
        val output = Files.createTempDirectory("managed-export-")
        listOf("CON", "aux.txt", "folder/NUL", "trailing.", "trailing ").forEach { path ->
            assertFailsWith<IllegalArgumentException> {
                publishManagedRevision(output.toString(), listOf(ManagedExportFile(path, byteArrayOf())), revisionId = "bad")
            }
        }
    }

    @Test
    fun supportsMaximumLengthRevisionIdsWithoutOversizedStagingNames() {
        val output = Files.createTempDirectory("managed-export-")
        val revisionId = "a".repeat(255)

        publishManagedRevision(output.toString(), listOf(ManagedExportFile("data.json", byteArrayOf())), revisionId)

        assertEquals("$revisionId\n", Files.readString(output.resolve(".maryk-export/current")))
    }

    @Test
    fun stagesStreamingWritesBeforePublishingCurrentPointer() {
        val output = Files.createTempDirectory("managed-export-")
        publishManagedRevision(
            output.toString(),
            listOf(ManagedExportFile("previous.txt", "previous".encodeToByteArray())),
            revisionId = "previous",
        )

        assertFailsWith<IllegalStateException> {
            publishManagedRevision(output.toString(), revisionId = "failed") {
                writeText("data.json", "[")
                appendText("data.json", "]")
                throw IllegalStateException("stop")
            }
        }

        assertEquals("previous\n", Files.readString(output.resolve(".maryk-export/current")))
        assertNull(File.readText(output.resolve(".maryk-export/revisions/failed/data.json").toString()))
        assertTrue(Files.list(output.resolve(".maryk-export/revisions")).use { paths ->
            paths.iterator().asSequence().none { path -> path.fileName.toString().startsWith(".staging-") }
        })
    }

    @Test
    fun rejectsDuplicateWritesAndReservedManifestPath() {
        val output = Files.createTempDirectory("managed-export-")

        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(output.toString(), revisionId = "duplicate") {
                writeText("data.json", "first")
                writeText("data.json", "second")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(output.toString(), revisionId = "manifest") {
                writeText("manifest.sha256", "forbidden")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            publishManagedRevision(output.toString(), revisionId = "path") {
                path("data.json")
                path("data.json")
            }
        }

        assertNull(File.readText(output.resolve(".maryk-export/current").toString()))
    }

    @Test
    fun publishesSuspendStreamingRevision() {
        val output = Files.createTempDirectory("managed-export-")

        runSuspend {
            publishManagedRevisionStreaming(output.toString(), revisionId = "streaming") {
                writeText("data.json", "[]")
            }
        }

        assertEquals("streaming\n", Files.readString(output.resolve(".maryk-export/current")))
        assertEquals("[]", Files.readString(output.resolve(".maryk-export/revisions/streaming/data.json")))
    }

    @Test
    fun removesMovedRevisionWhenPublishingCurrentPointerFails() {
        val output = Files.createTempDirectory("managed-export-")
        val root = output.resolve(".maryk-export").toString()
        val staging = ManagedExportStaging("$root/revisions/.staging-failed")
        staging.writeText("data.json", "[]")

        assertFailsWith<IllegalStateException> {
            publishStagedRevision(root, "$root/revisions/failed", "failed", staging) { _, _ ->
                throw IllegalStateException("pointer failed")
            }
        }

        assertNull(File.readText("$root/revisions/failed/data.json"))
        assertNull(File.readText("$root/revisions/failed/manifest.sha256"))
    }

    private fun <T> runSuspend(block: suspend () -> T): T {
        var outcome: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { outcome = result }
        })
        return requireNotNull(outcome).getOrThrow()
    }
}
