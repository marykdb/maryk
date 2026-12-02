package maryk.file

internal expect val filePathSeparator: Char

/** Joins a filesystem directory and a relative path using the host platform's path rules. */
fun resolveFilePath(directory: String, relativePath: String): String {
    if (directory.isEmpty()) return relativePath
    val endsWithSeparator = directory.last() == '/' || directory.last() == filePathSeparator
    val windowsDrive = directory.length == 2 && directory.hasWindowsDrivePrefix()
    return if (endsWithSeparator || windowsDrive) "$directory$relativePath" else "$directory/$relativePath"
}

internal fun String.hasWindowsDrivePrefix(): Boolean = filePathSeparator == '\\' && length >= 2 &&
    (this[0] in 'A'..'Z' || this[0] in 'a'..'z') && this[1] == ':'
