package maryk.datastore.shared.updates

import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.yield
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.exceptions.StorageException
import maryk.core.query.ValuesWithMetaData
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.requests.IsChangesRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsScanRequest
import maryk.core.query.requests.IsUpdatesRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.resolveCursor
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.core.values.Values
import maryk.core.values.copyWithOwnedValues
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.resolveLiveMapChanges
import maryk.datastore.shared.updates.Update.Addition
import maryk.datastore.shared.updates.Update.Change
import maryk.datastore.shared.updates.Update.Deletion

private val IsFlowRequest<*, *>.maintainsValueCache: Boolean
    get() = this is IsUpdatesRequest<*, *> || this !is IsChangesRequest<*, *>

/** processes a single update */
internal suspend fun <DM : IsRootDataModel, RQ: IsFlowRequest<DM, *>> Update<DM>.process(
    updateListener: UpdateListener<DM, RQ>,
    dataStore: IsDataStore,
    sharedFlow: SendChannel<IsUpdateResponse<DM>>
) {
    if (updateListener.remembersLaterLifetime(this) || updateListener.includesInSnapshot(this)) return
    val request = updateListener.request
    // Value views follow the storage snapshot. Chronological change streams keep their live revision cutoff.
    if (request is IsUpdatesRequest<*, *> || request !is IsChangesRequest<*, *> || request.fromVersion <= version) {
        when (this) {
            is Addition<DM> -> {
                val isCached = updateListener.containsKey(key)
                if (request.maintainsValueCache && isCached) {
                    if (updateListener.cachesEarlierLifetime(key, firstVersion)) {
                        throw UpdateStreamGapException("A new creation arrived before its cached lifetime was retired")
                    }
                    return
                }
                // Referenced and named predicates use datastore filter semantics.
                // The read can also include newer commits, so publish and cover
                // that complete snapshot instead of replaying its queued deltas.
                val readAdditionSnapshot = request.where != null || updateListener.needsAdditionSnapshot(key)
                val addition = if (readAdditionSnapshot) {
                    updateListener.readCurrentViewCandidate(dataStore, key).match
                } else if (!isDeleted || !request.filterSoftDeleted) {
                    ValuesWithMetaData(key, values, firstVersion, version, isDeleted)
                } else null
                if (isCached) {
                    // The creation can arrive before a previous lifetime's deletion.
                    val creation = addition?.firstVersion ?: firstVersion
                    if (!updateListener.hasCreationAtOrAfter(key, creation)) {
                        handleDeletion(dataStore, this, NotInRange, updateListener, sharedFlow, addition)
                    }
                    return
                }
                if (addition != null) {
                    val insertIndex = updateListener.addValues(key, addition.values, addition.lastVersion)
                    if (insertIndex != null) {
                        updateListener.rememberCreation(key, addition.firstVersion)
                        if (readAdditionSnapshot) updateListener.includeSnapshot(key, addition.lastVersion)
                        sharedFlow.sendAddition(updateListener,
                            AdditionUpdate(
                                key = key,
                                version = addition.lastVersion,
                                firstVersion = addition.firstVersion,
                                insertionIndex = insertIndex,
                                values = addition.values.filterWithSelect(request.select),
                                isDeleted = addition.isDeleted
                            )
                        )

                        // Remove any values after the limit
                        if (updateListener is UpdateListenerForScan<DM, *> && updateListener.matchingKeys.value.size.toUInt() > updateListener.request.limit) {
                            val keyToRemove = updateListener.getLast()
                            updateListener.removeKey(keyToRemove)

                            sharedFlow.send(
                                RemovalUpdate(
                                    key = keyToRemove,
                                    version = addition.lastVersion,
                                    reason = NotInRange
                                )
                            )
                        }
                    }
                }
            }
            is Change<DM> -> {
                val softDeleteChange = changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()
                val shouldDelete = softDeleteChange?.isDeleted == true && request.filterSoftDeleted
                val isUndelete = softDeleteChange?.isDeleted == false

                if (updateListener.containsKey(key)) {
                    if (shouldDelete) {
                        handleDeletion(dataStore, this, SoftDelete, updateListener, sharedFlow)
                    } else {
                        var currentValues: Values<DM>? = null
                        val refreshProjection = request.maintainsValueCache && changes.projectedMapParents(request.select).any()
                        val deferredChange = updateListener.hasDeferredChange(key)
                        if (
                            refreshProjection || deferredChange || updateListener.filterContainsMutableValues ||
                            updateListener is UpdateListenerForGet<DM, *> && request.where != null ||
                            updateListener is UpdateListenerForScan<DM, *> && updateListener.usesIndexScan
                        ) {
                            val candidate = updateListener.readCurrentViewCandidate(dataStore, key)
                            val current = candidate.match
                            if (current == null) {
                                if (request.maintainsValueCache) {
                                    val observed = candidate.observedPrimary
                                        ?: if ((request.where != null || request.filterSoftDeleted) &&
                                            (updateListener as? UpdateListenerForScan<DM, *>)?.filtersPointReadByIndex != true
                                        ) {
                                            dataStore.execute(dataModel.get(
                                                key, filterSoftDeleted = false, select = dataModel.graph { emptyList() },
                                            )).values.singleOrNull()
                                        } else null
                                    // A later notice can share this revision with the edit that just missed.
                                    // Wait for the real deletion notice when this lifetime is already soft-deleted.
                                    val sameRevisionSoftDelete = observed != null && observed.lastVersion == version &&
                                        request.filterSoftDeleted && observed.isDeleted &&
                                        updateListener.cachesSameLifetime(key, observed.firstVersion)
                                    if (observed == null || observed.lastVersion > version || sameRevisionSoftDelete) {
                                        dataStore.requireOvertakingLiveNotice()
                                        updateListener.deferChange(key)
                                        return
                                    }
                                    if (request.where == null || observed.lastVersion != version ||
                                        (request.filterSoftDeleted && observed.isDeleted) ||
                                        updateListener.hasDifferentKnownCreation(key, observed.firstVersion)
                                    ) {
                                        throw UpdateStreamGapException("Cannot establish the source of a filtered departure")
                                    }
                                }
                                handleDeletion(dataStore, this, NotInRange, updateListener, sharedFlow)
                                return
                            }
                            if (request.maintainsValueCache && current.firstVersion > version) {
                                dataStore.requireOvertakingLiveNotice()
                                updateListener.deferChange(key)
                                return
                            }
                            if (request.maintainsValueCache && updateListener.hasDifferentKnownCreation(key, current.firstVersion)) {
                                throw UpdateStreamGapException("Cannot establish the source of a filtered departure")
                            }
                            if (refreshProjection || deferredChange || current.firstVersion > version ||
                                (request.maintainsValueCache && current.lastVersion > version)
                            ) {
                                // Use one complete image for projected structure, ordering, and payload.
                                handleDeletion(dataStore, this, NotInRange, updateListener, sharedFlow, current)
                                return
                            }
                            currentValues = current.values
                        }

                        updateListener.changeOrder(this, currentValues) { newIndex, orderChanged ->
                            if (newIndex == null) {
                                handleDeletion(dataStore, this, NotInRange, updateListener, sharedFlow)
                            } else {
                                createChangeUpdate(
                                    request.select, orderChanged, newIndex,
                                    includeRevisionOnly = request.maintainsValueCache,
                                )?.let { changeUpdate ->
                                    sharedFlow.send(changeUpdate)
                                }
                            }
                        }
                    }
                } else if (
                    !shouldDelete &&
                    (
                        isUndelete ||
                            updateListener.filterContainsMutableValues ||
                            updateListener is UpdateListenerForGet<DM, *> && request.where != null
                    ) &&
                    (
                        updateListener is UpdateListenerForGet<DM, *> ||
                            updateListener is UpdateListenerForScan<DM, *> &&
                            updateListener.request.limit > 0u
                    )
                ) {
                    // Gets and table scans have no index change to establish membership, so re-read mutable matches.
                    yield()
                    val addition = updateListener.readCurrentViewCandidate(dataStore, key).match
                    if (addition != null) {
                        updateListener.addValues(addition.key, addition.values, addition.lastVersion)?.let { insertionIndex ->
                            updateListener.rememberCreation(addition.key, addition.firstVersion)
                            updateListener.includeSnapshot(addition.key, addition.lastVersion)
                            sharedFlow.sendAddition(updateListener,
                                AdditionUpdate(
                                    key = addition.key,
                                    values = addition.values.filterWithSelect(request.select),
                                    insertionIndex = insertionIndex,
                                    version = addition.lastVersion,
                                    firstVersion = addition.firstVersion,
                                    isDeleted = addition.isDeleted
                                )
                            )

                            if (
                                updateListener is UpdateListenerForScan<DM, *> &&
                                updateListener.matchingKeys.value.size.toUInt() > updateListener.request.limit
                            ) {
                                val keyToRemove = updateListener.getLast()
                                updateListener.removeKey(keyToRemove)
                                sharedFlow.send(
                                    RemovalUpdate(
                                        key = keyToRemove,
                                        version = version,
                                        reason = NotInRange
                                    )
                                )
                            }
                        }
                    }
                } else if (
                    !shouldDelete &&
                    updateListener is UpdateListenerForScan<DM, *> &&
                    updateListener.request.limit > 0u &&
                    (updateListener.indexScanRange != null || updateListener.usesUpdateHistoryIndex)
                ) {
                    // Membership and ordering must describe the same snapshot.
                    // An older queued index delta can disagree with a newer read.
                    yield()
                    val addition = updateListener.readCurrentViewCandidate(dataStore, key).match
                    if (addition != null) {
                        updateListener.addValues(addition.key, addition.values, addition.lastVersion)?.let { newIndex ->
                            updateListener.rememberCreation(addition.key, addition.firstVersion)
                            if (updateListener.matchingKeys.value.size.toUInt() > updateListener.request.limit) {
                                val lastKey = updateListener.getLast()
                                updateListener.removeKey(lastKey)
                                sharedFlow.send(RemovalUpdate(key = lastKey, version = version, reason = NotInRange))
                            }
                            updateListener.includeSnapshot(addition.key, addition.lastVersion)
                            sharedFlow.send(
                                AdditionUpdate(
                                    key = addition.key,
                                    values = addition.values.filterWithSelect(request.select),
                                    insertionIndex = newIndex,
                                    version = addition.lastVersion,
                                    firstVersion = addition.firstVersion,
                                    isDeleted = addition.isDeleted,
                                )
                            )
                        }
                    }
                }
            }
            is Deletion<DM> -> {
                if (isHardDelete || request.filterSoftDeleted) {
                    if (updateListener.containsKey(key)) {
                        handleDeletion(
                            dataStore,
                            this,
                            if (isHardDelete) HardDelete else SoftDelete,
                            updateListener,
                            sharedFlow
                        )
                    } else {
                        updateListener.rememberDeparture(key)
                    }
                } else if (
                    updateListener.containsKey(key) ||
                    updateListener is UpdateListenerForScan<DM, *> && updateListener.usesUpdateHistoryIndex
                ) {
                    // A soft delete can advance an uncached row into a newest-first history window.
                    Change(
                        dataModel = dataModel,
                        key = key,
                        version = version,
                        changes = listOf(ObjectSoftDeleteChange(true))
                    ).process(updateListener, dataStore, sharedFlow)
                }
            }
        }
    }
}

