package maryk.datastore.shared.updates

import kotlinx.atomicfu.AtomicRef
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.filters.singleReferenceInFilter
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.updates.Update.Change

private const val MAX_TRACKED_DEPARTED_KEYS = 1_024

/** Listener for updates on a data store */
abstract class UpdateListener<DM: IsRootDataModel, RQ: IsFlowRequest<DM, *>>(
    val request: RQ,
    val response: IsDataResponse<DM>
) {
    protected val sendFlow = Channel<IsUpdateResponse<DM>>(capacity = 64)
    private val closed = CompletableDeferred<Unit>()

    val matchingKeys: AtomicRef<List<Key<DM>>>
    internal val responseVersion: ULong

    internal open fun containsKey(key: Key<DM>): Boolean = key in matchingKeys.value

    internal suspend fun publish(update: IsUpdateResponse<DM>) = sendFlow.send(update)

    private val creationVersions = mutableMapOf<Key<DM>, ULong>()
    // A delayed creation payload cannot establish membership after a departure.
    private var departedKeys: MutableSet<Key<DM>>? = mutableSetOf()

    internal fun needsAdditionSnapshot(key: Key<DM>): Boolean = departedKeys?.contains(key) ?: true

    internal fun rememberDeparture(key: Key<DM>) {
        if (request.where != null) return
        val tracked = departedKeys ?: return
        tracked.add(key)
        if (tracked.size >= MAX_TRACKED_DEPARTED_KEYS) {
            // Read all additions once individual departure markers no longer fit.
            departedKeys = null
        }
    }

    internal fun remembersLaterLifetime(update: Update<DM>): Boolean =
        creationVersions[update.key]?.let { update.version < it } == true

    internal fun hasCreationAtOrAfter(key: Key<DM>, revision: ULong): Boolean =
        creationVersions[key]?.let { revision <= it } == true

    internal fun hasDifferentKnownCreation(key: Key<DM>, firstVersion: ULong): Boolean =
        creationVersions[key]?.let { it != firstVersion } == true

    internal fun cachesSameLifetime(key: Key<DM>, firstVersion: ULong): Boolean =
        creationVersions[key] == firstVersion

    internal fun cachesEarlierLifetime(key: Key<DM>, firstVersion: ULong): Boolean =
        creationVersions[key]?.let { it < firstVersion } == true

    internal fun rememberCreation(key: Key<DM>, firstVersion: ULong) {
        creationVersions[key] = firstVersion
        departedKeys?.remove(key)
    }

    // Later notifications do not prove that every covered delta has arrived.
    // Retain the highest complete snapshot revision while the key is cached.
    private val snapshotVersions = mutableMapOf<Key<DM>, ULong>()
    // Only cached keys can defer a change. A complete rebase or removal clears it.
    private var deferredChanges: MutableSet<Key<DM>>? = null

    internal fun deferChange(key: Key<DM>) {
        val pending = deferredChanges ?: mutableSetOf<Key<DM>>().also { deferredChanges = it }
        pending.add(key)
    }

    internal fun hasDeferredChange(key: Key<DM>): Boolean = deferredChanges?.contains(key) == true

    internal fun includesInSnapshot(update: Update<DM>): Boolean =
        snapshotVersions[update.key]?.let { update.version <= it } == true

    internal fun includeSnapshot(key: Key<DM>, version: ULong) {
        snapshotVersions[key] = maxOf(snapshotVersions[key] ?: 0uL, version)
    }

    init {
        when (response) {
            is UpdatesResponse<DM> -> {
                matchingKeys = atomic((response.updates.firstOrNull() as? OrderedKeysUpdate<DM>)?.keys ?: listOf())
                responseVersion = response.updates.fold(0uL) { version, update -> maxOf(version, update.version) }
                val openingKeys = matchingKeys.value.toHashSet()
                val view = response.orderedView
                if (view != null) {
                    for (row in view.values) {
                        if (row.key in openingKeys) rememberCreation(row.key, row.firstVersion)
                    }
                } else {
                    for (update in response.updates) {
                        when (update) {
                            is AdditionUpdate<DM> -> if (update.key in openingKeys) {
                                rememberCreation(update.key, update.firstVersion)
                            }
                            is InitialValuesUpdate<DM> -> for (row in update.values) {
                                if (row.key in openingKeys) rememberCreation(row.key, row.firstVersion)
                            }
                            else -> Unit
                        }
                    }
                }
            }
            is ValuesResponse<DM> -> {
                val keys = ArrayList<Key<DM>>(response.values.size)
                var version = 0uL
                for (row in response.values) {
                    keys.add(row.key)
                    version = maxOf(version, row.lastVersion)
                    rememberCreation(row.key, row.firstVersion)
                }
                matchingKeys = atomic(keys)
                responseVersion = version
            }
            is ChangesResponse<DM> -> {
                val keys = ArrayList<Key<DM>>(response.changes.size)
                var version = 0uL
                for (row in response.changes) {
                    keys.add(row.key)
                    for (change in row.changes) version = maxOf(version, change.version)
                }
                matchingKeys = atomic(keys)
                responseVersion = version
            }
            else -> throw IllegalArgumentException("Unknown response type $response. Cannot process its values")
        }
    }

    // True if the listener filters on mutable values
    val filterContainsMutableValues: Boolean = request.dataModel.singleReferenceInFilter(request.where) {
        !it.propertyDefinition.required || !it.propertyDefinition.final
    } != null

    /** Process [update] and sent out responses over channel */
    abstract suspend fun process(
        update: Update<DM>,
        dataStore: IsDataStore
    )

    /** Add [values] at [key] and return sort index or null if it should not be added */
    abstract fun addValues(key: Key<DM>, values: Values<DM>): Int?

    /** Add a complete row whose [version] also determines update-history ordering. */
    open fun addValues(key: Key<DM>, values: Values<DM>, version: ULong): Int? = addValues(key, values)

    /** Remove [key] from local index */
    open fun removeKey(key: Key<DM>): Int = removeKey(key, allOccurrences = false)

    internal fun removeKey(key: Key<DM>, allOccurrences: Boolean): Int {
        val keys = matchingKeys.value
        val index = keys.indexOf(key)
        creationVersions.remove(key)
        snapshotVersions.remove(key)
        deferredChanges?.let { pending ->
            pending.remove(key)
            if (pending.isEmpty()) deferredChanges = null
        }
        rememberDeparture(key)

        if (index >= 0) {
            matchingKeys.value = if (allOccurrences) {
                keys.filterNotTo(ArrayList(keys.size - 1)) { it == key }
            } else keys.withoutIndex(index)
        }
        return index
    }

    /**
     * Change order for values if needed and return new or current index.
     * Calls changedHandler with an index at which index the value should be and boolean if order changed or
     * null if it was deleted
     */
    abstract suspend fun changeOrder(
        change: Change<DM>,
        changedHandler: suspend (Int?, Boolean) -> Unit
    )

    /**
     * Resolve order using current values when available. Existing listener implementations
     * retain their original contract; listeners needing these values can override this overload.
     */
    open suspend fun changeOrder(
        change: Change<DM>,
        currentValues: Values<DM>?,
        changedHandler: suspend (Int?, Boolean) -> Unit
    ) = changeOrder(change, changedHandler)

    /** Get flow with update responses */
    fun getFlow() = channelFlow {
        when (response) {
            is UpdatesResponse<DM> -> {
                // Without a client key list, newest-first subscriptions announce the window
                // and then deliver live changes. An explicit list requests reconciliation.
                val announceWindow = response.dataFetchType is FetchByUpdateHistoryIndex &&
                    (request as? ScanUpdatesRequest<*>)?.orderedKeys == null
                for (update in response.updates) {
                    if (!announceWindow || update !is AdditionUpdate<*>) send(update)
                }
            }
            is ValuesResponse<DM> -> send(
                InitialValuesUpdate(
                    version = responseVersion,
                    values = response.values.map { value ->
                        value.copy(values = value.values.filterWithSelect(request.select))
                    }
                )
            )
            is ChangesResponse<DM> -> send(
                InitialChangesUpdate(
                    version = responseVersion,
                    changes = response.changes.filter { it.changes.isNotEmpty() }
                )
            )
            else -> throw IllegalArgumentException("Unknown response type $response. Cannot process its values")
        }

        val updateJob = launch {
            try {
                sendFlow.receiveAsFlow().collect(::send)
            } catch (error: ClosedSendChannelException) {
                // The listener may close the output while a forwarding send resumes.
                // Its completion handler retains any original failure on the output.
                if (!closed.isCompleted) throw error
            }
        }
        val completion = closed.invokeOnCompletion { cause ->
            updateJob.cancel()
            close(cause)
        }
        awaitClose {
            completion.dispose()
            updateJob.cancel()
        }
    }

    fun close(cause: Throwable? = null) {
        sendFlow.close(cause)
        if (cause == null) {
            closed.complete(Unit)
        } else {
            closed.completeExceptionally(cause)
        }
    }
}

internal fun <T> List<T>.withoutIndex(index: Int): List<T> =
    if (index !in indices) this else filterIndexedTo(ArrayList(size - 1)) { position, _ -> position != index }
