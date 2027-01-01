package io.maryk.cli

import maryk.file.File
import maryk.file.ManagedExportFile
import maryk.file.publishManagedRevision
import maryk.file.resolveFilePath
import maryk.file.sha256Hex
import maryk.file.writeBytesViaTemporaryFile

enum class SaveFormat(val extension: String) {
    YAML("yaml"),
    JSON("json"),
    PROTO("proto"),
    KOTLIN("kt"),
}

data class KotlinSaveResult(
    val files: Map<String, String>,
)

data class SaveContext(
    val key: String,
    val dataYaml: String,
    val dataJson: String,
    val dataProto: ByteArray,
    val metaYaml: String,
    val metaJson: String,
    val metaProto: ByteArray,
    val noDepsYaml: String? = null,
    val noDepsJson: String? = null,
    val noDepsProto: ByteArray? = null,
    val kotlinGenerator: ((packageName: String) -> KotlinSaveResult)? = null,
    val kotlinNoDepsGenerator: ((packageName: String) -> KotlinSaveResult)? = null,
) {
    val supportsNoDeps: Boolean
        get() = noDepsYaml != null || noDepsJson != null || noDepsProto != null || kotlinNoDepsGenerator != null

    fun save(
        directory: String,
        format: SaveFormat,
        includeMeta: Boolean,
        packageName: String? = null,
        noDeps: Boolean = false,
    ): String = save(
        directory = directory,
        format = format,
        includeMeta = includeMeta,
        packageName = packageName,
        noDeps = noDeps,
        legacyDirect = false,
    )

    /**
     * Saves output with an explicit publication mode.
     *
     * Keep the five-argument overload above: CLI integrations may link to its JVM signature.
     */
    fun save(
        directory: String,
        format: SaveFormat,
        includeMeta: Boolean,
        packageName: String?,
        noDeps: Boolean,
        legacyDirect: Boolean,
    ): String = save(directory, format, includeMeta, packageName, noDeps, legacyDirect, record = null)

    internal fun save(
        directory: String,
        format: SaveFormat,
        includeMeta: Boolean,
        packageName: String?,
        noDeps: Boolean,
        legacyDirect: Boolean,
        record: LoadContext?,
        asOfVersion: ULong? = null,
    ): String {
        val safeKey = record?.exportFileStem(asOfVersion)
            ?: (sanitizeSaveFileName(key) + exportVersionSuffix(asOfVersion))
        if (format == SaveFormat.KOTLIN) {
            val generator = if (noDeps) kotlinNoDepsGenerator else kotlinGenerator
            generator ?: return if (noDeps) {
                "No-deps Kotlin output not available for this data."
            } else {
                "Kotlin output not available for this data."
            }
            val packageValue = packageName ?: return "Kotlin save requires --package <name>."
            val outputs = generator(packageValue)
            val safeFiles = linkedMapOf<String, String>()
            val originalFileByNormalizedName = mutableMapOf<String, String>()
            outputs.files.forEach { (fileName, content) ->
                val safeFileName = sanitizeSaveFileName(fileName)
                if (safeFileName in safeFiles) {
                    return "Kotlin save failed: duplicate output file name `$safeFileName` after sanitizing."
                }
                originalFileByNormalizedName.put(safeFileName.lowercase(), safeFileName)?.let { first ->
                    return "Kotlin save failed: output file names `$first` and `$safeFileName` " +
                        "collide after case normalization."
                }
                safeFiles[safeFileName] = content
            }
            val names = safeFiles.keys.sorted()
            val summary = names.joinToString(", ")
            val files = safeFiles.map { (fileName, content) ->
                ManagedExportFile(fileName, content.encodeToByteArray(throwOnInvalidSequence = true))
            }
            if (!legacyDirect) {
                val revision = publishManagedRevision(
                    outputDirectory = directory,
                    files = files,
                )
                return "Saved managed Kotlin revision ${revision.id} via ${managedExportCurrentPath(directory)} (${names.size}): $summary"
            }
            files.forEach { (fileName, content) ->
                File.writeBytesViaTemporaryFile(resolveFilePath(directory, fileName), content)
            }
            return "Saved Kotlin files to $directory (${names.size}): $summary"
        }

        val dataContents = serialized(format, metadata = false, noDeps = noDeps)
            ?: return "No-deps output not available for this data."
        val metaContents = if (includeMeta) serialized(format, metadata = true, noDeps = noDeps) else null
        return writeSavedOutput(directory, safeKey, format, dataContents, metaContents, legacyDirect)
    }

    private fun serialized(format: SaveFormat, metadata: Boolean, noDeps: Boolean): ByteArray? = when (format) {
        SaveFormat.YAML -> (if (noDeps) noDepsYaml else if (metadata) metaYaml else dataYaml)?.encodeToByteArray(throwOnInvalidSequence = true)
        SaveFormat.JSON -> (if (noDeps) noDepsJson else if (metadata) metaJson else dataJson)?.encodeToByteArray(throwOnInvalidSequence = true)
        SaveFormat.PROTO -> if (noDeps) noDepsProto else if (metadata) metaProto else dataProto
        SaveFormat.KOTLIN -> error("Kotlin output is generated as a file set.")
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SaveContext) return false

        if (key != other.key) return false
        if (dataYaml != other.dataYaml) return false
        if (dataJson != other.dataJson) return false
        if (!dataProto.contentEquals(other.dataProto)) return false
        if (metaYaml != other.metaYaml) return false
        if (metaJson != other.metaJson) return false
        if (!metaProto.contentEquals(other.metaProto)) return false
        if (noDepsYaml != other.noDepsYaml) return false
        if (noDepsJson != other.noDepsJson) return false
        if (!noDepsProto.contentEqualsOrNull(other.noDepsProto)) return false
        if ((kotlinGenerator != null) != (other.kotlinGenerator != null)) return false
        if ((kotlinNoDepsGenerator != null) != (other.kotlinNoDepsGenerator != null)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + dataYaml.hashCode()
        result = 31 * result + dataJson.hashCode()
        result = 31 * result + dataProto.contentHashCode()
        result = 31 * result + metaYaml.hashCode()
        result = 31 * result + metaJson.hashCode()
        result = 31 * result + metaProto.contentHashCode()
        result = 31 * result + (noDepsYaml?.hashCode() ?: 0)
        result = 31 * result + (noDepsJson?.hashCode() ?: 0)
        result = 31 * result + (noDepsProto?.contentHashCode() ?: 0)
        result = 31 * result + (kotlinGenerator != null).hashCode()
        result = 31 * result + (kotlinNoDepsGenerator != null).hashCode()
        return result
    }

    private fun ByteArray?.contentEqualsOrNull(other: ByteArray?): Boolean {
        if (this == null && other == null) return true
        if (this == null || other == null) return false
        return this.contentEquals(other)
    }
}

