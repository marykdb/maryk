package maryk.file

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ManagedRevisionReaderTest {
    @Test
    fun readsOnlyTheSelectedRevisionsEntryEvenAfterCurrentMoves() {
        val folder = "managed-reader-${Random.nextLong()}"
        val root = "$folder/.maryk-export"
        val bytes = byteArrayOf(0, 1, -1, 2)
        val name = "nested/test 🐈 file.pb"
        val standalone = "$folder/copy.pb"
        try {
            val revision = publishManagedRevision(folder, listOf(ManagedExportFile(name, bytes)), "old")
            publishManagedRevision(folder, listOf(ManagedExportFile(name, byteArrayOf(3))), "new")
            val file = "${revision.directory}/$name"
            val manifest = revision.manifestPath
            val entry = checkNotNull(File.readText(manifest))
            // Split the selected checksum, separator and UTF-8 name across chunk boundaries.
            for (split in listOf(20, 65, 80)) {
                val prefixLength = 64 * 1024 - split
                val prior = "0".repeat(64) + "  " + "x".repeat(prefixLength - 67) + "\n"
                File.writeText(manifest, prior + entry)
                assertEquals(revision.id, verifyManagedExportFile(file, bytes))
            }
            assertEquals(revision.id, verifyManagedExportFile("${revision.directory}/./$name", bytes))
            assertFailsWith<IllegalArgumentException> { verifyManagedExportFile(file, byteArrayOf(3)) }
            for (bad in listOf("", entry + entry, entry.replace(name, "other.pb"), entry.drop(1), entry.dropLast(1))) {
                File.writeText(manifest, bad)
                assertFailsWith<IllegalArgumentException> { verifyManagedExportFile(file, bytes) }
            }
            File.delete(manifest)
            assertFailsWith<IllegalArgumentException> { verifyManagedExportFile(file, bytes) }
            File.writeBytes(standalone, bytes)
            assertNull(verifyManagedExportFile(standalone, bytes))
        } finally {
            for (id in listOf("old", "new")) {
                val directory = "$root/revisions/$id"
                File.delete("$directory/$name")
                File.delete("$directory/nested")
                File.delete("$directory/manifest.sha256")
                File.delete(directory)
            }
            File.delete("$root/revisions")
            File.delete("$root/current")
            File.delete(root)
            File.delete(standalone)
            File.delete(folder)
        }
    }
}