private fun IsDataStore.requireOvertakingLiveNotice() {
    if ((this as? AbstractDataStore)?.canAwaitLiveNotice() != true) {
        throw UpdateStreamGapException("Cannot establish the source of a filtered departure")
    }
}

private data class LiveCandidate<DM : IsRootDataModel>(
    val match: ValuesWithMetaData<DM>?,
    val observedPrimary: ValuesWithMetaData<DM>? = match,
)

private suspend fun <DM : IsRootDataModel> UpdateListener<DM, *>.readCurrentViewCandidate(
    store: IsDataStore,
    key: Key<DM>,
): LiveCandidate<DM> {
    val scan = this as? UpdateListenerForScan<DM, *>
    if (scan?.filtersPointReadByIndex == true) {
        // A point Get has no secondary-index context. Test the selected index's
        // filter against the same row used for ordering and publication.
        val row = store.execute(request.dataModel.get(key, filterSoftDeleted = false)).values.singleOrNull()
        val match = row?.takeIf {
            (!request.filterSoftDeleted || !it.isDeleted) && scan.matchesIndexFilter(it.values)
        }
        return LiveCandidate(match, observedPrimary = row)
    }
    return LiveCandidate(store.execute(request.dataModel.get(
        key, where = request.where, filterSoftDeleted = request.filterSoftDeleted,
    )).values.singleOrNull())
}

