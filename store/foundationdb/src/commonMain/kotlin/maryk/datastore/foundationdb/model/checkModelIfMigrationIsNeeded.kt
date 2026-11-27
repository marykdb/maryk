package maryk.datastore.foundationdb.model

import maryk.foundationdb.TransactionContext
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
import maryk.datastore.shared.hasSameStorageDescriptors
import maryk.datastore.shared.rethrowIfFatal

fun checkModelIfMigrationIsNeeded(
    tc: TransactionContext,
    metadataPrefix: ByteArray,
    modelId: UInt,
    model: ByteArray,
    dataModel: IsRootDataModel,
    onlyCheckModelVersion: Boolean,
    conversionContext: DefinitionsConversionContext
): MigrationStatus {
    val nameKey = packKey(model, modelNameKey)
    val versionKey = packKey(model, modelVersionKey)
    val modelIdMetadataKey = packKey(metadataPrefix, modelId.toMetadataBytes())

    // Read name and version within a single transaction
    val (name, version) = tc.run { tr ->
        val metadataFuture = tr.get(modelIdMetadataKey)
        val nameFuture = tr.get(nameKey)
        val versionFuture = tr.get(versionKey)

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

        resolvedName to readVersion
    }

    if (name != null && name != dataModel.Meta.name) {
        throw StorageException("Model id $modelId is mapped to stored model \"$name\" but configured as \"${dataModel.Meta.name}\"")
    }
    if (name == null || version == null) return NewModel


    val storedDataModel = readStoredModelDefinition(tc, model, conversionContext, storeFormat = StorageFormat.CURRENT)
        ?: throw StorageException("Model is unexpectedly missing in metadata for ${dataModel.Meta.name}")

    if (onlyCheckModelVersion && dataModel.Meta.version == version && dataModel.hasSameStorageDescriptors(storedDataModel)) return UpToDate

    val reference = conversionContext.dataModels[storedDataModel.Meta.name] ?: DataModelReference(storedDataModel)
    conversionContext.dataModels[dataModel.Meta.name] =
        conversionContext.dataModels[dataModel.Meta.name] ?: reference
    return dataModel.isMigrationNeeded(storedDataModel)
}
