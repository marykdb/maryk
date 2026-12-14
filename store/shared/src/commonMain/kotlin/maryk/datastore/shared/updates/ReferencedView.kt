package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.types.Key
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsChangesRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsGetRequest
import maryk.core.query.requests.IsUpdatesRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.core.values.copyWithOwnedValues
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.referencedFilterModels

/** Each traversed key can change the result even when no queried record is written. */
internal fun IsFlowRequest<*, *>.referencedViewModels(): Set<IsRootDataModel> {
    if (this is IsChangesRequest<*, *> && this !is IsUpdatesRequest<*, *>) return emptySet()
    return referencedFilterModels()
}

/** Use the same window order that the store selected when it opened the subscription. */
internal fun <DM : IsRootDataModel> AbstractDataStore.referencedViewReader(
    listener: UpdateListener<DM, *>,
): suspend () -> ReferencedViewSnapshot<DM> {
    val request = listener.request
    if (request is ScanUpdatesRequest<DM> && (listener.response as? UpdatesResponse<*>)?.dataFetchType is FetchByUpdateHistoryIndex) {
        val query = request.dataModel.scanUpdates(
            select = request.select, where = request.where, limit = request.limit,
            filterSoftDeleted = request.filterSoftDeleted, orderedKeys = emptyList(),
        )
        return {
            val (fresh, boundary) = executeReferencedViewRead(query)
            if (fresh.dataFetchType !is FetchByUpdateHistoryIndex) {
                throw UpdateStreamGapException("Newest-first subscription order changed; reopen the window")
            }
            val rows = fresh.orderedView?.values
                ?: throw UpdateStreamGapException("Newest-first refresh is missing its ordered rows")
            ReferencedViewSnapshot(rows, boundary)
        }
    }
    val openingFetchType = when (val response = listener.response) {
        is ValuesResponse -> response.dataFetchType
        is UpdatesResponse -> response.dataFetchType
        else -> null
    }
    val query = when (request) {
        is IsGetRequest<DM, *> -> request.dataModel.get(
            *request.keys.toTypedArray(), select = request.select, where = request.where, filterSoftDeleted = request.filterSoftDeleted,
        )
        is ScanRequest<DM> -> request
        is ScanUpdatesRequest<DM> -> request.dataModel.scan(
            startKey = request.startKey, select = request.select, where = request.where, order = request.order, limit = request.limit,
            includeStart = request.includeStart, filterSoftDeleted = request.filterSoftDeleted, allowTableScan = true,
        )
        else -> throw UpdateStreamGapException("Referenced subscription has no current value query")
    }
    val refresh = if (query is ScanRequest && query.startKey != null && openingFetchType is FetchByIndexScan) {
        query.withFrozenIndexStart(openingFetchType.openingIndexWindow)
    } else query
    return {
        val (fresh, boundary) = executeReferencedViewRead(refresh)
        ReferencedViewSnapshot(fresh.values, boundary)
    }
}

/** Read only unfiltered owner metadata for departures without a matching update. */
internal fun <DM : IsRootDataModel> referencedOwnerReader(
    model: DM,
    read: suspend (GetRequest<DM>, FlowSnapshotBoundary) -> List<ValuesWithMetaData<DM>>,
): suspend (List<Key<DM>>, FlowSnapshotBoundary) -> List<ValuesWithMetaData<DM>> {
    val metadataOnly = model.graph { emptyList() }
    return { keys, boundary ->
        read(model.get(*keys.toTypedArray(), select = metadataOnly, filterSoftDeleted = false), boundary)
    }
}

internal data class ReferencedViewSnapshot<DM : IsRootDataModel>(
    val rows: List<ValuesWithMetaData<DM>>,
    val boundary: FlowSnapshotBoundary,
)

/**
 * Requery an explicitly dereferenced view on a notification from a participating model.
 * A notification is a reason to read, since it says nothing about which owners refer to its key.
 */
