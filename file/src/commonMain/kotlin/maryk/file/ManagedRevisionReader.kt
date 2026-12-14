package maryk.file

internal const val MAX_MANIFEST_BYTES = 64L * 1024 * 1024

private data class ManagedImportLocation(val revision: String, val manifest: String, val relativePath: String)

internal expect fun resolvedInputPath(path: String): String

/**
 * Check [bytes] already read from [path] against the manifest of that specific export revision.
 * Returns its revision id, or null for a standalone file. A missing, incomplete or mismatched
 * entry throws before the caller parses or applies the data. A checksum cannot prove origin.
 */
fun verifyManagedExportFile(path: String, bytes: ByteArray): String? {
    val location = managedLocation(path) ?: managedLocation(resolvedInputPath(path)) ?: return null
    require(location.revision.isSafeRevisionId()) {
        "Choose a published export revision."
    }
    val expected = location.readChecksum()
    require(sha256Hex(bytes) == expected) {
        "The checksum for ${location.relativePath} does not match export revision ${location.revision}. Choose an intact export."
    }
    return location.revision
}

private fun managedLocation(path: String): ManagedImportLocation? {
    val parts = path.replace(filePathSeparator, '/').split('/')
    val root = parts.indices.firstOrNull { index ->
        parts[index].equals(".maryk-export", ignoreCase = true) &&
            parts.getOrNull(index + 1).equals("revisions", ignoreCase = true)
    } ?: return null
    val revision = parts.getOrNull(root + 2) ?: return null
    if (revision.isEmpty() || parts.size <= root + 3 || parts.drop(root + 2).any { it == "." || it == ".." || it.isEmpty() }) {
        return null // Resolve relative components using the platform's filesystem rules.
    }
    val directory = parts.take(root + 3).joinToString("/")
    return ManagedImportLocation(revision, "$directory/manifest.sha256", parts.drop(root + 3).joinToString("/"))
}

/** Match one UTF-8 name without keeping the whole manifest alongside a large data file. */
private fun ManagedImportLocation.readChecksum(): String {
    val name = relativePath.encodeToByteArray(throwOnInvalidSequence = true)
    val hash = ByteArray(64)
    val nameStart = hash.size + 2
    var total = 0L
    var position = 0
    var matches = true
    var expected: String? = null
    val read = File.readChunks(manifest) { chunk ->
        total += chunk.size
        require(total <= MAX_MANIFEST_BYTES) { "Export manifest exceeds 64 MiB." }
        for (byte in chunk) {
            val char = byte.toInt().toChar()
            when {
                char == '\n' -> {
                    require(position > nameStart) { "Incomplete export manifest entry." }
                    if (matches && position == nameStart + name.size) {
                        require(expected == null) { "Duplicate export manifest entry for $relativePath." }
                        expected = hash.decodeToString()
                    }
                    position = 0
                    matches = true
                    continue
                }
                position < hash.size -> {
                    require(char in '0'..'9' || char in 'a'..'f') { "Invalid checksum in export manifest." }
                    hash[position] = byte
                }
                position < nameStart -> require(char == ' ') { "Invalid export manifest entry." }
                matches -> matches = name.getOrNull(position - nameStart) == byte
            }
            position++
        }
    }
    require(read) { "Cannot read manifest.sha256 for export revision $revision." }
    require(position == 0) { "Incomplete export manifest." }
    return requireNotNull(expected) { "The export manifest does not list $relativePath." }
}
