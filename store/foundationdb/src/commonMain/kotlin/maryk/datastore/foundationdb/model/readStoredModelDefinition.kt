package maryk.datastore.foundationdb.model

import maryk.core.models.RootDataModel
import maryk.core.exceptions.StorageException
import maryk.core.models.migration.StorageFormat
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.shared.StoredModelDefinitionBytes
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext

internal val modelSchemaGenerationKey = "maryk.storage/schema-generation".encodeToByteArray()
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
): RootDataModel<*>? = tc.run { tr ->
    tr.prepareStoredModelDefinition(modelPrefix).read()
}?.decode(conversionContext, storeFormat)

/** Read schema bytes together without mutating the conversion context inside a retryable transaction. */
internal fun readStoredModelDefinitionBatch(
    tc: TransactionContext,
    modelPrefixes: Map<UInt, ByteArray>,
): Map<UInt, StoredModelDefinitionRecord?> = tc.run { tr ->
    val pending = modelPrefixes.mapValues { (_, prefix) -> tr.prepareStoredModelDefinition(prefix, includeGeneration = true) }
    pending.mapValues { (_, definition) -> definition.read() }
}

internal data class StoredModelDefinitionRecord(
    val definition: StoredModelDefinitionBytes,
    val schemaStamp: ByteArray?,
    val generation: ByteArray?,
) {
    fun decode(conversionContext: DefinitionsConversionContext, storeFormat: Int): RootDataModel<*> =
        definition.decode(conversionContext, schemaStamp, storeFormat)
}

internal fun Transaction.prepareStoredModelDefinition(prefix: ByteArray, includeGeneration: Boolean = false) = PendingStoredModelDefinition(
    model = get(packKey(prefix, modelDefinitionKey)),
    dependents = get(packKey(prefix, modelDependentsDefinitionKey)),
    stamp = get(packKey(prefix, sourceSchemaStorageFormatKey)),
    generation = if (includeGeneration) get(packKey(prefix, modelSchemaGenerationKey)) else null,
)

internal class PendingStoredModelDefinition(
    val model: FdbFuture<ByteArray?>,
    val dependents: FdbFuture<ByteArray?>,
    val stamp: FdbFuture<ByteArray?>,
    val generation: FdbFuture<ByteArray?>?,
) {
    fun read(): StoredModelDefinitionRecord? {
        val modelBytes = model.awaitResult() ?: return null
        return StoredModelDefinitionRecord(StoredModelDefinitionBytes(modelBytes, dependents.awaitResult()), stamp.awaitResult(), generation?.awaitResult())
    }

    suspend fun await(): StoredModelDefinitionRecord? {
        val modelBytes = model.await() ?: return null
        return StoredModelDefinitionRecord(
            StoredModelDefinitionBytes(modelBytes, dependents.await()), stamp.await(), generation?.await(),
        )
    }
}

internal fun Transaction.requireUnchangedModelDefinition(prefix: ByteArray, expected: StoredModelDefinitionRecord) {
    val generation = get(packKey(prefix, modelSchemaGenerationKey)).awaitResult()
    val matches = if (expected.generation != null) {
        generation.contentEquals(expected.generation)
    } else {
        val actual = prepareStoredModelDefinition(prefix).read()
        generation == null && actual != null &&
            actual.definition.model.contentEquals(expected.definition.model) &&
            actual.definition.dependents.contentEquals(expected.definition.dependents) &&
            actual.schemaStamp.contentEquals(expected.schemaStamp)
    }
    if (!matches) throw StorageException("Model schema changed while preparing a transition; reopen the datastore")
}
