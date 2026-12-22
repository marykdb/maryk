package maryk.datastore.foundationdb

import maryk.core.properties.types.Bytes
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Attempt-local reads for homogeneous atomic mutations with distinct targets, recreated on every FDB retry. */
internal class FoundationDBBulkMutationContext(val owner: FoundationDBDataStore) :
    AbstractCoroutineContextElement(Key) {
    val schemaCheckedModels = mutableSetOf<UInt>()
    val initialAdds = mutableMapOf<Pair<UInt, Bytes>, FoundationDBInitialAddState>()
    val initialDeletes = mutableMapOf<Pair<UInt, Bytes>, FoundationDBInitialDeleteState>()

    companion object Key : CoroutineContext.Key<FoundationDBBulkMutationContext>
}

internal data class FoundationDBInitialAddState(
    val existing: ByteArray?,
    val tombstoneVersion: ULong?,
    val hasPrimaryRows: Boolean,
)

internal data class FoundationDBInitialDeleteState(
    val tombstoneVersion: ULong?,
    val creationVersion: ULong?,
    val latest: ByteArray?,
    val acknowledged: ULong,
)