/** One addition per requested occurrence, including interleaved repeated get keys. */
private suspend fun <DM : IsRootDataModel> SendChannel<IsUpdateResponse<DM>>.sendAddition(
    listener: UpdateListener<DM, *>,
    addition: AdditionUpdate<DM>,
) {
    suspend fun sendAt(index: Int) {
        send(addition.copy(
            insertionIndex = index,
            values = addition.values.copyWithOwnedValues(),
        ))
    }
    if (listener is UpdateListenerForGet<DM, *>) {
        listener.matchingKeys.value.forEachIndexed { index, key ->
            if (key == addition.key) sendAt(index)
        }
    } else sendAt(addition.insertionIndex)
}

private fun <DM : IsRootDataModel> Change<DM>.createChangeUpdate(
    select: RootPropRefGraph<DM>?,
    orderChanged: Boolean,
    newIndex: Int,
    includeRevisionOnly: Boolean = false,
): ChangeUpdate<DM>? {
    val replayableChanges = if (includeRevisionOnly) resolveLiveMapChanges(changes) else changes
    val filteredChanges = replayableChanges.filterWithSelect(select).map { it.copyWithOwnedValues() }
    val hasValueChanges = filteredChanges.any { it !is IndexChange }
    val deliveredChanges = when {
        orderChanged || hasValueChanges -> filteredChanges
        // Materialized views also track the revision of the complete primary record.
        includeRevisionOnly -> emptyList()
        else -> return null
    }
    return ChangeUpdate(key = key, version = version, index = newIndex, changes = deliveredChanges)
}

