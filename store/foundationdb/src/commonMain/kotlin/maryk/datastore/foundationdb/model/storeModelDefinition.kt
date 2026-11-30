package maryk.datastore.foundationdb.model

import maryk.foundationdb.TransactionContext
import maryk.foundationdb.Transaction
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.StorageFormat
import maryk.datastore.foundationdb.metadata.ensureModelNameMapping
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.shared.encodeStoredModelDefinition
import kotlin.uuid.Uuid

fun storeModelDefinition(
    tc: TransactionContext,
    metadataPrefix: ByteArray,
    modelId: UInt,
    model: ByteArray,
    dataModel: IsRootDataModel
) {
    val definition = encodeModelDefinition(dataModel)
    tc.run { tr ->
        storeModelDefinition(tr, metadataPrefix, modelId, model, dataModel.Meta.name, definition)
    }
}

internal data class EncodedModelDefinition(
    val name: ByteArray,
    val version: ByteArray,
    val model: ByteArray,
    val dependents: ByteArray?,
)

internal fun encodeModelDefinition(dataModel: IsRootDataModel): EncodedModelDefinition {
    val (model, dependents) = encodeStoredModelDefinition(dataModel)
    return EncodedModelDefinition(
        dataModel.Meta.name.encodeToByteArray(),
        dataModel.Meta.version.toByteArray(),
        model,
        dependents,
    )
}

internal fun storeModelDefinition(
    transaction: Transaction,
    metadataPrefix: ByteArray,
    modelId: UInt,
    model: ByteArray,
    modelName: String,
    definition: EncodedModelDefinition,
) {
    ensureModelNameMapping(transaction, metadataPrefix, modelId, modelName)
    transaction.set(packKey(model, modelNameKey), definition.name)
    transaction.set(packKey(model, modelVersionKey), definition.version)
    transaction.set(packKey(model, modelDefinitionKey), definition.model)
    transaction.clear(packKey(model, modelInitializationSchemaKey))
    if (definition.dependents != null) {
        transaction.set(packKey(model, modelDependentsDefinitionKey), definition.dependents)
    } else {
        transaction.clear(packKey(model, modelDependentsDefinitionKey))
    }
    transaction.set(packKey(model, sourceSchemaStorageFormatKey), StorageFormat.CURRENT.toString().encodeToByteArray())
    transaction.set(packKey(model, modelSchemaGenerationKey), Uuid.random().toByteArray())
}