internal fun writeSavedOutput(
    basePath: String,
    fileStem: String,
    format: SaveFormat,
    dataContents: ByteArray,
    metaContents: ByteArray?,
    legacyDirect: Boolean,
): String {
    val dataName = "$fileStem.${format.extension}"
    val metaName = "$fileStem.meta.${format.extension}"
    if (metaContents != null && !legacyDirect) {
        val revision = publishManagedRevision(
            outputDirectory = basePath,
            files = listOf(ManagedExportFile(dataName, dataContents), ManagedExportFile(metaName, metaContents)),
        )
        return "Saved managed revision ${revision.id} via ${managedExportCurrentPath(basePath)}: $dataName, $metaName"
    }

    val dataPath = resolveFilePath(basePath, dataName)
    File.writeBytesViaTemporaryFile(dataPath, dataContents)
    if (metaContents != null) {
        val metaPath = resolveFilePath(basePath, metaName)
        File.writeBytesViaTemporaryFile(metaPath, metaContents)
        return "Saved to $dataPath and $metaPath"
    }
    return "Saved to $dataPath"
}

internal fun LoadContext.exportFileStem(asOfVersion: ULong? = null): String {
    val modelName = dataModel.Meta.name
    val encodedKey = key.toString()
    val digest = sha256Hex("$modelName\u0000$encodedKey".encodeToByteArray(throwOnInvalidSequence = true))
    val label = sanitizeSaveFileName(modelName).take(64)
    return "$label.${encodedKey.take(32)}~$digest${exportVersionSuffix(asOfVersion)}"
}

private fun exportVersionSuffix(version: ULong?) = version?.let { ".at-$it" }.orEmpty()

private const val MAX_SAVE_FILE_NAME_LENGTH = 120

private val windowsReservedSaveFileNames = setOf(
    "CON",
    "PRN",
    "AUX",
    "NUL",
    "COM1",
    "COM2",
    "COM3",
    "COM4",
    "COM5",
    "COM6",
    "COM7",
    "COM8",
    "COM9",
    "LPT1",
    "LPT2",
    "LPT3",
    "LPT4",
    "LPT5",
    "LPT6",
    "LPT7",
    "LPT8",
    "LPT9",
)

private val invalidFilename = Regex("[^A-Za-z0-9._-]")

internal fun sanitizeSaveFileName(value: String): String {
    val normalized = value
        .trim()
        .replace(invalidFilename, "_")
        .trim('.')
        .ifBlank { "data" }

    val reservedSafe = if (normalized.substringBefore('.').uppercase() in windowsReservedSaveFileNames) {
        "_$normalized"
    } else {
        normalized
    }

    return reservedSafe
        .take(MAX_SAVE_FILE_NAME_LENGTH)
        .trimEnd('.')
        .ifBlank { "data" }
}

internal fun managedExportCurrentPath(directory: String): String =
    resolveFilePath(directory, ".maryk-export/current")
