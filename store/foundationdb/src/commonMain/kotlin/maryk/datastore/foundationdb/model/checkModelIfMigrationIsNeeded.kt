package maryk.datastore.foundationdb.model

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.MigrationStatus
import maryk.core.models.migration.MigrationStatus.NewModel
import maryk.core.models.migration.MigrationStatus.UpToDate
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.foundationdb.metadata.toMetadataBytes
import maryk.datastore.foundationdb.metadata.ensureModelNameMapping
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.shared.canUseVersionOnlySchemaCheck
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext

fun checkModelIfMigrationIsNeeded(
    tc: TransactionContext,
    metadataPrefix: ByteArray,
    modelId: UInt,
    model: ByteArray,
    dataModel: IsRootDataModel,
    onlyCheckModelVersion: Boolean,
    conversionContext: DefinitionsConversionContext
): MigrationStatus = checkModelIfMigrationIsNeeded(
    tc, metadataPrefix, modelId, model, dataModel, onlyCheckModelVersion, conversionContext,
) {}.first

internal fun <T> checkModelIfMigrationIsNeeded(
    tc: TransactionContext,
    metadataPrefix: ByteArray,
    modelId: UInt,
    model: ByteArray,
    dataModel: IsRootDataModel,
    onlyCheckModelVersion: Boolean,
    conversionContext: DefinitionsConversionContext,
    preloadedDefinition: StoredModelDefinitionRecord? = null,
    readExtraMetadata: (Transaction) -> T,
): Triple<MigrationStatus, T, StoredModelDefinitionRecord?> {
    val nameKey = packKey(model, modelNameKey)
    val versionKey = packKey(model, modelVersionKey)
    val modelIdMetadataKey = packKey(metadataPrefix, modelId.toMetadataBytes())

    // Read model identity and any caller-supplied metadata from the same snapshot.
    (val name, val version, val extra, val definition, val rebuilding) = tc.run { tr ->
        val metadataFuture = tr.get(modelIdMetadataKey)
        val nameFuture = tr.get(nameKey)
        val versionFuture = tr.get(versionKey)
        val schemaFuture = tr.get(packKey(model, modelSchemaStateKey))
        val generation = preloadedDefinition?.generation
        val generationFuture = if (generation?.size == 16) tr.get(packKey(model, modelSchemaGenerationKey)) else null
        val extra = readExtraMetadata(tr)
        val reused = preloadedDefinition?.takeIf { record ->
            generationFuture?.awaitResult()?.contentEquals(record.generation) == true
        }

        val metadataName = metadataFuture.awaitResult()?.decodeToString(throwOnInvalidSequence = true)
        val modelStoredName = nameFuture.awaitResult()?.decodeToString(throwOnInvalidSequence = true)

        val resolvedName = when {
            metadataName == null && modelStoredName == null -> null
            metadataName == null -> {
                ensureModelNameMapping(tr, metadataPrefix, modelId, modelStoredName!!)
                modelStoredName
            }
            modelStoredName == null -> metadataName
            metadataName != modelStoredName -> throw StorageException(
                "Model id $modelId is mapped to stored model \"$metadataName\" but metadata column contains \"$modelStoredName\""
            )
            else -> metadataName
        }

        val versionBytes = versionFuture.awaitResult()
        val rebuilding = schemaFuture.awaitResult()?.let(::decodeSchemaState) as? FoundationDBSchemaState.Rebuilding
        val definition = reused ?: tr.prepareStoredModelDefinition(model, includeGeneration = true).read()
        if (versionBytes == null && definition != null) {
            throw StorageException("Missing stored version metadata for model id $modelId")
        }
        ModelMigrationSnapshot(
            name = resolvedName,
            version = versionBytes,
            extra = extra,
            definition = definition,
            rebuilding = rebuilding,
        )
    }

    fun requireMatchingTarget() {
        if (rebuilding != null) {
            val target = modelSchemaTarget(dataModel)
            if (!isCompatibleRebuildTarget(rebuilding.target, target)) {
                throw StorageException("Model ${dataModel.Meta.name} is rebuilding for ${rebuilding.target}; cannot open $target")
            }
        }
    }
    if (name != null && name != dataModel.Meta.name) {
        throw StorageException("Model id $modelId is mapped to stored model \"$name\" but configured as \"${dataModel.Meta.name}\"")
    }
    if (name == null && version != null) throw StorageException("Missing model name for ID $modelId")
    if (version == null) {
        requireMatchingTarget()
        return Triple(NewModel, extra, null)
    }
    if (definition == null) throw StorageException("Model is unexpectedly missing in metadata for ${dataModel.Meta.name}")
    val storedDataModel = definition.decode(conversionContext, StorageFormat.CURRENT)

    if (storedDataModel.Meta.name != name ||
        !storedDataModel.Meta.version.toByteArray().contentEquals(version)) {
        throw StorageException("Stored definition disagrees with name or version metadata for model id $modelId")
    }

    if (rebuilding == null && onlyCheckModelVersion && dataModel.Meta.version == storedDataModel.Meta.version && dataModel.canUseVersionOnlySchemaCheck(storedDataModel)) {
        return Triple(UpToDate, extra, definition)
    }

    val reference = conversionContext.dataModels[storedDataModel.Meta.name] ?: DataModelReference(storedDataModel)
    conversionContext.dataModels[dataModel.Meta.name] =
        conversionContext.dataModels[dataModel.Meta.name] ?: reference
    val status = dataModel.isMigrationNeeded(storedDataModel)
    // The published source can still open with its requests fenced. A different
    // migration target must not start work while another target holds the fence.
    if (status != UpToDate && status != MigrationStatus.AlreadyProcessed) requireMatchingTarget()
    return Triple(status, extra, definition)
}

private class ModelMigrationSnapshot<T>(
    val name: String?,
    val version: ByteArray?,
    val extra: T,
    val definition: StoredModelDefinitionRecord?,
    val rebuilding: FoundationDBSchemaState.Rebuilding?,
)
