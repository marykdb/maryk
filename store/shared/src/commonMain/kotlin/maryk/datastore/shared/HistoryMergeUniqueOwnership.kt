package maryk.datastore.shared

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.scan
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsResponse

/** Storage engines that retain a hard-deleted lifetime expose its bounds for merge preflight. */
interface RetainedDeletedHistorySource {
    /** Returns up to [RETAINED_DELETED_LIFETIME_PAGE_SIZE] entries in stable order on an isolated target. */
    suspend fun retainedDeletedLifetimes(model: IsRootDataModel, offset: Int): List<RetainedDeletedLifetime>
}

const val RETAINED_DELETED_LIFETIME_PAGE_SIZE = 256

data class RetainedDeletedLifetime(
    val key: Key<IsRootDataModel>,
    val createdAt: ULong,
    val deletedAt: ULong,
)

class RetainedDeletedHistoryRequest(override val dataModel: IsRootDataModel, val offset: Int) :
    IsStoreRequest<IsRootDataModel, RetainedDeletedHistoryResponse>

class RetainedDeletedHistoryResponse(val lifetimes: List<RetainedDeletedLifetime>) : IsResponse

class VerifyRestoreTargetEmptyRequest(override val dataModel: IsRootDataModel) :
    IsStoreRequest<IsRootDataModel, VerifyRestoreTargetEmptyResponse>

object VerifyRestoreTargetEmptyResponse : IsResponse

/** Checks historical ownership on an isolated merge target before applying any archive group. */
internal class HistoryMergeUniqueOwnership {
    private data class Claim(val qualifier: Bytes, val encodedValue: Bytes)

    private data class Interval(val start: ULong, val end: ULong?) {
        fun contains(version: ULong) = start <= version && (end == null || version < end)
    }

    private class ModelHistory {
        val imported = mutableMapOf<Claim, MutableList<Interval>>()
        val cutovers = mutableMapOf<Key<IsRootDataModel>, ULong>()
    }

    private val affected = mutableMapOf<IsRootDataModel, ModelHistory>()

    fun include(
        model: IsRootDataModel,
        record: DataObjectVersionedChange<IsRootDataModel>,
        target: ValuesWithMetaData<IsRootDataModel>?,
    ) {
        val pending = if (target == null) record.changes else record.changes.dropWhile { it.version <= target.lastVersion }
        if (pending.isEmpty()) return
        val history = affected.getOrPut(model) { ModelHistory() }
        history.cutovers[record.key] = pending.first().version
        model.visitClaims(record.key, pending, target) { claim, interval ->
            history.imported.getOrPut(claim) { mutableListOf() } += interval
        }
    }

    suspend fun verify(target: IsDataStore) {
        for ((model, history) in affected) {
            if (history.imported.isEmpty()) continue
            for (intervals in history.imported.values) {
                intervals.sortBy { it.start }
                for (index in 1 until intervals.size) {
                    if (intervals[index - 1].contains(intervals[index].start)) conflict(model, intervals[index].start)
                }
            }
            val identitiesOnly = model.graph { emptyList() }
            val uniqueRoots = model.uniqueOwnershipProjection()
            verifyArchivedOwnership(target, model, history, uniqueRoots)
            var cursor: ScanCursor? = null
            do {
                currentCoroutineContext().ensureActive()
                val page = target.execute(model.scan(
                    select = identitiesOnly, filterSoftDeleted = false, limit = 100u, allowTableScan = true, cursor = cursor,
                ))
                for (record in page.values) {
                    val cutover = history.cutovers[record.key]
                    if (cutover != null && cutover <= record.firstVersion) continue
                    val retained = target.readCompleteRecordHistory(
                        model, record.key, toVersion = cutover?.minus(1uL), maxHistoryVersions = UInt.MAX_VALUE, select = uniqueRoots,
                        fromVersion = record.firstVersion,
                    ) ?: throw RequestException("History merge cannot verify retained ownership for " + model.Meta.name + "/" + record.key)
                    if (retained.changes.first().version != record.firstVersion) {
                        throw RequestException("History merge cannot verify the retained lifetime for " + model.Meta.name + "/" + record.key)
                    }
                    model.visitClaims(record.key, retained.changes, end = cutover) { claim, interval ->
                        history.checkOwnership(model, claim, interval, currentOwner = interval.end == cutover)
                    }
                }
                cursor = page.nextCursor
            } while (cursor != null)
        }
    }