internal class ReferencedView<DM : IsRootDataModel>(
    private val listener: UpdateListener<DM, *>,
    private val read: suspend () -> ReferencedViewSnapshot<DM>,
    private val readOwners: suspend (List<Key<DM>>, FlowSnapshotBoundary) -> List<ValuesWithMetaData<DM>>,
    private val readCheckpoint: suspend (FlowSnapshotBoundary) -> ULong? = { null },
) {
    private var rows = when (val response = listener.response) {
        is ValuesResponse<DM> -> response.values.map {
            it.copy(values = it.values.filterWithSelect(listener.request.select)).owned()
        }
        is UpdatesResponse<DM> -> openingRows(response)
        else -> null
    }
    private var checkpoint = listener.responseVersion

    private fun openingRows(response: UpdatesResponse<DM>): List<ValuesWithMetaData<DM>>? {
        response.orderedView?.let { return it.values.map { row -> row.owned() } }
        val request = listener.request
        if (request !is IsGetRequest<*, *> && (request as? ScanUpdatesRequest<*>)?.orderedKeys == null) return null

        val order = response.updates.firstOrNull() as? OrderedKeysUpdate<DM>
        val snapshots = response.updates.filterIsInstance<AdditionUpdate<DM>>()
        if (order == null || snapshots.size != order.keys.size ||
            snapshots.indices.any { snapshots[it].insertionIndex != it || snapshots[it].key != order.keys[it] }
        ) {
            throw UpdateStreamGapException("Referenced subscription opening did not contain its ordered rows")
        }
        return snapshots.map { row ->
            ValuesWithMetaData(row.key, row.values, row.firstVersion, row.recordVersion ?: row.version, row.isDeleted).owned()
        }
    }

    suspend fun refresh(
        notifications: List<FlowUpdate>,
        queuedUpdates: suspend () -> List<FlowUpdate>,
    ): List<FlowUpdate> = refresh(notifications, queuedUpdates, canRetryUnprovenDeparture = true)

    private suspend fun refresh(
        notifications: List<FlowUpdate>,
        queuedUpdates: suspend () -> List<FlowUpdate>,
        canRetryUnprovenDeparture: Boolean,
    ): List<FlowUpdate> {
        val (current, boundary) = read()
        if (current == rows) return notifications.filterNot { it.isIncludedIn(boundary) }

        val allUpdates = notifications + queuedUpdates()
        val (included, future) = allUpdates.partition { it.isIncludedIn(boundary) }
        val covered = included.map { it.update }
        // Keep the unsigned maximum unboxed even for large windows.
        val coveredVersion = covered.fold(checkpoint) { version, update -> maxOf(version, update.version) }
        val visibleVersion = current.fold(coveredVersion) { version, row -> maxOf(version, row.lastVersion) }
        val nextCheckpoint = maxOf(visibleVersion, readCheckpoint(boundary) ?: 0uL)
        val previous = rows
        if (previous == null) {
            checkpoint = nextCheckpoint
            rows = current
            listener.publish(InitialValuesUpdate(checkpoint, current.map { it.owned() }))
            return future
        }

        // Stream the retained prefix in result order. Only rows that fail to
        // line up can have departed, including when a window slides by one.
        var unmatched: MutableMap<Key<DM>, ValuesWithMetaData<DM>>? = null
        val incoming = current.iterator()
        var next = if (incoming.hasNext()) incoming.next() else null
        var retained = 0
        var reset = false
        for (prior in previous) {
            val unchanged = prior == next
            if (unchanged || next != null && prior.key == next.key && prior.firstVersion == next.firstVersion) {
                if (!unchanged) reset = true
                retained++
                next = if (incoming.hasNext()) incoming.next() else null
            } else {
                if (unmatched == null) unmatched = linkedMapOf()
                if (prior.key !in unmatched) unmatched[prior.key] = prior
            }
        }

        val removals = if (unmatched == null) emptyList() else {
            // A skipped key can still occur after a reorder or insertion.
            // Publish a fresh snapshot for those survivors.
            val replacements = mutableMapOf<Key<DM>, ValuesWithMetaData<DM>>()
            for (row in current) {
                val prior = unmatched[row.key] ?: continue
                if (prior.firstVersion == row.firstVersion) {
                    unmatched.remove(row.key)
                    reset = true
                } else {
                    replacements[row.key] = row
                }
            }
            val canRetry = canRetryUnprovenDeparture && future.isNotEmpty()
            resolveRemovals(unmatched.values, replacements, covered, boundary, nextCheckpoint, canRetry)
                // An owner read can see a later commit than the view. When later
                // notices are available, requery once with that additional evidence.
                ?: return refresh(allUpdates, queuedUpdates, canRetryUnprovenDeparture = false)
        }
        checkpoint = nextCheckpoint
        rows = current
        for (removal in removals.sortedBy { if (it.reason == NotInRange) checkpoint else it.version }) {
            listener.publish(if (removal.reason == NotInRange) removal.copy(version = checkpoint) else removal)
        }
        if (reset) {
            listener.publish(InitialValuesUpdate(checkpoint, current.map { it.owned() }))
        } else {
            for (index in retained until current.size) {
                listener.publish(current[index].owned().toAdditionUpdate(checkpoint, index))
            }
        }
        return future
    }

    private suspend fun resolveRemovals(
        departed: Collection<ValuesWithMetaData<DM>>,
        currentByKey: Map<Key<DM>, ValuesWithMetaData<DM>>,
        notifications: List<Update<*>>,
        boundary: FlowSnapshotBoundary,
        snapshotCheckpoint: ULong,
        canRetry: Boolean,
    ): List<RemovalUpdate<DM>>? {
        if (departed.isEmpty()) return emptyList()
        val ownerModelName = listener.request.dataModel.Meta.name
        val filterSoftDeleted = listener.request.filterSoftDeleted
        val ownerNotifications = notifications.filter { it.dataModel.Meta.name == ownerModelName }.groupBy { it.key }
        val removals = ArrayList<RemovalUpdate<DM>>(departed.size)
        val needsPointRead = departed.filter { prior ->
            prior.removalFrom(ownerNotifications[prior.key].orEmpty(), currentByKey[prior.key]?.firstVersion, filterSoftDeleted)
                ?.let(removals::add) != true
        }
        if (needsPointRead.isEmpty()) return removals

        val primary = readOwners(needsPointRead.map { it.key }, boundary).associateBy { it.key }
        // A pinned row in the same lifetime proves a range departure when
        // the query includes soft-deleted owners, even before its notice arrives.
        val requiresKnownOwnerRevision = filterSoftDeleted || boundary.foundationDbReadVersion == null
        for (prior in needsPointRead) {
            val row = primary[prior.key]
            val latestOwnerUpdate = ownerNotifications[prior.key]?.lastOrNull()
            if (row == null || row.firstVersion != prior.firstVersion ||
                filterSoftDeleted && row.isDeleted ||
                requiresKnownOwnerRevision && row.lastVersion != prior.lastVersion &&
                    row.lastVersion != latestOwnerUpdate?.version
            ) {
                if (canRetry) return null
                throw UpdateStreamGapException("Referenced subscription could not establish why owner ${prior.key} departed")
            }
            removals += RemovalUpdate(prior.key, snapshotCheckpoint, NotInRange)
        }
        return removals
    }

    private fun ValuesWithMetaData<DM>.removalFrom(
        notices: List<Update<*>>,
        observedCreation: ULong?,
        filterSoftDeleted: Boolean,
    ): RemovalUpdate<DM>? {
        // Use the earliest evidence of a new lifetime, even if the snapshot already shows a later one.
        val queuedCreation = notices.filterIsInstance<Update.Addition<*>>()
            .firstOrNull { it.firstVersion > firstVersion }?.firstVersion
        val replacement = listOfNotNull(observedCreation, queuedCreation).minOrNull()
        for (notice in notices) {
            if (notice.version <= lastVersion || replacement != null && notice.version >= replacement) continue
            val reason = notice.deletionReason(filterSoftDeleted) ?: continue
            return RemovalUpdate(key, notice.version, reason)
        }
        return null
    }

    private fun Update<*>.deletionReason(filterSoftDeleted: Boolean) = when (this) {
        is Update.Deletion -> if (isHardDelete) HardDelete else SoftDelete.takeIf { filterSoftDeleted }
        is Update.Change -> SoftDelete.takeIf {
            filterSoftDeleted && (changes.lastOrNull { it is ObjectSoftDeleteChange } as? ObjectSoftDeleteChange)?.isDeleted == true
        }
        is Update.Addition -> null
    }

    private fun ValuesWithMetaData<DM>.owned() = copy(values = values.copyWithOwnedValues())
}
