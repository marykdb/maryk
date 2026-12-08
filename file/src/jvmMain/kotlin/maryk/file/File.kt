package maryk.file

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

private const val maxFileSize = Int.MAX_VALUE.toLong()

actual object File {
    actual fun size(path: String): Long? {
        val file = File(path)
        return if (file.isFile) file.length() else null
    }

    actual fun readText(path: String): String? {
        return readBytes(path)?.decodeToString()
    }

    actual fun readText(path: String, maxBytes: Int): String? =
        readBytes(path, maxBytes)?.decodeToString()

    actual fun readBytes(path: String): ByteArray? {
        return readBytes(path, Int.MAX_VALUE)
    }

    actual fun readBytes(path: String, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0) { "Maximum byte count cannot be negative" }
        val file = File(path)
        if (!file.isFile) return null
        if ((size(path) ?: return null) > minOf(maxFileSize, maxBytes.toLong())) return null
        file.inputStream().use { input ->
            val initialCapacity = minOf(file.length(), maxBytes.toLong(), 8192L).toInt()
            val output = ByteArrayOutputStream(initialCapacity)
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (total < maxBytes) {
                val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                if (count < 0) return output.toByteArray()
                if (count > 0) {
                    output.write(buffer, 0, count)
                    total += count
                }
            }
            return if (input.read() < 0) output.toByteArray() else null
        }
    }

    actual fun readChunks(path: String, chunkSize: Int, onChunk: (ByteArray) -> Unit): Boolean {
        require(chunkSize > 0) { "Chunk size must be positive" }
        val file = File(path)
        if (!file.isFile) return false
        file.inputStream().use { input ->
            val buffer = ByteArray(chunkSize)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                if (size > 0) onChunk(buffer.copyOf(size))
            }
        }
        return true
    }

    actual fun writeText(path: String, contents: String) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeText(contents)
    }

    actual fun writeBytes(path: String, contents: ByteArray) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.writeBytes(contents)
    }

    actual fun appendText(path: String, contents: String) {
        val file = File(path)
        file.parentFile?.mkdirs()
        file.appendText(contents)
    }

    actual fun moveReplace(sourcePath: String, destinationPath: String) {
        try {
            Files.move(Path.of(sourcePath), Path.of(destinationPath), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(Path.of(sourcePath), Path.of(destinationPath), REPLACE_EXISTING)
        }
    }

    actual fun syncFile(path: String): Boolean =
        runCatching {
            FileChannel.open(Path.of(path), READ).use { it.force(true) }
        }.isSuccess

    actual fun syncParentDirectory(path: String): Boolean =
        runCatching {
            val parent = Path.of(path).parent ?: Path.of(".")
            FileChannel.open(parent, READ).use { it.force(true) }
        }.isSuccess

    actual fun delete(path: String): Boolean = File(path).delete()
}

internal actual fun writeBytesExclusively(path: String, contents: ByteArray, onClaimed: () -> Unit) {
    val target = Path.of(path)
    target.parent?.let(Files::createDirectories)
    val attributes = if (supportsPosixPermissions(target.parent ?: Path.of(".")))
        arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else emptyArray()
    Files.newByteChannel(target, setOf(CREATE_NEW, WRITE), *attributes).use { channel ->
        onClaimed()
        writeFully(channel, contents)
    }
}

internal actual fun createPrivateExportDirectory(path: String) {
    val target = Path.of(path)
    target.parent?.let(Files::createDirectories)
    if (supportsPosixPermissions(target.parent ?: Path.of("."))) {
        Files.createDirectory(target, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    } else Files.createDirectory(target)
}

private fun supportsPosixPermissions(directory: Path): Boolean {
    // Android forbids FileStore lookup, but supports POSIX attributes on app-owned paths.
    return if (System.getProperty("java.runtime.name") == "Android Runtime") {
        Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null
    } else {
        Files.getFileStore(directory).supportsFileAttributeView(PosixFileAttributeView::class.java)
    }
}

internal actual fun managedExportDirectorySyncRequired(): Boolean = File.separatorChar != '\\'

internal actual val filePathSeparator: Char = File.separatorChar

internal fun writeFully(channel: WritableByteChannel, contents: ByteArray) {
    val buffer = ByteBuffer.wrap(contents)
    while (buffer.hasRemaining()) {
        check(channel.write(buffer) > 0) { "Could not write complete file contents" }
    }
}

internal actual fun pathExists(path: String): Boolean =
    Files.exists(Path.of(path), java.nio.file.LinkOption.NOFOLLOW_LINKS)