/** Handles the deletion of Values defined in [change] and if necessary request a new value to put at end */
private suspend fun <DM : IsRootDataModel, RQ: IsFlowRequest<DM, *>> handleDeletion(
    dataStore: IsDataStore,
    change: Update<DM>,
    reason: RemovalReason,
    updateListener: UpdateListener<DM, RQ>,
    sharedFlow: SendChannel<IsUpdateResponse<DM>>,
    replacement: ValuesWithMetaData<DM>? = null,
) {
    val originalIndex = updateListener.removeKey(change.key)

    suspend fun sendRemoval() {
        sharedFlow.send(
            RemovalUpdate(
                key = change.key,
                version = change.version,
                reason = reason
            )
        )
    }

    val refill = (updateListener as? UpdateListenerForScan<DM, *>)?.takeIf { scan ->
        scan.request.limit > 0u &&
            scan.request.limit - 1u == scan.matchingKeys.value.size.toUInt() &&
            (replacement == null || scan.usesIndexScan || scan.usesUpdateHistoryIndex)
    }
    // A replacement keeps its place in primary-key order. In a full window
    // ordered by values or revision, the open slot can belong to another key.
    val addition = if (refill != null) {
        dataStore.requestNextValues(refill, refill.matchingKeys.value)
    } else {
        replacement?.toAdditionUpdate(replacement.lastVersion, 0)
    }
    if (addition == null) {
        sendRemoval()
        return
    }

    val insertionIndex = if (refill != null) {
        refill.addValuesAtEnd(addition.key, addition.values, addition.version)
    } else {
        updateListener.addValues(addition.key, addition.values, addition.version)
    }
    if (insertionIndex == null) {
        sendRemoval()
        return
    }
    updateListener.rememberCreation(addition.key, addition.firstVersion)

    if (replacement == null && change is Change<DM> && addition.key == change.key && addition.version == change.version) {
        // The original delta still describes this exact row revision.
        change.createChangeUpdate(
            updateListener.request.select,
            orderChanged = originalIndex != insertionIndex,
            newIndex = insertionIndex,
            includeRevisionOnly = updateListener.request.maintainsValueCache,
        )?.also { sharedFlow.send(it) }
    } else {
        // Publish a complete snapshot and cover the queued deltas it already includes.
        sendRemoval()
        updateListener.includeSnapshot(addition.key, addition.version)
        sharedFlow.sendAddition(updateListener, addition.copy(
            insertionIndex = insertionIndex,
            values = addition.values.filterWithSelect(updateListener.request.select),
        ))
    }
}

