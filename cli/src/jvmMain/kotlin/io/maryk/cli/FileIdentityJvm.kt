package io.maryk.cli

import java.nio.file.Files
import java.nio.file.Path
import maryk.datastore.shared.runCatchingNonFatal

internal actual fun sameFilesystemEntry(first: String, second: String): Boolean =
    runCatchingNonFatal { Files.isSameFile(Path.of(first), Path.of(second)) }.getOrDefault(false)
