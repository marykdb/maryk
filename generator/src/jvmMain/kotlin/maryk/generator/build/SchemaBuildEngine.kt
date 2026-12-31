package maryk.generator.build

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.text.Normalizer
import java.util.Comparator
import java.util.Locale
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationStatus
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsConversionContext
import maryk.core.yaml.MarykYamlModelReader
import maryk.core.yaml.marykYamlDocumentBody
import maryk.core.yaml.splitMarykYamlDocuments
import maryk.generator.kotlin.GenerationContext
import maryk.generator.kotlin.generateKotlin
import maryk.generator.kotlin.kotlinIdentifier
import maryk.json.JsonReader
import maryk.json.JsonToken

class SchemaBuildException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

data class GenerationResult(
    val files: List<Path>,
)

data class CompatibilityReport(
    val reasons: List<String>,
) {
    val isCompatible: Boolean
        get() = reasons.isEmpty()
}

data class LoadedSchema(
    val path: Path,
    val model: IsRootDataModel,
)

object SchemaBuildEngine {
    private const val managedOutputMarker = ".maryk-generator-output"
    private const val managedOutputMarkerContents = "Managed by the Maryk generator."
    private val supportedExtensions = setOf("yaml", "yml", "json")
    private val windowsReservedFileBaseNames = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    fun discoverSchemas(roots: Iterable<Path>): List<Path> {
        val files = linkedSetOf<Path>()
        for (root in roots) {
            when {
                Files.notExists(root) -> continue
                root.isDirectory() -> Files.walk(root).use { paths ->
                    paths.filter(Files::isRegularFile).filter(::isSchema).forEach { files.add(it) }
                }
                isSchema(root) -> files.add(root)
            }
        }
        return orderedSchemas(files.toList())
    }

    // Normalizing a path in a sort comparator repeated the filesystem-independent work
    // for every comparison. Keep the original paths for diagnostics and stable ties.
    private fun orderedSchemas(files: List<Path>): List<Path> {
        if (files.size < 2) return files
        val keyed = files.map { it.toAbsolutePath().normalize().toString() to it }
        if ((1 until keyed.size).all { keyed[it - 1].first <= keyed[it].first }) return files
        return keyed.sortedBy { it.first }.map { it.second }
    }

    fun load(schemaFiles: List<Path>): List<LoadedSchema> {
        if (schemaFiles.isEmpty()) {
            throw SchemaBuildException("No Maryk schemas found; configure at least one .yaml, .yml, or .json schema")
        }

        val context = DefinitionsConversionContext()
        val loaded = orderedSchemas(schemaFiles).map { path ->
            val model = try {
                val text = path.readText()
                val reader = if (path.extension.lowercase() == "json") {
                    JsonReader(text)
                } else {
                    val document = splitMarykYamlDocuments(text).singleOrNull()
                        ?: throw IllegalArgumentException("Expected one YAML schema document")
                    MarykYamlModelReader(marykYamlDocumentBody(document))
                }
                val values = RootDataModel.Model.Serializer.readJson(reader, context)
                require(reader.nextToken() is JsonToken.EndDocument) { "Unexpected content after schema" }
                values.toDataObject()
            } catch (throwable: Throwable) {
                throw SchemaBuildException("Could not parse Maryk schema ${path.toAbsolutePath()}: ${throwable.message}", throwable)
            }
            context.dataModels[model.Meta.name] = DataModelReference(model)
            LoadedSchema(path, model)
        }

        val names = mutableSetOf<String>()
        loaded.asSequence().map { it.model.Meta.name }.filterNot { names.add(it) }.minOrNull()
            ?.let { name ->
                val duplicates = loaded.filter { it.model.Meta.name == name }
                throw SchemaBuildException(
                    "Duplicate model name $name in ${duplicates.joinToString { it.path.toAbsolutePath().toString() }}",
                )
            }
        return loaded
    }

