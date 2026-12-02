package io.maryk.app.data

import maryk.core.definitions.Definitions
import maryk.core.definitions.MarykPrimitive
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsTypedDataModel
import maryk.core.properties.definitions.EnumDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsDefinitionWithDataModel
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsReferenceDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsContext
import maryk.core.query.DefinitionsConversionContext
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.properties.enum.IsIndexedEnumDefinition
import maryk.core.properties.enum.MultiTypeEnumDefinition
import maryk.datastore.shared.runCatchingNonFatal
import maryk.generator.kotlin.GenerationContext
import maryk.generator.kotlin.generateKotlin
import maryk.generator.proto3.generateProto3BundleIfRequired
import maryk.generator.proto3.generateProto3FileHeader
import maryk.generator.proto3.generateProto3Schema
import maryk.file.File
import maryk.file.resolveFilePath
import maryk.file.writeTextViaTemporaryFile
import maryk.json.JsonWriter
import maryk.yaml.YamlWriter

enum class ModelExportFormat(
    val label: String,
    val extension: String,
) {
    JSON("JSON", "json"),
    YAML("YAML", "yaml"),
    PROTO("Proto", "proto"),
    KOTLIN("Kotlin", "kt"),
}

private const val defaultExportPackage = "maryk.exported"
private const val sharedProtoDefinitionsFileStem = "maryk_shared_definitions"

internal inline fun <T> preflightAndPublish(
    values: Iterable<T>,
    render: (T) -> String,
    publish: (T, String) -> Unit,
) {
    val rendered = values.map { value -> value to render(value) }
    rendered.forEach { (value, content) -> publish(value, content) }
}

internal fun exportModelToFolder(
    model: IsRootDataModel,
    format: ModelExportFormat,
    folder: String,
    allModels: Map<String, IsRootDataModel>,
) {
    val content = serializeModel(model, format, allModels)
    val fileName = singleModelExportFileName(model.Meta.name, format)
    val path = resolveFilePath(folder, fileName)
    File.writeTextViaTemporaryFile(path, content)
}

internal fun singleModelExportFileName(modelName: String, format: ModelExportFormat): String =
    "${dataExportModelPart(modelName)}~.${format.extension}"

internal fun modelExportFileNames(
    modelNames: Iterable<String>,
    format: ModelExportFormat,
): Map<String, String> = portableFileNames(modelNames) { modelName ->
    "${sanitizeFilePart(modelName)}.${format.extension}"
}.mapValues { (_, fileName) ->
    val stem = fileName.substringBeforeLast('.')
    // Dotted schema stems can also be row or model-data stems. Only schemas end in '~'.
    if ('.' in stem) "$stem~.${format.extension}" else fileName
}

internal fun serializeModel(
    model: IsRootDataModel,
    format: ModelExportFormat,
    allModels: Map<String, IsRootDataModel>,
    generationContext: GenerationContext? = null,
): String {
    return when (format) {
        ModelExportFormat.JSON -> serializeModelAsJson(model, allModels)
        ModelExportFormat.YAML -> serializeModelAsYaml(model, allModels)
        ModelExportFormat.PROTO -> serializeModelAsProto(model, generationContext)
        ModelExportFormat.KOTLIN -> serializeModelAsKotlin(model, generationContext)
    }
}

internal fun serializeAllModelDefinitions(
    models: Iterable<IsRootDataModel>,
    format: ModelExportFormat,
): List<Pair<String, String>> {
    if (format == ModelExportFormat.PROTO) return serializeProtoModels(models)
    val definitions = exportDefinitions(models)
    return when (format) {
        ModelExportFormat.JSON -> listOf("maryk_models.json" to definitions.asJson())
        ModelExportFormat.YAML -> listOf("maryk_models.yaml" to buildString {
            Definitions.Serializer.writeObjectAsJson(definitions, YamlWriter { append(it) }, DefinitionsConversionContext())
        })
        ModelExportFormat.KOTLIN -> {
            val names = modelExportFileNames(definitions.definitions.map { it.Meta.name }, format)
            val files = mutableMapOf<String, StringBuilder>()
            definitions.generateKotlin(defaultExportPackage, outputName = { names.getValue(it) }) { name ->
                val file = files.getOrPut(name, ::StringBuilder)
                val write: (String) -> Unit = { file.append(it) }
                write
            }
            files.map { (name, text) -> name to text.toString() }
        }
        ModelExportFormat.PROTO -> error("Protobuf uses its own schema generator")
    }
}

