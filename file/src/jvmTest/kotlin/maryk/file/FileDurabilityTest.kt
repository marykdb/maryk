package maryk.file

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertTrue

class FileDurabilityTest {
    @Test
    fun syncsTemporaryFileAndItsParentDirectory() {
        val directory = Files.createTempDirectory("maryk-file-sync-")
        val path = directory.resolve("metadata.yml").toString()

        try {
            File.writeText(path, "metadata")

            assertTrue(File.syncFile(path))
            assertTrue(File.syncParentDirectory(path))
        } finally {
            Files.deleteIfExists(directory.resolve("metadata.yml"))
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun replacementOfPrivateExportRemainsOwnerOnly() {
        val directory = Files.createTempDirectory("maryk-private-export-")
        try {
            if (!Files.getFileStore(directory).supportsFileAttributeView("posix")) return
            val target = directory.resolve("record.json")
            Files.writeString(target, "old")
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"))
            File.writeBytesViaTemporaryFile(target.toString(), "new".encodeToByteArray())
            assertTrue(Files.getPosixFilePermissions(target) == PosixFilePermissions.fromString("rw-------"))
        } finally {
            Files.deleteIfExists(directory.resolve("record.json"))
            Files.deleteIfExists(directory)
        }
    }
}