    fun generate(
        schemaFiles: List<Path>,
        packageName: String,
        outputDirectory: Path,
        projectDirectory: Path? = null,
        sourceDirectories: List<Path> = emptyList(),
    ): GenerationResult {
        val absoluteOutputDirectory = resolveOutputDirectory(outputDirectory)
        verifyOutputDirectoryLocation(absoluteOutputDirectory, projectDirectory, sourceDirectories)
        val parentDirectory = absoluteOutputDirectory.parent
            ?: throw SchemaBuildException("Maryk generator output directory must have a parent")
        Files.createDirectories(parentDirectory)
        recoverManagedOutputDirectory(absoluteOutputDirectory)

        validatePackageName(packageName)
        val loaded = load(schemaFiles)
        val generatedFileNames = loaded.map { schema ->
            schema to generatedFileName(schema.model.Meta.name)
        }
        generatedFileNames
            .groupBy { (_, fileName) -> caseInsensitiveNormalizedFileName(fileName) }
            .values
            .firstOrNull { it.size > 1 }
            ?.let { collisions ->
                throw SchemaBuildException(
                    "Generated Kotlin filenames collide on case-insensitive file systems: " +
                        collisions.joinToString { (_, fileName) -> fileName },
                )
            }
        val generationContext = GenerationContext()
        val generated = generatedFileNames.associate { (schema, fileName) ->
            var source = ""
            try {
                schema.model.generateKotlin(packageName, generationContext) { source = it }
            } catch (exception: IllegalArgumentException) {
                throw SchemaBuildException(
                    "Could not generate Kotlin for model ${schema.model.Meta.name}: ${exception.message}",
                    exception,
                )
            }
            fileName to source
        }.toSortedMap()

        verifyManagedOutputDirectory(absoluteOutputDirectory)
        val stagingDirectory = Files.createTempDirectory(parentDirectory, ".maryk-generator-")
        try {
            generated.forEach { (name, source) ->
                stagingDirectory.resolve(name).writeText(source)
            }
            stagingDirectory.resolve(managedOutputMarker).writeText(managedOutputMarkerContents)
            replaceManagedDirectory(stagingDirectory, absoluteOutputDirectory)
        } finally {
            clearManagedDirectory(stagingDirectory)
            Files.deleteIfExists(stagingDirectory)
        }
        return GenerationResult(generated.keys.map(outputDirectory::resolve))
    }

    fun checkCompatibility(
        currentSchemaFiles: List<Path>,
        baselineSchemaFiles: List<Path>,
        allowRemovedModels: Boolean = false,
    ): CompatibilityReport {
        val current = load(currentSchemaFiles).associateBy { it.model.Meta.name }
        val baseline = if (baselineSchemaFiles.isEmpty()) {
            emptyMap()
        } else {
            load(baselineSchemaFiles).associateBy { it.model.Meta.name }
        }
        val reasons = mutableListOf<String>()

        baseline.toSortedMap().forEach { (name, stored) ->
            val candidate = current[name]
            if (candidate == null) {
                if (!allowRemovedModels) {
                    reasons += "$name: baseline model is missing from current schemas"
                }
                return@forEach
            }
            val status = candidate.model.isMigrationNeeded(stored.model)
            if (status is MigrationStatus.NeedsMigration) {
                status.migrationReasons.sorted().forEach { reason ->
                    reasons += "$name: $reason"
                }
            }
        }
        return CompatibilityReport(reasons)
    }

    private fun isSchema(path: Path): Boolean =
        path.extension.lowercase() in supportedExtensions

    private fun validatePackageName(packageName: String) {
        val segments = packageName.split('.')
        val valid = packageName.isNotBlank() && segments.all { segment ->
            segment.isNotEmpty() && runCatching { segment.kotlinIdentifier() == segment }.getOrDefault(false)
        }
        if (!valid) {
            throw SchemaBuildException(
                "Maryk generator packageName must contain only unescaped Kotlin identifier segments: $packageName",
            )
        }
    }

    private fun generatedFileName(modelName: String): String {
        val fileName = "$modelName.kt"
        if (
            modelName.endsWith('.') ||
            modelName.endsWith(' ') ||
            modelName.substringBefore('.').trimEnd('.', ' ').uppercase() in windowsReservedFileBaseNames ||
            fileName.any {
                it == '/' || it == '\\' || it == ':' || it == '<' || it == '>' || it == '"' ||
                    it == '|' || it == '?' || it == '*' || it.code in 0..31 || it.code in 127..159
            }
        ) {
            throw SchemaBuildException("Invalid generated Kotlin filename for model $modelName")
        }
        return fileName
    }

    private fun caseInsensitiveNormalizedFileName(fileName: String): String =
        Normalizer.normalize(
            Normalizer.normalize(fileName, Normalizer.Form.NFD).uppercase(Locale.ROOT),
            Normalizer.Form.NFD,
        )

