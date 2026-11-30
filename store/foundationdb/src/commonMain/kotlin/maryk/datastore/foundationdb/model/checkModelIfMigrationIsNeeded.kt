package maryk.datastore.foundationdb.model

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.MigrationStatus
import maryk.core.models.migration.MigrationStatus.NewModel
import maryk.core.models.migration.MigrationStatus.UpToDate
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.types.Version
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.foundationdb.metadata.toMetadataBytes
import maryk.datastore.foundationdb.metadata.ensureModelNameMapping
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.shared.canUseVersionOnlySchemaCheck
import maryk.datastore.shared.rethrowIfFatal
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
): Pair<MigrationStatus, T> {
    val nameKey = packKey(model, modelNameKey)
    val versionKey = packKey(model, modelVersionKey)
    val modelIdMetadataKey = packKey(metadataPrefix, modelId.toMetadataBytes())

    // Read model identity and any caller-supplied metadata from the same snapshot.
    val (name, version, snapshot) = tc.run { tr ->
        val metadataFuture = tr.get(modelIdMetadataKey)
        val nameFuture = tr.get(nameKey)
        val versionFuture = tr.get(versionKey)
        val generation = preloadedDefinition?.generation
        val generationFuture = if (generation?.size == 16) tr.get(packKey(model, modelSchemaGenerationKey)) else null
        val extra = readExtraMetadata(tr)
        val reused = preloadedDefinition?.takeIf { record ->
            generationFuture?.awaitResult()?.contentEquals(record.generation) == true
        }

        val metadataName = metadataFuture.awaitResult()?.decodeToString()
        val modelStoredName = nameFuture.awaitResult()?.decodeToString()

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
        val readVersion = versionBytes?.let { bytes ->
            var i = 0
            try {
                Version.Serializer.readFromBytes { bytes[i++] }
            } catch (cause: Throwable) {
                cause.rethrowIfFatal()
                throw StorageException("Invalid stored version metadata for model id $modelId: ${cause.message}")
            }
        }

        Triple(resolvedName, readVersion, extra to reused)
    }

    val (extra, reusedDefinition) = snapshot
    if (name != null && name != dataModel.Meta.name) {
        throw StorageException("Model id $modelId is mapped to stored model \"$name\" but configured as \"${dataModel.Meta.name}\"")
    }
    if (name == null || version == null) return NewModel to extra
    val storedDataModel = reusedDefinition?.decode(conversionContext, StorageFormat.CURRENT)
        ?: readStoredModelDefinition(tc, model, conversionContext, storeFormat = StorageFormat.CURRENT)
        ?: throw StorageException("Model is unexpectedly missing in metadata for ${dataModel.Meta.name}")

    if (onlyCheckModelVersion && dataModel.Meta.version == version && dataModel.canUseVersionOnlySchemaCheck(storedDataModel)) {
        return UpToDate to extra
    }

    val reference = conversionContext.dataModels[storedDataModel.Meta.name] ?: DataModelReference(storedDataModel)
    conversionContext.dataModels[dataModel.Meta.name] =
        conversionContext.dataModels[dataModel.Meta.name] ?: reference
    return dataModel.isMigrationNeeded(storedDataModel) to extra
}
