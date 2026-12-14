package io.maryk.app.config

import io.maryk.app.data.fileNameHash
import maryk.datastore.shared.runCatchingNonFatal
import maryk.file.File
import maryk.file.writeTextViaTemporaryFile

enum class StoreKind(val label: String) {
    ROCKS_DB("RocksDB"),
    FOUNDATION_DB("FoundationDB"),
    REMOTE("Remote"),
}

data class StoreDefinition(
    val id: String,
    val name: String,
    val type: StoreKind,
    val directory: String,
    val clusterFile: String? = null,
    val sshHost: String? = null,
    val sshUser: String? = null,
    val sshPort: Int? = null,
    val sshLocalPort: Int? = null,
    val sshIdentityFile: String? = null,
    val bearerTokenFile: String? = null,
) {
    fun displayLocation(): String = when (type) {
        StoreKind.ROCKS_DB -> directory
        StoreKind.FOUNDATION_DB -> buildString {
            append(directory)
            clusterFile?.takeIf { it.isNotBlank() }?.let { append(" (cluster: ").append(it).append(')') }
        }
        StoreKind.REMOTE -> buildString {
            append(directory)
            sshHost?.takeIf { it.isNotBlank() }?.let { host ->
                append(" (ssh: ")
                sshUser?.takeIf { it.isNotBlank() }?.let { user -> append(user).append('@') }
                append(host)
                sshPort?.takeIf { it != 22 }?.let { port -> append(':').append(port) }
                append(')')
            }
        }
    }
}

internal data class StoreConfigLoad(
    val stores: List<StoreDefinition>,
    val problemLines: List<Int>,
)

internal class StoreConfigConflict(val current: StoreConfigLoad, message: String) : IllegalStateException(message)

