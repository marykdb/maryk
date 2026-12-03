@file:OptIn(UnsafeNumber::class)
@file:Suppress("REDUNDANT_CALL_OF_CONVERSION_METHOD")
package maryk.file

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.F_OK
import platform.posix.O_APPEND
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.access
import platform.posix.close
import platform.posix.errno
import platform.posix.mkdir
import platform.posix.open
import platform.posix.read
import platform.posix.rename
import platform.posix.fsync
import platform.posix.stat
import platform.posix.write

private fun fileExists(path: String): Boolean = access(path, F_OK) == 0
private const val maxFileSize = Int.MAX_VALUE.toLong()
private const val posixFileTypeMask = 0xF000
private const val posixRegularFile = 0x8000

private fun createParentDirectories(path: String): Boolean {
    val parentPath = path.substringBeforeLast('/', "")
    if (parentPath.isEmpty()) return true

    val segments = parentPath.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return true

    var current = if (parentPath.startsWith("/")) "/" else ""
    for (segment in segments) {
        current = when {
            current == "/" -> "/$segment"
            current.isEmpty() -> segment
            else -> "$current/$segment"
        }

        if (!fileExists(current)) {
            val result = mkdir(current, 0x1EDu) // 0755
            if (result != 0 && !fileExists(current)) {
                return false
            }
        }
    }

    return true
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun writeBytesExclusively(path: String, contents: ByteArray, onClaimed: () -> Unit) {
    if (!createParentDirectories(path)) throw IllegalStateException("Could not create parent directories for $path")
    val fd = open(path, O_WRONLY or O_CREAT or O_EXCL, 0x180)
    if (fd < 0) throw IllegalStateException("Could not create temporary file: $path")
    try {
        onClaimed()
        writeAll(fd, contents)
    } finally {
        close(fd)
    }
}

internal actual fun createPrivateExportDirectory(path: String) {
    if (!createParentDirectories(path)) throw IllegalStateException("Could not create parent directories for $path")
    if (mkdir(path, 0x1C0u) != 0) throw IllegalStateException("Could not create private export directory: $path")
}

internal actual fun pathExists(path: String): Boolean = fileExists(path)

@OptIn(ExperimentalForeignApi::class)
private fun fileSize(path: String): Long? {
    return memScoped {
        val st = alloc<stat>()
        val res = stat(path, st.ptr)
        if (res == 0 && (st.st_mode.toInt() and posixFileTypeMask) == posixRegularFile) st.st_size else null
    }
}

actual object File {
    @OptIn(ExperimentalForeignApi::class)
    actual fun size(path: String): Long? = fileSize(path)

    @OptIn(ExperimentalForeignApi::class)
    actual fun readText(path: String): String? {
        return readBytes(path)?.decodeToString()
    }

    actual fun readText(path: String, maxBytes: Int): String? =
        readBytes(path, maxBytes)?.decodeToString()

    @OptIn(ExperimentalForeignApi::class)
    actual fun readBytes(path: String): ByteArray? {
        return readBytes(path, Int.MAX_VALUE)
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun readBytes(path: String, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0) { "Maximum byte count cannot be negative" }
        if (!fileExists(path)) return null
        val size = fileSize(path) ?: return null
        if (size <= 0) return ByteArray(0)
        if (size > minOf(maxFileSize, maxBytes.toLong())) return null
        val fd = open(path, O_RDONLY, 0)
        if (fd < 0) return null
        try {
            val buffer = ByteArray(size.toInt())
            buffer.usePinned { pinned ->
                var offset = 0
                while (offset < buffer.size) {
                    val readBytes = read(fd, pinned.addressOf(offset), (buffer.size - offset).convert())
                    if (readBytes < 0 && errno == EINTR) continue
                    if (readBytes < 0) return null
                    if (readBytes.toLong() == 0L) break
                    offset += readBytes.toInt()
                }
                if (offset != buffer.size) return buffer.copyOf(offset)

                val probe = ByteArray(1)
                probe.usePinned { probePinned ->
                    while (true) {
                        val count = read(fd, probePinned.addressOf(0), 1.convert())
                        if (count < 0 && errno == EINTR) continue
                        if (count < 0) return null
                        return if (count.toLong() == 0L) buffer else null
                    }
                }
                return null
            }
        } finally {
            close(fd)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun readChunks(path: String, chunkSize: Int, onChunk: (ByteArray) -> Unit): Boolean {
        require(chunkSize > 0) { "Chunk size must be positive" }
        if (!fileExists(path) || fileSize(path) == null) return false
        val fd = open(path, O_RDONLY, 0)
        if (fd < 0) return false
        try {
            val buffer = ByteArray(chunkSize)
            buffer.usePinned { pinned ->
                while (true) {
                    val count = read(fd, pinned.addressOf(0), buffer.size.convert())
                    if (count < 0 && errno == EINTR) continue
                    if (count < 0) return false
                    if (count.toLong() == 0L) return true
                    onChunk(buffer.copyOf(count.toInt()))
                }
            }
        } finally {
            close(fd)
        }
        return false
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun writeText(path: String, contents: String) {
        if (!createParentDirectories(path)) throw IllegalStateException("Could not create parent directories for $path")
        val fd = open(path, O_WRONLY or O_CREAT or O_TRUNC, 0x1A4) // 0644
        if (fd < 0) throw IllegalStateException("Could not open file for writing: $path")
        try {
            val bytes = contents.encodeToByteArray()
            writeAll(fd, bytes)
        } finally {
            close(fd)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun writeBytes(path: String, contents: ByteArray) {
        if (!createParentDirectories(path)) throw IllegalStateException("Could not create parent directories for $path")
        val fd = open(path, O_WRONLY or O_CREAT or O_TRUNC, 0x1A4) // 0644
        if (fd < 0) throw IllegalStateException("Could not open file for writing: $path")
        try {
            writeAll(fd, contents)
        } finally {
            close(fd)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun appendText(path: String, contents: String) {
        if (!createParentDirectories(path)) throw IllegalStateException("Could not create parent directories for $path")
        val fd = open(path, O_WRONLY or O_CREAT or O_APPEND, 0x1A4)
        if (fd < 0) throw IllegalStateException("Could not open file for appending: $path")
        try {
            val bytes = contents.encodeToByteArray()
            writeAll(fd, bytes)
        } finally {
            close(fd)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun moveReplace(sourcePath: String, destinationPath: String) {
        check(rename(sourcePath, destinationPath) == 0) {
            "Could not replace $destinationPath with $sourcePath"
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun syncFile(path: String): Boolean = sync(path)

    @OptIn(ExperimentalForeignApi::class)
    actual fun syncParentDirectory(path: String): Boolean =
        sync(parentDirectory(path))

    @OptIn(ExperimentalForeignApi::class)
    actual fun delete(path: String): Boolean = platform.posix.remove(path) == 0
}

@OptIn(ExperimentalForeignApi::class)
private fun sync(path: String): Boolean {
    val fd = open(path, O_RDONLY, 0)
    if (fd < 0) return false
    try {
        return fsync(fd) == 0
    } finally {
        close(fd)
    }
}

internal actual fun managedExportDirectorySyncRequired(): Boolean = true

internal actual val filePathSeparator: Char = '/'

private fun parentDirectory(path: String): String {
    val separatorIndex = path.lastIndexOf('/')
    return when {
        separatorIndex < 0 -> "."
        separatorIndex == 0 -> "/"
        else -> path.substring(0, separatorIndex)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun writeAll(fd: Int, bytes: ByteArray) {
    bytes.usePinned { pinned ->
        var offset = 0
        while (offset < bytes.size) {
            val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
            if (written < 0 && errno == EINTR) continue
            if (written <= 0) {
                throw IllegalStateException("Could not write file contents")
            }
            offset += written.toInt()
        }
    }
}
