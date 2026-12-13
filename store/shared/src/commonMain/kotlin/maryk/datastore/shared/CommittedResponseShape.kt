package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.RequestType
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.IsDataModelResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.helpers.isStrictlyIncreasingBy

/** Confirm an ordinary Add reply before treating its per-record statuses as evidence. */
fun AddResponse<*>.requireMatchingAddAcknowledgements(
    model: String,
    count: Int,
    keys: List<Key<*>>?,
) {
    if (dataModel.Meta.name != model || !matchesAddSubmission(count, keys, requireAllSuccessful = false)) {
        throw RequestException("Add acknowledgement does not match the submitted records for $model")
    }
}

private fun AddResponse<*>.matchesAddSubmission(
    count: Int,
    keys: List<Key<*>>?,
    requireAllSuccessful: Boolean,
): Boolean {
    if (statuses.size != count || (keys != null && keys.size != count)) return false
    if (keys == null && !requireAllSuccessful) return true
    return statuses.withIndex().all { (index, status) ->
        if (status is AddSuccess<*>) keys == null || status.key == keys[index]
        else !requireAllSuccessful
    }
}

/** Captures the expected commit acknowledgement without retaining submitted record values. */
class CommittedResponseShape(requests: List<IsStoreRequest<*, *>>) {
    private data class Allocation(val address: Bytes, val count: Int)
    private data class Member(
        val model: String,
        val kind: RequestType,
        val count: Int,
        val addKeys: List<Key<*>>? = null,
        val allocations: Map<Int, List<Allocation>> = emptyMap(),
    )

    private val members = requests.mapNotNull { request ->
        val name = request.dataModel.Meta.name
        when (request) {
            is AddRequest<*> -> Member(name, RequestType.Add, request.objects.size, addKeys = request.keysForObjects?.toList())
            is DeleteRequest<*> -> Member(name, RequestType.Delete, request.keys.size)
            is ChangeRequest<*> -> Member(name, RequestType.Change, request.objects.size, allocations = buildMap {
                request.objects.forEachIndexed { index, record ->
                    val inputs = record.changes.generatedAllocationInputs()
                    if (inputs.isNotEmpty()) put(index, inputs.map {
                        Allocation(Bytes(it.reference.toStorageByteArray()), it.addValues!!.size)
                    })
                }
            })
            else -> null // Commit replies contain only mutations, even when the journal includes reads.
        }
    }

    val needsGeneratedValues: Boolean get() = members.any { it.allocations.isNotEmpty() }

    fun validate(responses: List<IsDataModelResponse<*>>) {
        if (responses.size != members.size) throw RequestException("Committed transaction response has an incorrect member count")
        for ((index, reply) in responses.withIndex()) {
            if (!matches(members[index], reply)) {
                throw RequestException("Committed transaction response does not match the mutation at position $index")
            }
        }
    }

    /** Preview responses also contain reads in journal order, interleaved with mutation results. */
    internal fun validatePreview(request: TransactionRequest, response: TransactionResponse) {
        check(response.responses.size == request.requests.size) { "Transaction preview response count differs from journal size" }
        if (response.revision != null && request.expectedRevision != null && response.revision != request.expectedRevision) {
            throw RequestException("Transaction preview returned a different revision")
        }
        var mutation = 0
        for ((index, operation) in request.requests.withIndex()) {
            val reply = response.responses[index]
            val valid = when (operation) {
                is GetRequest<*> -> reply is ValuesResponse<*> && reply.dataModel.Meta.name == operation.dataModel.Meta.name &&
                    reply.nextCursor == null && reply.values.size <= operation.keys.size && reply.matchesRequestedKeys(operation.keys)
                is ScanRequest<*> -> reply is ValuesResponse<*> && reply.dataModel.Meta.name == operation.dataModel.Meta.name &&
                    reply.values.size.toUInt() <= operation.limit
                else -> matches(members[mutation++], reply)
            }
            if (!valid) throw RequestException("Transaction preview does not match the operation at position $index")
        }
    }

    private fun ValuesResponse<*>.matchesRequestedKeys(keys: List<Key<*>>): Boolean {
        if (values.isEmpty()) return true
        if (values.size == 1) return values.single().key in keys
        // Get permits repeated keys. Every returned occurrence must have been requested.
        val remaining = keys.groupingBy { it }.eachCountTo(mutableMapOf())
        for (row in values) {
            val count = remaining[row.key] ?: return false
            if (count == 1) remaining.remove(row.key) else remaining[row.key] = count - 1
        }
        return true
    }

    private fun matches(member: Member, reply: IsDataModelResponse<*>): Boolean =
        reply.dataModel.Meta.name == member.model && when (reply) {
            is AddResponse<*> -> member.kind == RequestType.Add &&
                reply.matchesAddSubmission(member.count, member.addKeys, requireAllSuccessful = true)
            is DeleteResponse<*> -> member.kind == RequestType.Delete && reply.statuses.size == member.count &&
                reply.statuses.all { it is DeleteSuccess<*> }
            is ChangeResponse<*> -> member.kind == RequestType.Change && reply.statuses.size == member.count &&
                reply.statuses.withIndex().all { (i, status) ->
                    status is ChangeSuccess<*> && status.hasCompleteGeneratedAllocations(member.allocations[i].orEmpty())
                }
            else -> false
        }

    private fun ChangeSuccess<*>.hasCompleteGeneratedAllocations(expected: List<Allocation>): Boolean {
        if (expected.isEmpty()) return changes.orEmpty().none { it is IncMapAddition && it.additions.isNotEmpty() }
        val actual = changes.orEmpty().filterIsInstance<IncMapAddition>().flatMap { it.additions }
        if (actual.size != expected.size) return false
        val latestByAddress = mutableMapOf<Bytes, Comparable<Any>>()
        return actual.withIndex().all { (index, allocation) ->
            val keys = allocation.addedKeys ?: return@all false
            val input = expected[index]
            if (Bytes(allocation.reference.toStorageByteArray()) != input.address || keys.size != input.count ||
                !keys.isStrictlyIncreasingBy { it }
            ) return@all false
            val previous = latestByAddress.put(input.address, keys.last())
            previous == null || keys.first() > previous
        }
    }
}