open class StoreRepository(
    private val path: String = storesFilePath(),
) {
    fun load(): List<StoreDefinition> = readConfig().rows.mapNotNull { it.definition }

    internal fun loadForBrowser(): StoreConfigLoad = readConfig().forBrowser()

    private fun StoreConfigDocument.forBrowser(): StoreConfigLoad {
        val stores = mutableListOf<StoreDefinition>()
        val problemLines = mutableListOf<Int>()
        val ids = mutableSetOf<String>()
        for ((line, definition, hasExtraFields) in rows) {
            if (definition == null || !ids.add(definition.id)) {
                problemLines += line
            } else {
                stores += definition
                if (hasExtraFields) problemLines += line
            }
        }
        return StoreConfigLoad(stores, problemLines)
    }

    private fun readConfig(configPath: String = path): StoreConfigDocument {
        val bytes = File.readBytes(configPath, MAX_STORE_CONFIG_BYTES) ?: run {
            if (File.size(configPath) != null) {
                throw IllegalArgumentException("Store configuration exceeds max size: $MAX_STORE_CONFIG_BYTES bytes")
            }
            check(!storeConfigPathExists(configPath)) { "Store configuration is unavailable or is not a regular file." }
            return StoreConfigDocument("", emptyList())
        }
        val content = runCatchingNonFatal { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrElse {
            throw IllegalArgumentException("Store configuration is not valid UTF-8.", it)
        }
        var start = 0
        val rows = content.lineSequence()
            .mapIndexedNotNull { index, line ->
                val lineStart = start
                val lineEnd = lineStart + line.length
                start = when {
                    content.startsWith("\r\n", lineEnd) -> lineEnd + 2
                    lineEnd < content.length -> lineEnd + 1
                    else -> lineEnd
                }
                val text = if (index == 0) line.removePrefix("\uFEFF") else line
                if (text.isBlank() || text.trimStart().startsWith("#")) return@mapIndexedNotNull null
                val parts = splitFields(text)
                val rowStart = lineStart + line.length - text.length
                StoreConfigRow(index + 1, parseLine(parts), parts.drop(11).any { it.isNotBlank() }, rowStart, lineEnd, start)
            }
            .toList()
        return StoreConfigDocument(content, rows)
    }

    open fun save(stores: List<StoreDefinition>) {
        ensureParentDirectory(path)
        withStoreConfigLock(path) { configPath -> writeConfig(configPath, formatStoreFile(stores)) }
    }

    internal fun updateStore(expected: StoreDefinition?, replacement: StoreDefinition?): List<StoreDefinition> {
        val id = (replacement ?: checkNotNull(expected)).id
        require(expected == null || expected.id == id)
        ensureParentDirectory(path)
        return withStoreConfigLock(path) { configPath ->
            val document = readConfig(configPath)
            val fresh = document.forBrowser()
            if (fresh.problemLines.isNotEmpty()) {
                throw StoreConfigConflict(fresh, "The saved configuration needs attention before editing.")
            }
            val row = document.rows.firstOrNull { it.definition?.id == id }
            val current = row?.definition
            if (current != expected && current != replacement) {
                throw StoreConfigConflict(fresh, "This store changed. Close this dialog and reopen it to review the saved settings.")
            }
            val updated = if (current == replacement) fresh.stores else buildList {
                addAll(fresh.stores.filterNot { it.id == id })
                replacement?.let(::add)
            }
            updated.sortedBy { it.name.lowercase() }.also {
                if (current != replacement) {
                    writeConfig(configPath, document.replaceRow(row, replacement))
                }
            }
        }
    }

    private fun StoreConfigDocument.replaceRow(row: StoreConfigRow?, replacement: StoreDefinition?): String {
        if (row != null) {
            return if (replacement == null) content.removeRange(row.start, row.nextStart)
            else content.replaceRange(row.start, row.end, encodeStore(replacement))
        }
        val store = checkNotNull(replacement)
        if (content.isEmpty()) return formatStoreFile(listOf(store))
        val lineEnding = if ("\r\n" in content) "\r\n" else "\n"
        val separator = if (content.endsWith('\n') || content.endsWith('\r')) "" else lineEnding
        return content + separator + encodeStore(store) + lineEnding
    }

    private fun formatStoreFile(stores: List<StoreDefinition>): String = buildString {
        appendLine("# Maryk app store connections")
        appendLine("# id\tname\ttype\tpath_or_url\tcluster\tssh_host\tssh_user\tssh_port\tssh_local_port\tssh_identity_file\tbearer_token_file")
        val ids = mutableSetOf<String>()
        for (store in stores) {
            require(ids.add(store.id)) { "Duplicate store ID in configuration" }
            appendLine(encodeStore(store))
        }
    }

    private fun encodeStore(store: StoreDefinition): String {
        require(store.id.isNotBlank()) { "Store ID cannot be blank" }
        val line = listOf(
            store.id,
            store.name,
            store.type.name,
            store.directory,
            store.clusterFile.orEmpty(),
            store.sshHost.orEmpty(),
            store.sshUser.orEmpty(),
            store.sshPort?.toString().orEmpty(),
            store.sshLocalPort?.toString().orEmpty(),
            store.sshIdentityFile.orEmpty(),
            store.bearerTokenFile.orEmpty(),
        ).joinToString("\t", transform = ::encode)
        require(parseLine(splitFields(line)) != null) { "Invalid store name, directory or port" }
        // The reader treats a leading # as a comment and a first-line BOM as a file marker.
        return if (line.trimStart().startsWith('#') || line.startsWith('\uFEFF')) "\\$line" else line
    }

    private fun writeConfig(configPath: String, content: String) {
        require(content.encodeToByteArray().size <= MAX_STORE_CONFIG_BYTES) {
            "Store configuration would exceed max size: $MAX_STORE_CONFIG_BYTES bytes"
        }
        File.writeTextViaTemporaryFile(configPath, content)
    }

    private fun parseLine(parts: List<String>): StoreDefinition? {
        if (parts.size < 4) return null
        val id = decode(parts[0]).ifBlank { "legacy-${parts.joinToString("\t").fileNameHash()}" }
        val name = decode(parts[1])
        val type = decode(parts[2]).let { value ->
            StoreKind.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
        } ?: return null
        val directory = decode(parts[3])
        if (name.isBlank() || directory.isBlank()) return null
        val clusterFile = parts.getOrNull(4)?.let { decode(it) }?.ifBlank { null }
        val sshHost = parts.getOrNull(5)?.let { decode(it) }?.ifBlank { null }
        val sshUser = parts.getOrNull(6)?.let { decode(it) }?.ifBlank { null }
        val sshPort = (parsePort(parts.getOrNull(7)) ?: return null).value
        val sshLocalPort = (parsePort(parts.getOrNull(8)) ?: return null).value
        val sshIdentityFile = parts.getOrNull(9)?.let { decode(it) }?.ifBlank { null }
        val bearerTokenFile = parts.getOrNull(10)?.let { decode(it) }?.ifBlank { null }
        return StoreDefinition(
            id = id,
            name = name,
            type = type,
            directory = directory,
            clusterFile = clusterFile,
            sshHost = sshHost,
            sshUser = sshUser,
            sshPort = sshPort,
            sshLocalPort = sshLocalPort,
            sshIdentityFile = sshIdentityFile,
            bearerTokenFile = bearerTokenFile,
        )
    }

    private fun encode(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(ch)
            }
        }
    }

    private fun decode(value: String): String {
        if (!value.contains('\\')) return value
        val result = StringBuilder()
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch != '\\' || index == value.lastIndex) {
                result.append(ch)
                index += 1
                continue
            }
            val next = value[index + 1]
            when (next) {
                't' -> result.append('\t')
                'n' -> result.append('\n')
                'r' -> result.append('\r')
                '\\' -> result.append('\\')
                else -> result.append(next)
            }
            index += 2
        }
        return result.toString()
    }

    private fun splitFields(line: String): List<String> {
        val parts = mutableListOf<String>()
        val buffer = StringBuilder()
        var index = 0
        while (index < line.length) {
            val ch = line[index]
            if (ch == '\t') {
                parts += buffer.toString()
                buffer.clear()
            } else {
                buffer.append(ch)
            }
            index += 1
        }
        parts += buffer.toString()
        return parts
    }

    private fun parsePort(value: String?): ParsedPort? {
        val decoded = value?.let { decode(it) }?.ifBlank { null } ?: return ParsedPort(null)
        val port = decoded.toIntOrNull() ?: return null
        return if (port in 1..65535) ParsedPort(port) else null
    }

}

private data class StoreConfigDocument(val content: String, val rows: List<StoreConfigRow>)

private data class StoreConfigRow(
    val line: Int,
    val definition: StoreDefinition?,
    val hasExtraFields: Boolean,
    val start: Int,
    val end: Int,
    val nextStart: Int,
)

private data class ParsedPort(val value: Int?)

private const val MAX_STORE_CONFIG_BYTES = 1024 * 1024
