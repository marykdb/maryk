package maryk.file

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class FileTest {
    @Test
    fun failedTemporaryClaimLeavesTheOtherWritersFileIntact() {
        val base = "fileStoreCompetingTemporary-${Random.nextLong()}"
        val destination = "$base.txt"
        val temporary = "$base.tmp"
        try {
            File.writeText(destination, "published")
            File.writeText(temporary, "another writer")
            assertFailsWith<Exception> {
                File.writeAtomically(destination, "new".encodeToByteArray(), temporaryPath = temporary)
            }
            assertEquals("another writer", File.readText(temporary))
            assertEquals("published", File.readText(destination))
        } finally {
            File.delete(temporary)
            File.delete(destination)
        }
    }

    @Test
    fun temporaryFilesRemainBesideRootAndNestedDestinations() {
        val windows = filePathSeparator == '\\'
        listOf(
            "/file" to "/",
            "file" to "",
            "/folder/file" to "/folder/",
            "C:\\file" to if (windows) "C:\\" else "",
            "C:file" to if (windows) "C:" else "",
            "C:\\folder/file" to "C:\\folder/",
        ).forEach { (destination, parent) ->
            val temporary = temporarySiblingPath(destination)
            assertEquals(parent, temporary.substring(0, temporary.lastIndexOf(".maryk-")))
        }
    }

    @Test
    fun resolvesFilePathsUsingHostSeparatorsAndRoots() {
        val windows = filePathSeparator == '\\'
        assertEquals("file", resolveFilePath("", "file"))
        assertEquals("/file", resolveFilePath("/", "file"))
        assertEquals("exports/file", resolveFilePath("exports", "file"))
        assertEquals("exports/file", resolveFilePath("exports/", "file"))
        assertEquals(if (windows) "exports\\file" else "exports\\/file", resolveFilePath("exports\\", "file"))
        assertEquals(if (windows) "C:file" else "C:/file", resolveFilePath("C:", "file"))
        assertEquals(if (windows) "C:\\file" else "C:\\/file", resolveFilePath("C:\\", "file"))
    }

    @Test
    fun writeAndReadBack() {
        val path = "fileStoreTest-${Random.nextInt()}.txt"

        assertNull(File.readText(path))
        assertNull(File.size(path))

        File.writeText(path, "hello")
        assertEquals("hello", File.readText(path))
        assertEquals(5L, File.size(path))

        File.writeText(path, "bye")
        assertEquals("bye", File.readText(path))
        assertEquals(3L, File.size(path))

        assertEquals(true, File.delete(path))
        assertNull(File.readText(path))
        assertNull(File.size(path))
    }

    @Test
    fun appendText() {
        val path = "fileStoreAppend-${Random.nextInt()}.txt"

        File.writeText(path, "a")
        File.appendText(path, "b")
        File.appendText(path, "c")

        assertEquals("abc", File.readText(path))

        File.delete(path)
    }

    @Test
    fun writeCreatesParentDirectories() {
        val path = "build/fileStoreNested-${Random.nextInt()}/nested/value.txt"

        File.writeText(path, "hello")

        assertEquals("hello", File.readText(path))

        File.delete(path)
    }

    @Test
    fun failedPublicationReleasesRevisionIdForRetry() {
        val output = "build/managed-export-retry-${Random.nextLong()}"
        val root = "$output/.maryk-export"
        val revision = "$root/revisions/retry"
        val staging = ManagedExportStaging("$root/revisions/.staging-failed")
        try {
            staging.writeText("models/data.json", "old")
            val failure = IllegalStateException("pointer failed")
            assertSame(failure, assertFailsWith<IllegalStateException> {
                publishStagedRevision(root, revision, "retry", staging) { _, _ -> throw failure }
            })
            assertFalse(pathExists("$root/current"))
            assertFalse(pathExists(revision))

            publishManagedRevision(output, revisionId = "retry") { writeText("models/data.json", "new") }
            assertEquals("retry\n", File.readText("$root/current"))
            assertEquals("new", File.readText("$revision/models/data.json"))
        } finally {
            staging.cleanup()
            staging.cleanup(revision)
            File.delete("$root/current")
            File.delete("$root/revisions")
            File.delete(root)
            File.delete(output)
        }
    }

    @Test
    fun temporaryFileWriteReplacesExistingContents() {
        val path = "fileStoreAtomic-${Random.nextInt()}.txt"

        try {
            File.writeText(path, "old")
            File.writeTextViaTemporaryFile(path, "new")

            assertEquals("new", File.readText(path))
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun temporaryFileSyncFailurePreservesExistingContentsAndCleansTemporaryFile() {
        val path = "fileStoreAtomicFailure-${Random.nextInt()}.txt"
        var temporaryPath: String? = null

        try {
            File.writeText(path, "old")

            assertFailsWith<IllegalStateException> {
                File.writeTextViaTemporaryFile(path, "new") { temporary ->
                    temporaryPath = temporary
                    false
                }
            }

            assertEquals("old", File.readText(path))
            assertNotNull(temporaryPath)
            assertNull(File.readText(temporaryPath))
        } finally {
            File.delete(path)
            temporaryPath?.let(File::delete)
        }
    }

    @Test
    fun exclusiveWritesDoNotReplaceExistingFiles() {
        val path = "fileStoreExclusive-${Random.nextInt()}.txt"
        try {
            File.writeText(path, "old")

            assertFailsWith<Exception> {
                writeBytesExclusively(path, "new".encodeToByteArray())
            }

            assertEquals("old", File.readText(path))
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun moveReplaceReplacesExistingContents() {
        val sourcePath = "fileStoreMoveSource-${Random.nextInt()}.txt"
        val destinationPath = "fileStoreMoveDestination-${Random.nextInt()}.txt"

        try {
            File.writeText(sourcePath, "new")
            File.writeText(destinationPath, "old")

            File.moveReplace(sourcePath, destinationPath)

            assertNull(File.readText(sourcePath))
            assertEquals("new", File.readText(destinationPath))
        } finally {
            File.delete(sourcePath)
            File.delete(destinationPath)
        }
    }

    @Test
    fun directoryIsNotReadableFile() {
        assertNull(File.size("."))
        assertNull(File.readText("."))
        assertNull(File.readBytes("."))
    }

    @Test
    fun readsRegularFilesInBoundedChunks() {
        val path = "fileStoreChunks-${Random.nextInt()}.txt"
        try {
            File.writeText(path, "abcdef")
            val chunks = mutableListOf<String>()

            assertEquals(true, File.readChunks(path, 2) { chunks += it.decodeToString() })
            assertEquals(listOf("ab", "cd", "ef"), chunks)
            assertFalse(File.readChunks("missing-$path", 2) {})
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun boundedReadRejectsContentOverLimit() {
        val path = "fileStoreBounded-${Random.nextInt()}.txt"
        try {
            File.writeText(path, "abcdef")

            assertEquals("abcdef", File.readText(path, 6))
            assertNull(File.readText(path, 5))
            assertNull(File.readBytes(path, 5))
        } finally {
            File.delete(path)
        }
    }

    @Test
    fun windowsParentDirectoriesTreatUncShareAsRoot() {
        assertEquals(
            listOf("\\\\server\\share\\folder", "\\\\server\\share\\folder\\nested"),
            windowsParentDirectories("\\\\server\\share\\folder\\nested\\value.txt"),
        )
        assertEquals(
            listOf("C:\\folder", "C:\\folder\\nested"),
            windowsParentDirectories("C:\\folder\\nested\\value.txt"),
        )
    }
}
