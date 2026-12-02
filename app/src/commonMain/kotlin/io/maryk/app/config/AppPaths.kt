package io.maryk.app.config

expect fun storesFilePath(): String

expect fun ensureParentDirectory(path: String)

internal expect fun storeConfigPathExists(path: String): Boolean

internal expect fun <T> withStoreConfigLock(
    path: String,
    busyMessage: String = "Another instance is saving stores. Try again.",
    action: (String) -> T,
): T
