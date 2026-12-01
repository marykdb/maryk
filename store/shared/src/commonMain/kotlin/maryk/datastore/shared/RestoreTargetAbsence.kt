package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.initULong
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsResponse

/** Verifies candidates that a directory lookup found absent before archive replay. */
interface RestoreTargetAbsenceVerifier : IsDataStore {
    val supportsRestoreTargetAbsence: Boolean get() = true

    suspend fun verifyRestoreTargetAbsence(model: IsRootDataModel, keys: List<Key<IsRootDataModel>>) {
        execute(VerifyRestoreTargetAbsenceRequest(model, keys))
    }
}

/** Adds the archive's creation versions to the absence check before replay. */
interface RestoreTargetCreationVerifier : RestoreTargetAbsenceVerifier {
    val supportsRestoreTargetCreation: Boolean get() = true

    suspend fun verifyRestoreTargetCreation(model: IsRootDataModel, creations: Map<Key<IsRootDataModel>, ULong>) {
        val request = VerifyRestoreTargetAbsenceRequest(model, creations.keys.toList(), creations)
        request.creations.values.forEach(::requireSafeUpdateVersion)
        execute(request)
    }
}

fun checkRestoreCreationVersion(key: Key<*>, creation: ULong?, deletion: ULong?) {
    if (creation != null && deletion != null && creation <= deletion) {
        throw StorageException("Archive creation $creation for $key is blocked by target deletion $deletion")
    }
}

private val restoreDeletionPrefix = "maryk.history/restore-deletion/".encodeToByteArray()

/** Latest hard-delete revision still authoritative for accepting a restored lifetime. */
fun retainedRestoreDeletionKey(key: ByteArray): ByteArray = restoreDeletionPrefix + key

/** Packed fixed-width keys, interpreted with the selected server-side model. */
object RestoreTargetKeysTransportCodec {
    const val MAX_KEYS = 250

    fun maxPayloadBytes(model: IsRootDataModel, transportLimit: Int): Int =
        minOf(transportLimit.toLong(), model.Meta.keyByteSize.toLong() * MAX_KEYS).toInt()

    fun encode(model: IsRootDataModel, keys: List<Key<IsRootDataModel>>, transportLimit: Int): ByteArray {
        val width = model.Meta.keyByteSize
        val bytes = width.toLong() * keys.size
        if (width <= 0 || keys.isEmpty() || bytes > maxPayloadBytes(model, transportLimit) || keys.any { it.size != width }) {
            throw RequestException("Invalid restore target key batch")
        }
        return ByteArray(bytes.toInt()).also { payload ->
            keys.forEachIndexed { index, key -> key.bytes.copyInto(payload, index * width) }
        }
    }

    fun decode(model: IsRootDataModel, payload: ByteArray, transportLimit: Int): List<Key<IsRootDataModel>> {
        val width = model.Meta.keyByteSize
        if (width <= 0 || payload.isEmpty() || payload.size > maxPayloadBytes(model, transportLimit) || payload.size % width != 0) {
            throw RequestException("Invalid restore target key batch")
        }
        return List(payload.size / width) { index -> Key(payload.copyOfRange(index * width, (index + 1) * width)) }
    }
}

/** Checks the archived keys omitted by the target's current record lookup. */
class VerifyRestoreTargetAbsenceRequest internal constructor(
    override val dataModel: IsRootDataModel,
    keys: List<Key<IsRootDataModel>>,
    creations: Map<Key<IsRootDataModel>, ULong> = emptyMap(),
) : IsStoreRequest<IsRootDataModel, VerifyRestoreTargetAbsenceResponse> {
    val keys = keys.toList()
    val creations = creations.toMap()
}

object VerifyRestoreTargetAbsenceResponse : IsResponse

/** Fixed-width keys followed by their creation versions, in the same order. */
object RestoreTargetCreationTransportCodec {
    private fun entryWidth(model: IsRootDataModel) = model.Meta.keyByteSize.toLong() + ULong.SIZE_BYTES

    fun maxPayloadBytes(model: IsRootDataModel, limit: Int): Int =
        minOf(limit.toLong(), entryWidth(model) * RestoreTargetKeysTransportCodec.MAX_KEYS).toInt()

    fun encode(model: IsRootDataModel, creations: Map<Key<IsRootDataModel>, ULong>, limit: Int): ByteArray {
        val size = entryWidth(model) * creations.size
        if (creations.isEmpty() || size > maxPayloadBytes(model, limit)) throw RequestException("Invalid restore creation batch")
        val entries = creations.entries.map { (key, version) -> key to version }
        val keys = RestoreTargetKeysTransportCodec.encode(model, entries.map { it.first }, limit)
        return keys.copyOf(size.toInt()).also { result ->
            entries.forEachIndexed { index, (_, version) ->
                requireSafeUpdateVersion(version)
                version.toByteArray().copyInto(result, keys.size + index * ULong.SIZE_BYTES)
            }
        }
    }

    fun decode(model: IsRootDataModel, payload: ByteArray, limit: Int): Map<Key<IsRootDataModel>, ULong> {
        val width = entryWidth(model)
        if (width <= ULong.SIZE_BYTES || payload.isEmpty() || payload.size > maxPayloadBytes(model, limit) ||
            payload.size % width != 0L
        ) throw RequestException("Invalid restore creation batch")
        val keyBytes = payload.size - (payload.size / width).toInt() * ULong.SIZE_BYTES
        val keys = RestoreTargetKeysTransportCodec.decode(model, payload.copyOf(keyBytes), limit)
        var offset = keyBytes
        return keys.associateWith { initULong(reader = { payload[offset++] }).also(::requireSafeUpdateVersion) }.also {
            if (it.size != keys.size) throw RequestException("Duplicate restore creation key")
        }
    }
}
