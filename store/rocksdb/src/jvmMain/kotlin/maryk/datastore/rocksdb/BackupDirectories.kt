package maryk.datastore.rocksdb

import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.io.File

internal actual fun canonicalBackupDirectory(path: String): String {
    require(path.isNotBlank() && '\u0000' !in path) { "Invalid backup directory" }
    jniPath(path)
    val file = File(path).canonicalFile
    jniPath(file.path)
    require(file.isDirectory) { "Directory must already exist: $path" }
    return if (File.separatorChar == '\\') file.path.replace('\\', '/') else file.path
}

internal actual fun tryCreateRocksDirectory(path: String, privateDirectory: Boolean): Boolean {
    val nioPath = jniPath(path)
    if (privateDirectory || File.separatorChar == '\\') return File(path).mkdir()
    return try {
        Files.createDirectory(nioPath, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")))
        true
    } catch (_: IOException) {
        false
    }
}

internal actual fun removeBackupDirectory(path: String) {
    check(File(path).delete()) { "Cannot remove restore completion guard: $path" }
}

internal actual fun removeBackupVerificationDirectory(path: String) {
    Files.newDirectoryStream(jniPath(path)).use { entries ->
        for (entry in entries) Files.delete(entry)
    }
    Files.delete(jniPath(path))
}

internal actual fun backupPathExists(path: String): Boolean = Files.exists(jniPath(path), NOFOLLOW_LINKS)

internal actual fun lockBackupRepository(directory: String): AutoCloseable {
    val file = RandomAccessFile("$directory/.maryk-backup.lock", "rw")
    try {
        val lock = checkNotNull(file.channel.tryLock()) { "Backup repository already has an owner: $directory" }
        return object : AutoCloseable {
            override fun close() {
                try { lock.release() } finally { file.close() }
            }
        }
    } catch (error: Throwable) {
        file.close()
        throw error
    }
}

internal actual fun backupDirectorySyncRequired(): Boolean = File.separatorChar != '\\'

private fun jniPath(path: String): Path {
    require(path.none { it in '\uD800'..'\uDFFF' }) {
        "RocksDB JNI backup paths cannot contain supplementary Unicode characters"
    }
    // Unlike java.io.File canonicalization, NIO rejects characters that the
    // filesystem charset cannot represent, including on an ASCII JVM locale.
    return File(path).toPath()
}

internal actual fun backupOwnershipFileKey(directory: String): String? = try {
    if (File.separatorChar == '\\') {
        // OpenJDK's Windows BasicFileAttributes.fileKey() is null. Windows locks
        // are handle-based and do not suffer POSIX's unrelated-close release.
        "windows:${directory.lowercase()}"
    } else {
        val attributes = Files.readAttributes(File(directory, ".maryk-backup.lock").toPath(), BasicFileAttributes::class.java)
        checkNotNull(attributes.fileKey()) { "Backup filesystem does not provide stable file identities" }.toString()
    }
} catch (_: NoSuchFileException) {
    null
}
