package io.maryk.app.config

import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

actual fun storesFilePath(): String {
    val home = System.getProperty("user.home").orEmpty().ifBlank { "." }
    return "$home/.maryk/app/stores.conf"
}

actual fun ensureParentDirectory(path: String) {
    val parent: Path = Paths.get(path).parent ?: return
    Files.createDirectories(parent)
}

internal actual fun storeConfigPathExists(path: String): Boolean = Files.exists(Path.of(path), NOFOLLOW_LINKS)

internal actual fun <T> withStoreConfigLock(path: String, busyMessage: String, action: (String) -> T): T {
    val configured = Path.of(path).toAbsolutePath()
    val config = if (Files.exists(configured, NOFOLLOW_LINKS)) configured.toRealPath()
    else configured.parent.toRealPath().resolve(configured.fileName)
    // Keep the sidecar in place so replacing the config never changes which file is locked.
    val lockPath = config.resolveSibling("${config.fileName}.lock")
    FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        }
        checkNotNull(lock) { busyMessage }
        lock.use { return action(config.toString()) }
    }
}
