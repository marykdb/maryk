package maryk.datastore.foundationdb.model

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.foundationdb.Transaction
import maryk.foundationdb.FdbFuture
import maryk.foundationdb.TransactionContext
import kotlin.random.Random

/** Persisted writer fence for a single model schema transition. */
internal sealed interface FoundationDBSchemaState {
    data class Ready(val epoch: ByteArray) : FoundationDBSchemaState
    data class Rebuilding(
        val previousEpoch: ByteArray?,
        val nextEpoch: ByteArray,
        val transitionId: String,
        val owner: String,
        val target: String,
    ) : FoundationDBSchemaState
}

internal data class FoundationDBSchemaFence(
    val epoch: ByteArray,
    val transitionId: String,
    val owner: String,
    val target: String,
)

/** Stable target identity, including root and dependent serialized definitions rather than just version. */
internal fun modelSchemaTarget(dataModel: IsRootDataModel): String {
    val definition = encodeModelDefinition(dataModel)
    val rootFingerprint = definition.model.schemaFingerprint()
    val dependentsFingerprint = definition.dependents?.schemaFingerprint() ?: "none"
    return "${dataModel.Meta.name}@${dataModel.Meta.version}#$rootFingerprint:$dependentsFingerprint"
}

/** A root-only checkpoint proves the complete target when the model has no dependencies. */
internal fun isCompatibleRebuildTarget(current: String, target: String): Boolean =
    current == target || (target.endsWith(":none") && current == target.removeSuffix(":none"))

internal fun readModelSchemaState(
    transaction: Transaction,
    modelPrefix: ByteArray,
): FoundationDBSchemaState? = transaction.get(packKey(modelPrefix, modelSchemaStateKey))
    .awaitResult()
    ?.let(::decodeSchemaState)

/**
 * Start or take over a rebuild. A matching persisted Rebuilding state is safe
 * to resume after a process crash because the distributed migration lease
 * establishes the single live owner before this call.
 */
internal fun beginModelSchemaRebuild(
    tc: TransactionContext,
    modelPrefix: ByteArray,
    dataModel: IsRootDataModel,
    transactionGuard: ((Transaction) -> Unit)? = null,
): FoundationDBSchemaFence {
    val target = modelSchemaTarget(dataModel)
    val owner = Random.nextLong().toString(16)
    val transitionId = Random.nextLong().toString(16)
    return tc.run { transaction ->
        transactionGuard?.invoke(transaction)
        val current = readModelSchemaState(transaction, modelPrefix)
        val fence = when (current) {
            is FoundationDBSchemaState.Rebuilding -> {
                if (!isCompatibleRebuildTarget(current.target, target)) {
                    throw StorageException(
                        "Model ${dataModel.Meta.name} is rebuilding for ${current.target}; cannot take over $target"
                    )
                }
                FoundationDBSchemaFence(current.nextEpoch, transitionId, owner, target)
            }
            is FoundationDBSchemaState.Ready ->
                FoundationDBSchemaFence(Random.nextBytes(epochSize), transitionId, owner, target)
            null -> FoundationDBSchemaFence(Random.nextBytes(epochSize), transitionId, owner, target)
        }
        transaction.set(
            packKey(modelPrefix, modelSchemaStateKey),
            FoundationDBSchemaState.Rebuilding(
                previousEpoch = (current as? FoundationDBSchemaState.Ready)?.epoch
                    ?: (current as? FoundationDBSchemaState.Rebuilding)?.previousEpoch,
                nextEpoch = fence.epoch,
                transitionId = fence.transitionId,
                owner = fence.owner,
                target = fence.target,
            ).encode(),
        )
        fence
    }
}

/** Read inside each cleanup/rebuild write transaction. */
internal fun Transaction.requireModelSchemaRebuildOwner(
    modelPrefix: ByteArray,
    fence: FoundationDBSchemaFence,
) {
    val actual = readModelSchemaState(this, modelPrefix)
    if (actual !is FoundationDBSchemaState.Rebuilding ||
        !actual.nextEpoch.contentEquals(fence.epoch) ||
        actual.transitionId != fence.transitionId ||
        actual.owner != fence.owner ||
        actual.target != fence.target
    ) {
        throw StorageException("Index rebuild fence was lost for ${fence.target}")
    }
}

/** Read inside every normal writer transaction. */
internal fun Transaction.requireModelSchemaReady(
    modelPrefix: ByteArray,
    expectedEpoch: ByteArray?,
    preparedState: FdbFuture<ByteArray?>? = null,
) {
    val bytes = (preparedState ?: get(packKey(modelPrefix, modelSchemaStateKey))).awaitResult()
    validateModelSchemaReady(bytes, expectedEpoch)
}

