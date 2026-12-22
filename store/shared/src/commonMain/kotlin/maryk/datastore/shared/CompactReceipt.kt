package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.Check
import maryk.core.query.changes.IncMapChange
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess

// Ordered reads consume a clock tick but have no slot in a committed response.
// All targets in one member share a version. Atomic members also share it.
private fun TransactionRequest.memberVersion(version: ULong, index: Int): ULong =
    if (initialStateChecks) version else version - (requests.lastIndex - index).toULong()

private fun TransactionRequest.supportsCompactReceipt(version: ULong): Boolean {
    if (!commit || !hasMutations || (!initialStateChecks && version < requests.size.toULong())) return false
    for (member in requests) {
        when (member) {
            is GetRequest<*>, is ScanRequest<*> -> if (initialStateChecks) return false
            is AddRequest<*> -> if (member.objects.isEmpty() || member.keysForObjects?.size != member.objects.size) return false
            is ChangeRequest<*> -> if (member.objects.isEmpty() || member.objects.any {
                it.changes.all { change -> change is Check } || it.changes.any { change -> change is IncMapChange }
            }) return false
            is DeleteRequest<*> -> if (member.keys.isEmpty()) return false
            else -> return false
        }
    }
    return true
}

/** Discard statuses only when the entire committed reply is reproducible. */
internal fun TransactionRequest.canCompact(response: TransactionResponse): Boolean {
    val version = response.version ?: return false
    if (response.status != TransactionStatus.Committed || !supportsCompactReceipt(version)) return false
    var cursor = 0
    for ((index, member) in requests.withIndex()) {
        if (member is GetRequest<*> || member is ScanRequest<*>) continue
        val reply = response.responses.getOrNull(cursor++) ?: return false
        if (reply.dataModel !== member.dataModel) return false
        val expected = memberVersion(version, index)
        when {
            member is AddRequest<*> && reply is AddResponse<*> -> {
                val keys = requireNotNull(member.keysForObjects)
                if (reply.statuses.size != keys.size || !keys.indices.all { j ->
                    val status = reply.statuses[j] as? AddSuccess<*>
                    status != null && status.key == keys[j] && status.version == expected && status.changes.isEmpty()
                }) return false
            }
            member is ChangeRequest<*> && reply is ChangeResponse<*> -> {
                if (reply.statuses.size != member.objects.size || !reply.statuses.all {
                    it is ChangeSuccess<*> && it.version == expected && it.changes == null
                }) return false
            }
            member is DeleteRequest<*> && reply is DeleteResponse<*> -> {
                if (reply.statuses.size != member.keys.size || !reply.statuses.all {
                    it is DeleteSuccess<*> && it.version == expected
                }) return false
            }
            else -> return false
        }
    }
    return cursor == response.responses.size
}

/** Called only after comparing the complete request fingerprint. Never read live rows. */
internal fun TransactionRequest.expandCompactReceipt(header: TransactionResponse): TransactionResponse {
    val version = header.version
    if (version == null || header.status != TransactionStatus.Committed || header.responses.isNotEmpty() ||
        !supportsCompactReceipt(version)) throw RequestException("Invalid compact receipt")
    return header.copy(responses = requests.mapIndexedNotNull { index, member ->
        val clock = memberVersion(version, index)
        when (member) {
            is AddRequest<*> -> {
                @Suppress("UNCHECKED_CAST")
                val add = member as AddRequest<IsRootDataModel>
                AddResponse(add.dataModel, requireNotNull(add.keysForObjects).map { AddSuccess(it, clock, emptyList()) })
            }
            is ChangeRequest<*> -> ChangeResponse<IsRootDataModel>(member.dataModel, List(member.objects.size) {
                ChangeSuccess<IsRootDataModel>(clock, null)
            })
            is DeleteRequest<*> -> DeleteResponse<IsRootDataModel>(member.dataModel, List(member.keys.size) {
                DeleteSuccess<IsRootDataModel>(clock)
            })
            else -> null // Only Get and Scan pass the eligibility check.
        }
    })
}
