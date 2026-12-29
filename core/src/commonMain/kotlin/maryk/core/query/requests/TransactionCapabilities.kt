package maryk.core.query.requests

import maryk.core.models.TypedObjectDataModel
import maryk.core.models.getters.embed
import maryk.core.models.getters.number
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.types.numeric.UInt32
import maryk.core.values.ObjectValues

/** Fixed ceilings for serializable, optimistic transactions. */
data class TransactionCapabilities(
    val storage: AtomicCapabilities,
    val maxOperations: UInt = MAX_TRANSACTION_OPERATIONS,
    val maxLifetimeMillis: UInt = 30_000u,
    val maxSavepoints: UInt = 64u,
    val maxReadKeys: UInt = MAX_TRANSACTION_READ_KEYS,
    val maxReadRows: UInt = MAX_TRANSACTION_READ_ROWS,
) {
    init {
        require(maxOperations in 1u..MAX_TRANSACTION_OPERATIONS)
        require(maxLifetimeMillis in 1u..30_000u)
        require(maxSavepoints in 1u..64u)
        require(maxReadKeys in 1u..MAX_TRANSACTION_READ_KEYS)
        require(maxReadRows in 1u..MAX_TRANSACTION_READ_ROWS)
    }
    companion object : TypedObjectDataModel<TransactionCapabilities, Companion, IsPropertyContext, IsPropertyContext>() {
        val storage by embed(1u, { AtomicCapabilities }, TransactionCapabilities::storage)
        val maxOperations by number(2u, UInt32, TransactionCapabilities::maxOperations, default = MAX_TRANSACTION_OPERATIONS)
        val maxLifetimeMillis by number(3u, UInt32, TransactionCapabilities::maxLifetimeMillis, default = 30_000u)
        val maxSavepoints by number(4u, UInt32, TransactionCapabilities::maxSavepoints, default = 64u)
        val maxReadKeys by number(5u, UInt32, TransactionCapabilities::maxReadKeys, default = MAX_TRANSACTION_READ_KEYS)
        val maxReadRows by number(6u, UInt32, TransactionCapabilities::maxReadRows, default = MAX_TRANSACTION_READ_ROWS)
        override fun invoke(values: ObjectValues<TransactionCapabilities, Companion>) =
            values.construct(
                storage, maxOperations, maxLifetimeMillis,
                maxSavepoints, maxReadKeys, maxReadRows,
                ::TransactionCapabilities
            )
    }
}
