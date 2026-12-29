package maryk.core.query.requests

import maryk.core.models.TypedObjectDataModel
import maryk.core.models.getters.number
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.types.numeric.UInt32
import maryk.core.values.ObjectValues

/** Reported ceilings, not a promise that every request below them can commit. */
data class AtomicCapabilities(
    val maxMutations: UInt = MAX_ATOMIC_OPERATIONS,
    val maxGuards: UInt = MAX_ATOMIC_OPERATIONS,
    val maxRequestBytes: UInt = 1_048_576u,
    val maxResponseBytes: UInt = 1_048_576u,
    val maxWorkBytes: UInt? = null,
    val maxStagedNodes: UInt? = null,
    val maxScanRows: UInt? = null,
    val maxTransactionBytes: UInt? = null,
    val commitTimeoutMillis: UInt? = null,
    val maxRetries: UInt? = null,
    val maxStorageKeyBytes: UInt? = null,
    val maxStorageValueBytes: UInt? = null,
) {
    companion object : TypedObjectDataModel<AtomicCapabilities, Companion, IsPropertyContext, IsPropertyContext>() {
        val maxMutations by number(1u, UInt32, AtomicCapabilities::maxMutations, default = MAX_ATOMIC_OPERATIONS)
        val maxGuards by number(2u, UInt32, AtomicCapabilities::maxGuards, default = MAX_ATOMIC_OPERATIONS)
        val maxRequestBytes by number(3u, UInt32, AtomicCapabilities::maxRequestBytes, default = 1_048_576u)
        val maxResponseBytes by number(4u, UInt32, AtomicCapabilities::maxResponseBytes, default = 1_048_576u)
        val maxWorkBytes by number(5u, UInt32, AtomicCapabilities::maxWorkBytes)
        val maxStagedNodes by number(6u, UInt32, AtomicCapabilities::maxStagedNodes)
        val maxScanRows by number(7u, UInt32, AtomicCapabilities::maxScanRows)
        val maxTransactionBytes by number(8u, UInt32, AtomicCapabilities::maxTransactionBytes)
        val commitTimeoutMillis by number(9u, UInt32, AtomicCapabilities::commitTimeoutMillis)
        val maxRetries by number(10u, UInt32, AtomicCapabilities::maxRetries)
        val maxStorageKeyBytes by number(11u, UInt32, AtomicCapabilities::maxStorageKeyBytes)
        val maxStorageValueBytes by number(12u, UInt32, AtomicCapabilities::maxStorageValueBytes)
        override fun invoke(values: ObjectValues<AtomicCapabilities, Companion>) =
            values.construct(
                maxMutations, maxGuards, maxRequestBytes,
                maxResponseBytes, maxWorkBytes, maxStagedNodes,
                maxScanRows, maxTransactionBytes, commitTimeoutMillis,
                maxRetries, maxStorageKeyBytes, maxStorageValueBytes,
                ::AtomicCapabilities
            )
    }
}