    private suspend fun verifyArchivedOwnership(
        target: IsDataStore,
        model: IsRootDataModel,
        history: ModelHistory,
        uniqueRoots: RootPropRefGraph<IsRootDataModel>,
    ) {
        val source = target.retainedDeletedHistorySource ?: return
        var offset = 0
        do {
            currentCoroutineContext().ensureActive()
            val page = source.retainedDeletedLifetimes(model, offset)
            if (page.size > RETAINED_DELETED_LIFETIME_PAGE_SIZE || offset > Int.MAX_VALUE - page.size) {
                throw RequestException("Invalid retained deletion history page for " + model.Meta.name)
            }
            for ((key, createdAt, deletedAt) in page) {
                currentCoroutineContext().ensureActive()
                if (createdAt >= deletedAt) continue
                val retained = target.readCompleteRecordHistory(
                    model, key, toVersion = deletedAt - 1uL, maxHistoryVersions = UInt.MAX_VALUE, select = uniqueRoots,
                    fromVersion = createdAt,
                )
                if (retained == null || retained.changes.firstOrNull()?.version != createdAt) {
                    throw RequestException("History merge cannot verify the deleted lifetime for " + model.Meta.name + "/" + key)
                }
                model.visitClaims(key, retained.changes, end = deletedAt) { claim, interval ->
                    history.checkOwnership(model, claim, interval)
                }
            }
            offset += page.size
        } while (page.size == RETAINED_DELETED_LIFETIME_PAGE_SIZE)
    }

    private fun ModelHistory.checkOwnership(model: IsRootDataModel, claim: Claim, interval: Interval, currentOwner: Boolean = false) {
        val imported = imported[claim]?.lastStartingBefore(interval.end) ?: return
        if (imported.end == null || interval.start < imported.end) {
            conflict(model, maxOf(interval.start, imported.start))
        }
        if (currentOwner) {
            // The target's current claim remains installed until its first incoming group.
            throw RequestException("History restore would temporarily duplicate a current unique owner in " + model.Meta.name)
        }
    }

    /** Since imported intervals are sorted and disjoint, only the last one starting before the target end can overlap it. */
    private fun List<Interval>.lastStartingBefore(end: ULong?): Interval? {
        if (end == null) return lastOrNull()
        var low = 0
        var high = size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (this[middle].start < end) low = middle + 1 else high = middle
        }
        return getOrNull(low - 1)
    }

    /** Derive claims from full record images, including soft deletes and collection replacements. */
    private fun IsRootDataModel.visitClaims(
        key: Key<IsRootDataModel>,
        changes: List<VersionedChanges>,
        initial: ValuesWithMetaData<IsRootDataModel>? = null,
        end: ULong? = null,
        visit: (Claim, Interval) -> Unit,
    ) {
        var values = initial?.values
        var deleted = initial?.isDeleted == true
        val active = mutableMapOf<Claim, ULong>()
        for ((version, revision) in changes) {
            val normalized = normalizeReplicationChanges(revision)
            if (normalized.isEmpty() && active.isNotEmpty()) continue
            val current = if (normalized.isEmpty()) values else {
                val previous = values?.toChanges()?.toList().orEmpty()
                fromReplicationChanges(null, previous + normalized).also { values = it }
            }
            normalized.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.let { deleted = it.isDeleted }
            val claims = if (current == null || deleted) emptySet() else buildSet {
                current.forEachRestoreUniqueClaim(key) { add(Claim(Bytes(it.qualifier), Bytes(it.encodedValue))) }
            }
            val iterator = active.iterator()
            while (iterator.hasNext()) {
                val (claim, start) = iterator.next()
                if (claim in claims) continue
                visit(claim, Interval(start, version))
                iterator.remove()
            }
            for (claim in claims) if (claim !in active) active[claim] = version
        }
        for ((claim, start) in active) visit(claim, Interval(start, end))
    }

    private fun conflict(model: IsRootDataModel, revision: ULong): Nothing =
        throw RequestException("History restore would overlap unique ownership for " + model.Meta.name + " at revision " + revision)
}
