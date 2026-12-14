package maryk.file

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.startCoroutine
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManagedRevisionPublisherTest {
    @Test
    fun portableChecksumsAgreeWithTheJdkAcrossBlockAndFileChunkBoundaries() {
        val random = Random(493)
        val reference = MessageDigest.getInstance("SHA-256")
        for (size in (0..256) + listOf(65535, 65536, 65537, 131073)) {
            val input = random.nextBytes(size)
            val hash = reference.digest(input)
            assertEquals(hash.toHexString(), sha256Hex(input))
            for (chunk in listOf(7, 55, 64, 65, 65536)) {
                val portable = PortableSha256()
                for (offset in input.indices step chunk) {
                    portable.update(input.copyOfRange(offset, minOf(size, offset + chunk)))
                }
                assertContentEquals(hash, portable.finish(), "size=$size, chunk=$chunk")
            }
        }
    }

    @Test
    fun publishesToALiteralBackslashDirectoryOnPosix() {
        if (filePathSeparator == '\\') return
        val base = Files.createTempDirectory("managed-export-path-")
        try {
            val requested = Files.createDirectory(base.resolve("exports\\"))
            val neighboring = Files.createDirectory(base.resolve("exports"))
            publishManagedRevision(
                requested.toString(),
                listOf(ManagedExportFile("record.txt", "correct directory".encodeToByteArray())),
                revisionId = "literal-directory",
            )

            assertEquals("literal-directory\n", Files.readString(requested.resolve(".maryk-export/current")))
            assertNull(File.size(neighboring.resolve(".maryk-export/current").toString()))
        } finally {
            base.toFile().deleteRecursively()
        }
    }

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
        listOf("CON", "aux.txt", "folder/NUL", "broken\uD800", "trailing.", "trailing ").forEach { path ->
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
    fun cancellationBeforePointerReplacementKeepsThePreviousRevisionReadable() {
        val output = Files.createTempDirectory("managed-export-canceled-")
        val root = output.resolve(".maryk-export")
        val current = root.resolve("current")
        val revisions = root.resolve("revisions")
        try {
            val previous = publishManagedRevision(output.toString(), revisionId = "previous") {
                writeText("data.json", "[]")
            }
            val previousManifest = Files.readString(revisions.resolve("previous/manifest.sha256"))
            assertFailsWith<CancellationException> {
                runSuspend {
                    publishManagedRevisionStreaming(output.toString(), revisionId = "canceled", beforePublish = {
                        val temporaryPointer = Files.list(root).use { entries ->
                            entries.toList().single { it.fileName.toString().endsWith(".tmp") }
                        }
                        assertEquals("canceled\n", Files.readString(temporaryPointer))
                        assertEquals("previous\n", Files.readString(current))
                        assertEquals("[1]", Files.readString(revisions.resolve("canceled/data.json")))
                        throw CancellationException("canceled before pointer replacement")
                    }) {
                        writeText("data.json", "[1]")
                    }
                }
            }
            val selected = Files.readString(current).trim()
            assertEquals(previous.id, selected)
            assertEquals("[]", Files.readString(revisions.resolve("$selected/data.json")))
            assertEquals(previousManifest, Files.readString(revisions.resolve("$selected/manifest.sha256")))
            assertEquals(listOf(revisions.resolve(selected)), Files.list(revisions).use { it.toList() })
            assertEquals(setOf(current, revisions), Files.list(root).use { it.toList().toSet() })
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun syncsNestedDirectoryEntriesBeforeSelectingARevision() {
        val output = Files.createTempDirectory("managed-export-directories-")
        val root = output.resolve(".maryk-export")
        val revisions = root.resolve("revisions")
        val target = revisions.resolve("next")
        val stagedPath = revisions.resolve(".staging-next")
        try {
            publishManagedRevision(output.toString(), revisionId = "previous") {
                writeText("data.json", "[]")
            }
            val staging = ManagedExportStaging(stagedPath.toString())
            staging.writeText("a/b/data.json", "[1]")
            val synced = mutableListOf<String>()
            assertFailsWith<IllegalStateException> {
                publishStagedRevision(root.toString(), target.toString(), "next", staging, syncDirectoryEntry = {
                    synced += it
                    if (it == "$root/revisions") error("directory entry sync failed")
                })
            }
            assertEquals(
                listOf("$stagedPath/a/b/.", "$stagedPath/a/.", "$stagedPath/.", target.toString(), "$root/revisions"),
                synced,
            )
            assertEquals("previous\n", Files.readString(root.resolve("current")))
            assertTrue(Files.notExists(target))
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun keepsTheSelectedRevisionWhenTheMoveSucceedsButReportsFailure() {
        val output = Files.createTempDirectory("managed-export-pointer-uncertain-")
        val root = output.resolve(".maryk-export")
        val revisions = root.resolve("revisions")
        val target = revisions.resolve("next")
        try {
            publishManagedRevision(output.toString(), revisionId = "previous") { writeText("data.json", "[]") }
            val staging = ManagedExportStaging(revisions.resolve(".staging-next").toString())
            staging.writeText("data.json", "[1]")
            assertFailsWith<IllegalStateException> {
                publishStagedRevision(root.toString(), target.toString(), "next", staging) { source, destination ->
                    moveAtomicReplace(source, destination)
                    error("Lost acknowledgement of the pointer move")
                }
            }
            assertEquals("next\n", Files.readString(root.resolve("current")))
            assertEquals("[]", Files.readString(revisions.resolve("previous/data.json")))
            assertEquals("[1]", Files.readString(target.resolve("data.json")))
            assertTrue(Files.isRegularFile(target.resolve("manifest.sha256")))
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun unsupportedAtomicReplacementKeepsTheOldSelectionAndAllowsRetry() {
        val output = Files.createTempDirectory("managed-export-pointer-unsupported-")
        val root = output.resolve(".maryk-export")
        val revisions = root.resolve("revisions")
        val target = revisions.resolve("next")
        try {
            publishManagedRevision(output.toString(), revisionId = "previous") { writeText("data.json", "[]") }
            val staging = ManagedExportStaging(revisions.resolve(".staging-next").toString())
            staging.writeText("data.json", "[1]")
            assertFailsWith<AtomicMoveNotSupportedException> {
                publishStagedRevision(root.toString(), target.toString(), "next", staging) { source, destination ->
                    assertEquals("next\n", File.readText(source))
                    assertEquals("previous\n", File.readText(destination))
                    throw AtomicMoveNotSupportedException(source, destination, "unsupported")
                }
            }
            assertEquals("previous\n", Files.readString(root.resolve("current")))
            assertTrue(Files.notExists(target))
            assertTrue(Files.list(root).use { paths -> paths.noneMatch { it.toString().endsWith(".tmp") } })
            publishManagedRevision(output.toString(), revisionId = "next") { writeText("data.json", "[2]") }
            assertEquals("[2]", Files.readString(target.resolve("data.json")))
            assertEquals("next\n", Files.readString(root.resolve("current")))
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun keepsBothCompleteRevisionsIfTheCurrentDirectorySyncFails() {
        val output = Files.createTempDirectory("managed-export-pointer-sync-")
        val root = output.resolve(".maryk-export")
        val revisions = root.resolve("revisions")
        val target = revisions.resolve("next")
        try {
            publishManagedRevision(output.toString(), revisionId = "previous") {
                writeText("data.json", "[]")
            }
            val current = root.resolve("current")
            val staging = ManagedExportStaging(revisions.resolve(".staging-next").toString())
            staging.writeText("data.json", "[1]")
            assertFailsWith<IllegalStateException> {
                publishStagedRevision(root.toString(), target.toString(), "next", staging, syncDirectoryEntry = {
                    if (it == "$root/current") {
                        assertEquals("next\n", Files.readString(current))
                        error("current directory sync failed")
                    }
                })
            }
            assertEquals("next\n", Files.readString(current))
            assertEquals("[]", Files.readString(revisions.resolve("previous/data.json")))
            assertEquals("[1]", Files.readString(target.resolve("data.json")))
            assertTrue(Files.isRegularFile(target.resolve("manifest.sha256")))
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun flushesNewOutputAncestorsBeforeUpdatingCurrent() {
        val output = Files.createTempDirectory("managed-export-open-ancestors-")
        val root = output.resolve("created/deeper/.maryk-export")
        val revisions = root.resolve("revisions")
        val target = revisions.resolve("next")
        try {
            val ancestors = missingManagedOutputAncestors(root.toString())
            val expected = if (managedExportDirectorySyncRequired()) {
                listOf(output.resolve("created/deeper").toString(), output.resolve("created").toString())
            } else emptyList()
            assertEquals(expected, ancestors)
            val current = root.resolve("current")
            val staging = ManagedExportStaging(revisions.resolve(".staging-next").toString())
            staging.writeText("data.json", "[1]")
            val entries = mutableListOf<String>()
            publishStagedRevision(root.toString(), target.toString(), "next", staging, outputAncestors = ancestors, syncDirectoryEntry = {
                if (it in ancestors) assertTrue(Files.notExists(current))
                entries += it
            })
            assertEquals(expected + "$root/current", entries.takeLast(expected.size + 1))
            assertEquals("next\n", Files.readString(current))
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    @Test
    fun defaultStreamingPublicationChecksTheJobAfterWriting() = runBlocking {
        val output = Files.createTempDirectory("managed-export-canceled-job-")
        try {
            publishManagedRevision(output.toString(), revisionId = "previous") {
                writeText("data.json", "[]")
            }
            launch {
                publishManagedRevisionStreaming(output.toString(), revisionId = "canceled") {
                    writeText("data.json", "[1]")
                    currentCoroutineContext().cancel()
                }
            }.join()
            val root = output.resolve(".maryk-export")
            assertEquals("previous\n", Files.readString(root.resolve("current")))
            assertTrue(Files.notExists(root.resolve("revisions/canceled")))
        } finally {
            output.toFile().deleteRecursively()
        }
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
