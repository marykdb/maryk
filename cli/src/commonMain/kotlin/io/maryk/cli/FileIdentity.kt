package io.maryk.cli

/** Whether two paths resolve to the same existing file or directory. */
internal expect fun sameFilesystemEntry(first: String, second: String): Boolean
