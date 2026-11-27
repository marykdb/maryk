package maryk.datastore.foundationdb.model

import maryk.foundationdb.TransactionContext
import maryk.core.models.RootDataModel
import maryk.core.models.migration.StorageFormat
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.shared.StoredModelDefinitionBytes

internal val sourceSchemaStorageFormatKey = "maryk.storage/source-schema-format".encodeToByteArray()

fun readStoredModelDefinition(
    tc: TransactionContext,
    modelPrefix: ByteArray,
    conversionContext: DefinitionsConversionContext,
): RootDataModel<*>? = readStoredModelDefinition(tc, modelPrefix, conversionContext, storeFormat = StorageFormat.LEGACY)

internal fun readStoredModelDefinition(
    tc: TransactionContext,
    modelPrefix: ByteArray,
    conversionContext: DefinitionsConversionContext,
    storeFormat: Int,
): RootDataModel<*>? {
    val modelDefKey = packKey(modelPrefix, modelDefinitionKey)
    val dependentsKey = packKey(modelPrefix, modelDependentsDefinitionKey)

    val (definition, schemaStamp) = tc.run { tr ->
        val dependentsFuture = tr.get(dependentsKey)
        val modelFuture = tr.get(modelDefKey)
        val stampFuture = tr.get(packKey(modelPrefix, sourceSchemaStorageFormatKey))
        val modelBytes = modelFuture.awaitResult() ?: return@run null
        StoredModelDefinitionBytes(modelBytes, dependentsFuture.awaitResult()) to stampFuture.awaitResult()
    } ?: return null

    // Publish definitions only after the retryable read has returned successfully.
    return definition.decode(conversionContext, schemaStamp, storeFormat)
}