    private fun clearManagedDirectory(directory: Path) {
        if (Files.notExists(directory)) return
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { path ->
                if (path != directory) Files.deleteIfExists(path)
            }
        }
    }

    private fun verifyManagedOutputDirectory(outputDirectory: Path) {
        if (Files.notExists(outputDirectory)) return
        if (!Files.isDirectory(outputDirectory)) {
            throw SchemaBuildException("Maryk generator output path must be a directory: $outputDirectory")
        }
        if (Files.list(outputDirectory).use { it.findAny().isEmpty }) return

        val marker = outputDirectory.resolve(managedOutputMarker)
        if (Files.notExists(marker) || marker.readText() != managedOutputMarkerContents) {
            throw SchemaBuildException(
                "Refusing to replace non-managed Maryk generator output directory: $outputDirectory. " +
                    "Choose an empty directory or remove it once before generation.",
            )
        }
    }

    private fun recoverManagedOutputDirectory(outputDirectory: Path) {
        val backupDirectory = managedBackupDirectory(outputDirectory)
        if (Files.notExists(backupDirectory)) return

        verifyManagedBackupDirectory(backupDirectory)
        if (Files.notExists(outputDirectory)) {
            Files.move(backupDirectory, outputDirectory, ATOMIC_MOVE)
            return
        }

        verifyManagedBackupDirectory(outputDirectory)
        clearManagedDirectory(backupDirectory)
        Files.deleteIfExists(backupDirectory)
    }

    private fun verifyManagedBackupDirectory(directory: Path) {
        val marker = directory.resolve(managedOutputMarker)
        if (
            Files.isSymbolicLink(directory) ||
            !Files.isDirectory(directory) ||
            Files.notExists(marker) ||
            marker.readText() != managedOutputMarkerContents
        ) {
            throw SchemaBuildException("Refusing to recover non-managed Maryk generator backup directory: $directory")
        }
    }

    private fun verifyOutputDirectoryLocation(
        outputDirectory: Path,
        projectDirectory: Path?,
        sourceDirectories: List<Path>,
    ) {
        if (projectDirectory?.toRealPath() == outputDirectory) {
            throw SchemaBuildException("Maryk generator output directory must not be the project root: $outputDirectory")
        }
        sourceDirectories
            .map(::resolvePathThroughExistingParent)
            .firstOrNull { outputDirectory.startsWith(it) }
            ?.let { sourceDirectory ->
                throw SchemaBuildException(
                    "Maryk generator output directory must not be inside a source directory: $sourceDirectory",
                )
            }
    }

    private fun resolveOutputDirectory(outputDirectory: Path): Path {
        val absoluteOutputDirectory = outputDirectory.toAbsolutePath().normalize()
        if (Files.isSymbolicLink(absoluteOutputDirectory)) {
            throw SchemaBuildException("Maryk generator output directory must not be a symbolic link: $absoluteOutputDirectory")
        }
        return resolvePathThroughExistingParent(absoluteOutputDirectory)
    }

    private fun resolvePathThroughExistingParent(path: Path): Path {
        val absolutePath = path.toAbsolutePath().normalize()
        var existingParent = absolutePath
        while (Files.notExists(existingParent)) {
            existingParent = existingParent.parent
                ?: throw SchemaBuildException("Maryk generator output directory must have a parent")
        }
        return existingParent.toRealPath().resolve(existingParent.relativize(absolutePath))
    }

    internal fun replaceManagedDirectory(
        stagingDirectory: Path,
        outputDirectory: Path,
        move: (Path, Path) -> Unit = { source, target -> Files.move(source, target, ATOMIC_MOVE) },
    ) {
        if (Files.notExists(outputDirectory)) {
            move(stagingDirectory, outputDirectory)
            return
        }

        val backupDirectory = managedBackupDirectory(outputDirectory)
        check(Files.notExists(backupDirectory)) {
            "Maryk generator backup directory already exists: $backupDirectory"
        }
        if (Files.list(outputDirectory).use { it.findAny().isEmpty }) {
            outputDirectory.resolve(managedOutputMarker).writeText(managedOutputMarkerContents)
        }
        move(outputDirectory, backupDirectory)
        try {
            move(stagingDirectory, outputDirectory)
        } catch (throwable: Throwable) {
            if (Files.notExists(outputDirectory)) {
                try {
                    move(backupDirectory, outputDirectory)
                } catch (rollbackFailure: Throwable) {
                    // The next invocation can recover the only complete copy from this backup.
                    throwable.addSuppressed(rollbackFailure)
                }
            }
            throw throwable
        }
        clearManagedDirectory(backupDirectory)
        Files.deleteIfExists(backupDirectory)
    }

    private fun managedBackupDirectory(outputDirectory: Path): Path =
        outputDirectory.resolveSibling(".${outputDirectory.fileName}-maryk-generator-backup")
}