private fun Definitions.asJson(): String = buildString {
    val writer = JsonWriter(pretty = true) { append(it) }
    Definitions.Serializer.writeObjectAsJson(this@asJson, writer, DefinitionsConversionContext())
}

private fun exportDefinitions(models: Iterable<IsRootDataModel>): Definitions {
    val seen = mutableMapOf<String, MutableList<MarykPrimitive>>()
    val ordered = mutableListOf<MarykPrimitive>()

    fun visit(definition: MarykPrimitive) {
        val name = definition.Meta.name
        require(name.isNotBlank()) { "A schema definition has no name." }
        val matches = seen.getOrPut(name, ::mutableListOf)
        if (matches.any { it === definition }) return
        val first = matches.firstOrNull()
        require(first == null || Definitions(first).asJson() == Definitions(definition).asJson()) {
            "Conflicting schema definitions named $name."
        }
        matches += definition
        // Register before visiting children so recursive model references can point back to this definition.
        when (definition) {
            is IsTypedDataModel<*> -> definition.forEach { property ->
                property.definition.exportDependencies("$name.${property.name}", ::visit)
            }
            is MultiTypeEnumDefinition<*> -> definition.cases().forEach { case ->
                case.definition?.exportDependencies("$name.${case.name}", ::visit)
            }
        }
        if (first == null) ordered += definition
    }

    models.sortedBy { it.Meta.name }.forEach { model ->
        visit(model as? MarykPrimitive ?: error("Model ${model.Meta.name} has no serializable schema definition."))
    }
    return Definitions(ordered)
}

private fun IsSerializablePropertyDefinition<*, *>.exportDependencies(path: String, visit: (MarykPrimitive) -> Unit) {
    fun resolveModel(model: () -> IsTypedDataModel<*>) {
        val definition = runCatchingNonFatal {
            model() as? MarykPrimitive ?: error("The referenced type has no serializable model definition.")
        }.getOrElse { failure ->
            throw IllegalArgumentException("Could not resolve the model for $path. ${failure.message.orEmpty()}", failure)
        }
        visit(definition)
    }
    when (this) {
        is IsDefinitionWithDataModel<*> -> resolveModel { dataModel }
        is IsReferenceDefinition<*, *> -> resolveModel { dataModel }
        is IsCollectionDefinition<*, *, *, *> -> valueDefinition.exportDependencies(path, visit)
        is IsMapDefinition<*, *, *> -> {
            keyDefinition.exportDependencies(path, visit)
            valueDefinition.exportDependencies(path, visit)
        }
        is MultiTypeDefinition<*, *> -> visit(typeEnum)
        is EnumDefinition<*> -> visit(enum)
    }
}

internal fun serializeProtoModels(
    models: Iterable<IsRootDataModel>,
): List<Pair<String, String>> {
    val modelsList = models.toList()
    modelsList.generateProto3BundleIfRequired(defaultExportPackage)?.let { return listOf("maryk_models.proto" to it) }
    val modelFileNames = modelExportFileNames(modelsList.map { it.Meta.name }, ModelExportFormat.PROTO)
    val sharedEnums = modelsList.sharedProtoEnums()
    val sharedFileName = sharedEnums.takeIf { it.isNotEmpty() }
        ?.let { sharedProtoDefinitionsFileName(modelFileNames.values) }
    val generationContext = GenerationContext(sharedEnums.toMutableList())
    val modelOutputs = modelsList.map { model ->
        modelFileNames.getValue(model.Meta.name) to serializeModelAsProto(
            model,
            generationContext,
            sharedFileName?.removeSuffix(".proto")?.let(::listOf).orEmpty(),
        )
    }
    return if (sharedFileName == null) {
        modelOutputs
    } else {
        listOf(sharedFileName to serializeSharedProtoEnums(sharedEnums)) + modelOutputs
    }
}

private fun serializeModelAsJson(
    model: IsRootDataModel,
    allModels: Map<String, IsRootDataModel>,
): String {
    val rootModel = model as RootDataModel<*>
    val context = buildDefinitionsContext(allModels)
    return buildString {
        val writer = JsonWriter(pretty = true) { append(it) }
        RootDataModel.Model.Serializer.writeObjectAsJson(rootModel, writer, context)
    }
}