/** Read one missing row for the listener's current window. */
private suspend fun <DM : IsRootDataModel> IsDataStore.requestNextValues(
    listener: UpdateListenerForScan<DM, *>,
    currentKeys: List<Key<DM>>,
): AdditionUpdate<DM>? {
    val request = listener.request
    if (listener.usesIndexScan) return requestNextIndexedValues(listener, currentKeys)
    if (request is ScanUpdatesRequest<DM>) {
        val nextResults = execute(request.dataModel.scanUpdates(
            startKey = request.startKey,
            select = null,
            where = request.where,
            filterSoftDeleted = request.filterSoftDeleted,
            limit = request.limit,
            includeStart = request.includeStart,
            order = request.order,
            fromVersion = request.fromVersion,
            toVersion = request.toVersion,
            maxVersions = request.maxVersions,
            orderedKeys = currentKeys,
        ))
        // Chronological tombstones can displace live keys. Read the candidate
        // and its complete row from the same primary view instead.
        val view = nextResults.orderedView ?: throw StorageException("Live ScanUpdates refill requires an ordered primary view")
        val visibleKeys = currentKeys.toHashSet()
        val row = view.values.firstOrNull { it.key !in visibleKeys } ?: return null
        return row.toAdditionUpdate(row.lastVersion, currentKeys.size)
    }

    val continuation = (request as? ScanRequest<DM>)?.resolveCursor()
    // A commit whose notice is still queued can put a row before the surviving keys.
    val nextResults = execute(
        request.dataModel.scan(
            startKey = continuation?.key?.let { Key(it.bytes) } ?: request.startKey,
            select = null,
            where = request.where,
            order = request.order,
            limit = request.limit,
            includeStart = continuation == null && request.includeStart,
            toVersion = request.toVersion,
            filterSoftDeleted = request.filterSoftDeleted,
            allowTableScan = request.allowTableScan
        )
    )
    val visibleKeys = currentKeys.toHashSet()
    val row = nextResults.values.firstOrNull { it.key !in visibleKeys } ?: return null
    return row.toAdditionUpdate(row.lastVersion, currentKeys.size)
}

/** Select a refill against the listener's frozen index boundary, independently of mutable start records. */
private suspend fun <DM : IsRootDataModel> IsDataStore.requestNextIndexedValues(
    listener: UpdateListenerForScan<DM, *>,
    currentKeys: List<Key<DM>>,
): AdditionUpdate<DM>? {
    val request = listener.request
    fun scanPage(cursor: ScanCursor? = null) = request.dataModel.scan(
        cursor = cursor,
        select = null,
        where = request.where,
        order = request.order,
        limit = 256u,
        toVersion = request.toVersion,
        filterSoftDeleted = request.filterSoftDeleted,
        allowTableScan = request.allowTableScan,
    )
    val fullScan = scanPage()
    // The public projection participates in the cursor fingerprint. Validate it
    // against the original query, then retain its boundary for our full-value reads.
    val originalContinuation = (request as? ScanRequest<DM>)?.resolveCursor()
    var cursor = originalContinuation?.let {
        fullScan.createCursor(Key(it.key.bytes), it.orderKey?.bytes, it.originalWindow)
    }
    val visibleKeys = currentKeys.toHashSet()
    var best: ValuesWithMetaData<DM>? = null
    var bestIndexKey: ByteArray? = null
    while (true) {
        val pageRequest = scanPage(cursor)
        val page = execute(pageRequest)
        for (value in page.values) {
            if (value.key in visibleKeys) continue
            val indexKey = listener.resolveIndexKey(value.values, value.key.bytes) ?: continue
            val previous = bestIndexKey
            if (previous == null || listener.compareIndexKeys(indexKey, previous) < 0) {
                best = value
                bestIndexKey = indexKey
            }
        }
        val nextCursor = page.nextCursor ?: break
        if (nextCursor == cursor) throw StorageException("Index refill scan did not advance its cursor")
        // A record can straddle the original boundary with multiple entries. Its
        // physical canonical entry may precede the entry visible to this listener.
        // Stop only once later physical entries cannot improve the best candidate.
        val physicalKey = scanPage(nextCursor).resolveCursor()?.orderKey?.bytes
        val bestKey = bestIndexKey
        if (physicalKey != null && bestKey != null && listener.compareIndexKeys(physicalKey, bestKey) >= 0) break
        cursor = nextCursor
    }
    return best?.let {
        AdditionUpdate(
            key = it.key,
            version = it.lastVersion,
            firstVersion = it.firstVersion,
            insertionIndex = currentKeys.size,
            values = it.values,
            isDeleted = it.isDeleted,
        )
    }
}

/** Filters a list of changes to only have changes to properties defined in [select] */
private fun List<IsChange>.filterWithSelect(
    select: RootPropRefGraph<out IsRootDataModel>?,
    changeProcessor: ((IsChange) -> Unit)? = null
): List<IsChange> {
    if (select == null) {
        // process all changes
        changeProcessor?.let(this::forEach)
        return this
    }
    return this.mapNotNull { change: IsChange ->
        changeProcessor?.invoke(change)
        change.filterWithSelect(select)
    }
}
