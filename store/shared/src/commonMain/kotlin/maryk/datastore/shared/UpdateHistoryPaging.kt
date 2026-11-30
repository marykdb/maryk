package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsUpdateHistoryRequest
import maryk.core.query.requests.createFencedHistoryCursor
import maryk.core.query.requests.createHistoryCursor
import maryk.core.query.requests.resolveHistoryCursor
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.lib.extensions.compare.compareTo

/** Shared query binding, ordering and matching-entry lookahead for history processors. */
class UpdateHistoryPaging<DM : IsRootDataModel>(
    private val request: IsUpdateHistoryRequest<DM>,
    val requiresIndexVerification: Boolean,
) {
    constructor(request: IsUpdateHistoryRequest<DM>) : this(request, false)

    val continuation = request.resolveHistoryCursor()
    init {
        if (!requiresIndexVerification && continuation?.verificationId != null) {
            throw RequestException("Resume a verified update history cursor with readVerifiedUpdateHistory")
        }
    }
    val scanLimit = request.limit + 1u
    var toVersion = continuation?.upperVersion ?: request.toVersion
        private set
    private var upperVersion = continuation?.upperVersion

    internal fun pinUpperVersion(version: ULong?) {
        if (version != null) {
            toVersion = version
            upperVersion = version
        }
    }

    /** Called in descending version, ascending key order, before fetching values. */
    fun accepts(version: ULong, key: Key<DM>): Boolean {
        if (toVersion?.let { version > it } == true) return false
        if (upperVersion == null) upperVersion = version
        if (version > upperVersion!! || version < request.fromVersion) return false
        request.historyKey?.let { if (it != key) return false }
        continuation?.let {
            if (version > it.version || (version == it.version && (key.bytes compareTo it.key.bytes) <= 0)) return false
        }
        return true
    }

    fun response(updates: List<IsUpdateResponse<DM>>): UpdatesResponse<DM> = response(updates, null)

    fun response(updates: List<IsUpdateResponse<DM>>, verificationId: Bytes?): UpdatesResponse<DM> =
        buildResponse(updates, verificationId, readFence = null)

    fun fencedResponse(updates: List<IsUpdateResponse<DM>>, readFence: Bytes): UpdatesResponse<DM> =
        buildResponse(updates, verificationId = null, readFence)

    fun readFence(erasureRevision: Bytes?, filterRevision: Bytes?): Bytes =
        readFence(erasureRevision, filterRevision, null)

    fun readFence(erasureRevision: Bytes?, filterRevision: Bytes?, replayRevision: Bytes?): Bytes {
        val erasure = (erasureRevision?.bytes ?: byteArrayOf()) + (replayRevision?.bytes ?: byteArrayOf())
        val filter = filterRevision?.bytes ?: byteArrayOf()
        check(erasure.size <= 32 && filter.size <= 32) { "Invalid update history revision metadata" }
        val current = Bytes(byteArrayOf(erasure.size.toByte(), filter.size.toByte()) + erasure + filter)
        val expected = continuation?.readFence
        if (expected != null && expected != current) {
            throw RequestException("Update history changed since the last page; restart the scan")
        }
        return current
    }

    private fun buildResponse(
        updates: List<IsUpdateResponse<DM>>,
        verificationId: Bytes?,
        readFence: Bytes?,
    ): UpdatesResponse<DM> {
        val kept = updates.take(request.limit.toInt())
        val nextCursor = if (updates.size.toUInt() > request.limit) {
            val last = kept.last()
            val key = historyUpdateKey(last)
            when {
                verificationId != null -> request.createHistoryCursor(upperVersion!!, last.version, key, verificationId)
                readFence != null -> request.createFencedHistoryCursor(upperVersion!!, last.version, key, readFence)
                else -> request.createHistoryCursor(upperVersion!!, last.version, key)
            }
        } else null
        return UpdatesResponse(request.dataModel, kept, FetchByUpdateHistoryIndex(), nextCursor)
    }
}

internal fun <DM : IsRootDataModel> historyUpdateKey(update: IsUpdateResponse<DM>): Key<DM> = when (update) {
    is AdditionUpdate<DM> -> update.key
    is ChangeUpdate<DM> -> update.key
    is RemovalUpdate<DM> -> update.key
    else -> throw RequestException("Unexpected update in history page")
}