private fun serializeModelAsYaml(
    model: IsRootDataModel,
    allModels: Map<String, IsRootDataModel>,
): String {
    val rootModel = model as RootDataModel<*>
    val context = buildDefinitionsContext(allModels)
    return buildString {
        val writer = YamlWriter { append(it) }
        RootDataModel.Model.Serializer.writeObjectAsJson(rootModel, writer, context)
    }
}

private fun serializeModelAsProto(
    model: IsRootDataModel,
    generationContext: GenerationContext?,
    protosToImport: List<String> = emptyList(),
): String {
    if (generationContext == null) {
        listOf(model).generateProto3BundleIfRequired(defaultExportPackage)?.let { return it }
    }
    return buildString {
        generateProto3FileHeader(defaultExportPackage, protosToImport) { append(it) }
        model.generateProto3Schema(generationContext ?: GenerationContext()) { append(it) }
    }
}

private fun List<IsRootDataModel>.sharedProtoEnums(): List<IsIndexedEnumDefinition<*>> {
    val usages = mutableListOf<Pair<IsIndexedEnumDefinition<*>, Int>>()
    for (model in this) {
        val modelEnums = mutableListOf<IsIndexedEnumDefinition<*>>()
        for (property in model) {
            val definition = property.definition as? IsSerializablePropertyDefinition<*, *> ?: continue
            definition.collectProtoEnums(modelEnums)
        }
        for (enum in modelEnums) {
            val previousIndex = usages.indexOfFirst { (other) -> other.name == enum.name && other == enum }
            if (previousIndex < 0) usages += enum to 1
            else usages[previousIndex] = enum to (usages[previousIndex].second + 1)
        }
    }
    val shared = usages.filter { it.second > 1 }.map { it.first }
        .filter { enum ->
            usages.none { (other) -> other.name == enum.name && other != enum }
        }
    // Proto enum cases share their enclosing scope with their enum type. Keep
    // colliding definitions inside each model instead of introducing invalid
    // top-level symbols when unrelated models use the same case names.
    val symbols = shared.associate { enum ->
        enum.name to (listOf(enum.name, "UNKNOWN_${enum.name.uppercase()}") + enum.cases().map { it.name })
    }
    val symbolCounts = (symbols.values.flatten() + map { it.Meta.name }).groupingBy { it }.eachCount()
    return shared.filter { enum -> symbols.getValue(enum.name).all { symbolCounts.getValue(it) == 1 } }
}

private fun IsSerializablePropertyDefinition<*, *>.collectProtoEnums(
    output: MutableList<IsIndexedEnumDefinition<*>>,
) {
    when (this) {
        is EnumDefinition<*> -> {
            if (output.none { it.name == enum.name && it == enum }) output += enum
        }
        is IsCollectionDefinition<*, *, *, *> -> valueDefinition.collectProtoEnums(output)
        is IsMapDefinition<*, *, *> -> {
            keyDefinition.collectProtoEnums(output)
            valueDefinition.collectProtoEnums(output)
        }
        is MultiTypeDefinition<*, *> -> {
            for (type in typeEnum.cases()) {
                type.definition?.collectProtoEnums(output)
            }
        }
    }
}

private fun sharedProtoDefinitionsFileName(modelFileNames: Collection<String>): String {
    var stem = sharedProtoDefinitionsFileStem
    while (modelFileNames.any { it.equals("$stem.proto", ignoreCase = true) }) {
        stem += '_'
    }
    return "$stem.proto"
}

private fun serializeSharedProtoEnums(enums: List<IsIndexedEnumDefinition<*>>): String = buildString {
    generateProto3FileHeader(defaultExportPackage) { append(it) }
    enums.forEachIndexed { index, enum ->
        if (index > 0) append("\n\n")
        enum.generateProto3Schema(::append)
    }
}

private fun serializeModelAsKotlin(
    model: IsRootDataModel,
    generationContext: GenerationContext?,
): String {
    return buildString {
        model.generateKotlin(defaultExportPackage, generationContext ?: GenerationContext()) { append(it) }
    }
}

private fun buildDefinitionsContext(
    allModels: Map<String, IsRootDataModel>,
): DefinitionsConversionContext {
    val map = mutableMapOf<String, IsDataModelReference<*>>()
    allModels.forEach { (name, dataModel) ->
        map[name] = DataModelReference(dataModel)
    }
    return DefinitionsConversionContext(DefinitionsContext(dataModels = map))
}
