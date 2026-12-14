package io.maryk.app.config

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import maryk.datastore.shared.runCatchingNonFatal
import maryk.file.File
import maryk.file.writeTextViaTemporaryFile
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.json.JsonWriter

internal val sharedPinnedColumns by lazy { PinnedColumnsRepository() }

internal class PinnedColumnsRepository(
    private val path: String = storesFilePath().substringBeforeLast('/') + "/column-pins.json",
    private val legacyPins: () -> String = { AppPreferences.getString("ui.model.pins", "") },
) {
    private var hasSavedFile = storeConfigPathExists(path)
    var columns by mutableStateOf(runCatchingNonFatal { load(path) }.getOrDefault(emptyMap()))
        private set

    val needsMigration get() = columns.isNotEmpty() && !hasSavedFile

    fun update(change: (MutableMap<String, Set<String>>) -> Unit) {
        ensureParentDirectory(path)
        withStoreConfigLock(path, "Another instance is saving column pins. Try again.") { lockedPath ->
            val exists = storeConfigPathExists(lockedPath)
            require(!hasSavedFile || exists) { "The saved column pins file is missing." }
            val saved = load(lockedPath)
            val updated = saved.toMutableMap().also(change)
            if (updated != saved || saved.isNotEmpty() && !exists) {
                val json = buildString {
                    val writer = JsonWriter { append(it) }
                    writer.writeStartObject()
                    for ((key, paths) in updated) {
                        writer.writeFieldName(key)
                        writer.writeStartArray()
                        paths.forEach(writer::writeString)
                        writer.writeEndArray()
                    }
                    writer.writeEndObject()
                }
                require(json.encodeToByteArray().size <= MAX_COLUMN_PINS_BYTES) { "The column pins file would be too large." }
                File.writeTextViaTemporaryFile(lockedPath, json)
                hasSavedFile = true
            } else {
                hasSavedFile = exists
            }
            columns = updated
        }
    }

    private fun load(path: String): Map<String, Set<String>> {
        val bytes = File.readBytes(path, MAX_COLUMN_PINS_BYTES) ?: run {
            require(!storeConfigPathExists(path)) { "The column pins file is unavailable or too large." }
            return buildMap {
                for (entry in legacyPins().split(';')) {
                    if (entry.isEmpty()) continue
                    val parts = entry.split('=')
                    require(parts.size == 2 && parts[0].isNotBlank() && parts[0] !in this) {
                        "Invalid or duplicate legacy column pin group."
                    }
                    put(parts[0], parts[1].split(',').filter { it.isNotBlank() }.toSet())
                }
            }
        }
        val reader = JsonReader(bytes.decodeToString(throwOnInvalidSequence = true))
        require(reader.nextToken() is JsonToken.StartObject) { "Expected a column pins object." }
        val result = mutableMapOf<String, Set<String>>()
        while (true) {
            val field = reader.nextToken()
            if (field == JsonToken.EndObject) break
            val key = (field as? JsonToken.FieldName)?.value ?: error("Invalid column pin group.")
            require(key !in result && reader.nextToken() is JsonToken.StartArray) { "Invalid column pins for $key." }
            val paths = mutableSetOf<String>()
            while (true) {
                val value = reader.nextToken()
                if (value == JsonToken.EndArray) break
                paths += (value as? JsonToken.Value<*>)?.value as? String ?: error("Invalid column path for $key.")
            }
            result[key] = paths
        }
        require(reader.nextToken() == JsonToken.EndDocument) { "Unexpected data after the column pins object." }
        return result
    }
}

private const val MAX_COLUMN_PINS_BYTES = 4 * 1024 * 1024