internal fun validateModelSchemaReady(bytes: ByteArray?, expectedEpoch: ByteArray?) {
    if (expectedEpoch != null && bytes != null && matchesReadySchemaFence(bytes, expectedEpoch)) return
    val actual = bytes?.let(::decodeSchemaState)
    when (actual) {
        null -> if (expectedEpoch != null) {
            throw StorageException("Model schema epoch was removed while this store was open")
        }
        is FoundationDBSchemaState.Ready -> if (expectedEpoch == null || !actual.epoch.contentEquals(expectedEpoch)) {
            throw StorageException("Model schema changed while this store was open; reopen the datastore")
        }
        is FoundationDBSchemaState.Rebuilding -> throw StorageException(
            "Model schema is rebuilding for ${actual.target}; retry after migration completes"
        )
    }
}

/** Only canonical, exact matches bypass the full parser; every other state retains its validation. */
internal fun matchesReadySchemaFence(bytes: ByteArray, epoch: ByteArray): Boolean {
    if (epoch.size != epochSize || bytes.size != readySchemaPrefix.size + epoch.size * 2 + 1 || bytes.last() != '\n'.code.toByte()) return false
    for (index in readySchemaPrefix.indices) if (bytes[index] != readySchemaPrefix[index]) return false
    for (index in epoch.indices) {
        val value = epoch[index].toInt() and 0xff
        if (bytes[readySchemaPrefix.size + index * 2] != hexDigits[value ushr 4].code.toByte() ||
            bytes[readySchemaPrefix.size + index * 2 + 1] != hexDigits[value and 15].code.toByte()) return false
    }
    return true
}

private const val epochSize = 16
private val readySchemaPrefix = "v=1\nstate=ready\nepoch=".encodeToByteArray()
private const val hexDigits = "0123456789abcdef"

internal fun Transaction.publishModelSchemaReady(
    modelPrefix: ByteArray,
    fence: FoundationDBSchemaFence,
) {
    requireModelSchemaRebuildOwner(modelPrefix, fence)
    set(packKey(modelPrefix, modelSchemaStateKey), FoundationDBSchemaState.Ready(fence.epoch).encode())
}

private fun FoundationDBSchemaState.encode(): ByteArray = buildString {
    append("v=1\n")
    when (this@encode) {
        is FoundationDBSchemaState.Ready -> {
            append("state=ready\n")
            append("epoch=").append(epoch.toHex()).append('\n')
        }
        is FoundationDBSchemaState.Rebuilding -> {
            append("state=rebuilding\n")
            append("previous=").append(previousEpoch?.toHex().orEmpty()).append('\n')
            append("next=").append(nextEpoch.toHex()).append('\n')
            append("transition=").append(transitionId).append('\n')
            append("owner=").append(owner).append('\n')
            append("target=").append(target).append('\n')
        }
    }
}.encodeToByteArray()

internal fun decodeSchemaState(bytes: ByteArray): FoundationDBSchemaState {
    val values = mutableMapOf<String, String>()
    for (line in bytes.decodeToString(throwOnInvalidSequence = true).lineSequence()) {
        if (line.isEmpty()) continue
        val index = line.indexOf('=')
        if (index <= 0 || values.put(line.substring(0, index), line.substring(index + 1)) != null) {
            throw StorageException("Invalid model schema fence field")
        }
    }
    fun required(key: String) = values[key]?.takeIf { it.isNotBlank() }
        ?: throw StorageException("Missing model schema fence field $key")

    if (values["v"] != "1") throw StorageException("Invalid model schema fence")
    return when (values["state"]) {
        "ready" -> {
            if (values.size != 3) throw StorageException("Invalid ready schema fence")
            FoundationDBSchemaState.Ready(required("epoch").fromHex())
        }
        "rebuilding" -> {
            if (values.size != 7 || "previous" !in values) throw StorageException("Invalid rebuilding schema fence")
            FoundationDBSchemaState.Rebuilding(
                previousEpoch = values.getValue("previous").takeIf { it.isNotEmpty() }?.fromHex(),
                nextEpoch = required("next").fromHex(),
                transitionId = required("transition"),
                owner = required("owner"),
                target = required("target"),
            )
        }
        else -> throw StorageException("Invalid model schema fence")
    }
}

private fun ByteArray.toHex() = joinToString(separator = "") { byte ->
    byte.toUByte().toString(16).padStart(2, '0')
}

private fun String.fromHex(): ByteArray {
    if (length != epochSize * 2 || any { it !in hexDigits && it !in 'A'..'F' }) throw StorageException("Invalid model schema fence epoch")
    return ByteArray(length / 2) { index ->
        substring(index * 2, index * 2 + 2).toIntOrNull(16)?.toByte()
            ?: throw StorageException("Invalid model schema fence epoch")
    }
}

private fun ByteArray.schemaFingerprint(): String {
    var hash = 0xcbf29ce484222325uL
    forEach { byte ->
        hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3uL
    }
    return hash.toString(16)
}
