package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.TypedObjectDataModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt64
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.protobuf.WriteCache
import maryk.core.query.RequestContext
import maryk.core.query.requests.MAX_ATOMIC_OPERATIONS
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.responses.UpdateResponse
import maryk.core.values.ObjectValues

/** The version-one restore envelope, shared by transport adapters and request ownership. */
object RestoreVersionTransportCodec {
    fun encode(request: RestoreVersionRequest, context: RequestContext, maxBytes: Int): ByteArray {
        context.rejectUnknownProtoBufFields = true
        val submitted = request.snapshotForSubmission()
        val allocations = submitted.historyAllocations.flatMap { (model, records) ->
            records.flatMap { (key, allocation) ->
                allocation.maxima.map { (reference, maximum) ->
                    HistoryAllocationPayload(model.Meta.name, key, reference, maximum, allocation.creationVersion)
                }
            }
        }
        val value = RestoreVersionPayload(submitted.updates, allocations)
        val cache = WriteCache()
        val length = RestoreVersionPayload.Serializer.calculateObjectProtoBufLength(value, cache, context)
        check(length >= 0) { "Proto payload length is negative: $length" }
        check(length <= maxBytes) { "Proto payload exceeds max size: $length > $maxBytes" }
        val bytes = ByteArray(length)
        var offset = 0
        RestoreVersionPayload.Serializer.writeObjectProtoBuf(value, cache, { byte ->
            check(offset < bytes.size) { "Proto length mismatch: attempted to write past ${bytes.size} bytes." }
            bytes[offset++] = byte
        }, context)
        check(offset == bytes.size) { "Proto length mismatch: wrote $offset of ${bytes.size} bytes." }
        return bytes
    }

    /** Decode once with strict schema checks; the resulting request still owns its containers. */
    fun decode(bytes: ByteArray, context: RequestContext, maxBytes: Int, capabilities: AtomicCapabilities = AtomicCapabilities()): RestoreVersionRequest {
        check(bytes.size <= maxBytes) { "Proto payload exceeds max size: ${bytes.size} > $maxBytes" }
        context.rejectUnknownProtoBufFields = true
        var offset = 0
        val payload = try {
            RestoreVersionPayload.Serializer.readProtoBuf(bytes.size, { bytes[offset++] }, context).toDataObject()
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            throw IllegalStateException("Invalid proto payload or trailing bytes", error)
        }
        check(offset == bytes.size) { "Proto payload has trailing bytes: consumed=$offset total=${bytes.size}" }
        @Suppress("UNCHECKED_CAST")
        val request = RestoreVersionRequest.staged(payload.updates as List<UpdateResponse<IsRootDataModel>>)
        val models = request.targets.keys.associateBy { it.Meta.name }
        val allocations = payload.allocations.groupBy { it.modelName }.mapKeys { (name, _) ->
            models[name] ?: throw RequestException("History allocation references an unknown restore model")
        }.mapValues { (_, entries) ->
            entries.groupBy { Key<IsRootDataModel>(it.key.bytes) }.mapValues { (_, record) ->
                val creation = record.first().creationVersion
                val maxima = mutableMapOf<Bytes, Bytes>()
                for (entry in record) {
                    if (entry.creationVersion != creation) throw RequestException("Conflicting history allocation lifetimes")
                    if (maxima.put(entry.reference, entry.maximum) != null) throw RequestException("Duplicate history allocation")
                }
                HistoryRestoreAllocation(creation, maxima)
            }
        }
        request.setHistoryAllocations(allocations)
        val limits = if (capabilities.maxRequestBytes > MAX_ATOMIC_BYTES.toUInt()) {
            capabilities.copy(maxRequestBytes = MAX_ATOMIC_BYTES.toUInt())
        } else capabilities
        validateRestoreVersion(request, limits)
        return request
    }
}

private data class RestoreVersionPayload(
    val updates: List<UpdateResponse<*>>,
    val allocations: List<HistoryAllocationPayload>,
) {
    companion object : TypedObjectDataModel<RestoreVersionPayload, IsObjectDataModel<RestoreVersionPayload>, RequestContext, RequestContext>() {
        val updates by list(1u, RestoreVersionPayload::updates, maxSize = MAX_ATOMIC_OPERATIONS,
            valueDefinition = EmbeddedObjectDefinition(dataModel = { UpdateResponse }))
        val allocations by list(2u, { value: RestoreVersionPayload -> value.allocations.takeIf { it.isNotEmpty() } },
            required = false, default = emptyList(), valueDefinition = EmbeddedObjectDefinition(dataModel = { HistoryAllocationPayload }))
        override fun invoke(values: ObjectValues<RestoreVersionPayload, IsObjectDataModel<RestoreVersionPayload>>) =
            RestoreVersionPayload(values(updates.index), values<List<HistoryAllocationPayload>?>(allocations.index).orEmpty())
    }
}


private data class HistoryAllocationPayload(
    val modelName: String,
    val key: Bytes,
    val reference: Bytes,
    val maximum: Bytes,
    val creationVersion: ULong,
) {
    companion object : TypedObjectDataModel<HistoryAllocationPayload, IsObjectDataModel<HistoryAllocationPayload>, RequestContext, RequestContext>() {
        val modelName by string(1u, HistoryAllocationPayload::modelName)
        val key by flexBytes(2u, HistoryAllocationPayload::key)
        val reference by flexBytes(3u, HistoryAllocationPayload::reference)
        val maximum by flexBytes(4u, HistoryAllocationPayload::maximum)
        val creationVersion by number(5u, HistoryAllocationPayload::creationVersion, UInt64)

        override fun invoke(values: ObjectValues<HistoryAllocationPayload, IsObjectDataModel<HistoryAllocationPayload>>) =
            HistoryAllocationPayload(values(modelName.index), values(key.index), values(reference.index), values(maximum.index), values(creationVersion.index))
    }
}
