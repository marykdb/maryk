package maryk.datastore.shared.updates

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import maryk.core.models.IsRootDataModel
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.rethrowIfFatal

internal suspend fun IsDataStore.startProcessUpdateFlow(
    updateSendChannel: Flow<IsUpdateAction>,
    updateSendChannelHasStarted: CompletableDeferred<Unit>,
    onActiveRegistrationChanged: (modelIds: Set<UInt>, added: Boolean) -> Unit = { _, _ -> },
    onFailure: suspend (Throwable) -> Unit = {},
) {
    try {
        processUpdateActions(updateSendChannel, updateSendChannelHasStarted, onActiveRegistrationChanged)
    } catch (error: Throwable) {
        // A fatal child failure cancels collection first. Observe the actual failure when
        // the worker scope finishes so the store can fail pending and subsequent requests.
        if (error !is CancellationException || currentCoroutineContext().isActive) onFailure(error)
        throw error
    }
}

private suspend fun IsDataStore.processUpdateActions(
    updateSendChannel: Flow<IsUpdateAction>,
    updateSendChannelHasStarted: CompletableDeferred<Unit>,
    onActiveRegistrationChanged: (modelIds: Set<UInt>, added: Boolean) -> Unit,
) = coroutineScope {
    val updateListeners = mutableMapOf<UInt, MutableList<ListenerRegistration>>()

    fun registrationChanged(registration: ListenerRegistration, added: Boolean) {
        // Pending registrations accept in-flight updates before the opening snapshot is pinned.
        // A backend can start tailing its backlog once the snapshot boundary is installed.
        if (registration is ActiveListenerRegistration) {
            onActiveRegistrationChanged(registration.modelIds, added)
        }
    }

    fun register(registration: ListenerRegistration) {
        for (modelId in registration.modelIds) {
            updateListeners.getOrPut(modelId) { mutableListOf() }.add(registration)
        }
        registrationChanged(registration, added = true)
    }

    fun remove(registration: ListenerRegistration, alreadyRemovedFrom: UInt? = null) {
        var removed = alreadyRemovedFrom != null
        for (modelId in registration.modelIds) {
            if (modelId == alreadyRemovedFrom) continue
            val registrations = updateListeners[modelId] ?: continue
            if (registrations.remove(registration)) removed = true
            if (registrations.isEmpty()) updateListeners.remove(modelId)
        }
        if (removed) registrationChanged(registration, added = false)
    }

    suspend fun removeAll(cause: Throwable? = null) {
        val registrations = updateListeners.values.flatten().toSet()
        updateListeners.clear()
        registrations.forEach { it.cancel(cause) }
        registrations.forEach { registrationChanged(it, added = false) }
        registrations.forEach { it.join() }
    }

    suspend fun dispatchFlowUpdate(flowUpdate: FlowUpdate) {
        val dataModelId = dataModelIdsByString[flowUpdate.update.dataModel.Meta.name]
        val dataModelListeners = dataModelId?.let(updateListeners::get)

        if (dataModelListeners != null) {
            val iterator = dataModelListeners.iterator()
            while (iterator.hasNext()) {
                val registration = iterator.next()
                if (!registration.add(flowUpdate)) {
                    registration.cancel()
                    iterator.remove()
                    remove(registration, alreadyRemovedFrom = dataModelId)
                }
            }
            if (dataModelListeners.isEmpty()) {
                updateListeners -= dataModelId
            }
        }
    }

    // Shared flows do not replay actions sent before this actor subscribes.
    val actions = if (updateSendChannel is SharedFlow) {
        updateSendChannel.onSubscription { updateSendChannelHasStarted.complete(Unit) }
    } else {
        updateSendChannel.onStart { updateSendChannelHasStarted.complete(Unit) }
    }
    try {
        actions.collect { update ->
            when (update) {
                is FlowUpdate -> {
                    dispatchFlowUpdate(update)
                }
                is Update<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    dispatchFlowUpdate(
                        FlowUpdate(update as Update<IsRootDataModel>, Long.MAX_VALUE)
                    )
                }
                is ReferencedViewFence -> update.completion.complete(Unit)
                is AddUpdateListenerAction -> {
                    register(createListenerRegistration(setOf(update.dataModelId), update.listener, this@processUpdateActions))
                    update.completion?.complete(Unit)
                }
                is AddPendingUpdateListenerAction -> {
                    if (update.listener.isCancelled()) {
                        update.completion?.completeExceptionally(
                            update.listener.failureCause()
                                ?: IllegalStateException("Pending update listener was cancelled before registration")
                        )
                    } else {
                        register(PendingListenerRegistration(update.listener.referencedModelIds + update.dataModelId, update.listener))
                        update.completion?.complete(Unit)
                    }
                }
                is SetPendingListenerBoundaryAction -> {
                    val pendingRegistration = updateListeners[update.dataModelId]
                        ?.firstOrNull { it.matches(update.listener) }
                    if (pendingRegistration is PendingListenerRegistration) {
                        pendingRegistration.setSnapshotBoundary(update.boundary)
                    }
                    update.completion?.complete(Unit)
                }
                is ActivatePendingUpdateListenerAction -> {
                    val pending = updateListeners[update.dataModelId]?.firstOrNull { it.matches(update.pendingListener) }
                    if (pending == null) {
                        update.listener.close()
                        update.completion?.completeExceptionally(
                            update.pendingListener.failureCause()
                                ?: IllegalStateException("Pending update listener was removed before activation")
                        )
                    } else {
                        var registration = pending
                        try {
                            val pendingUpdates = update.pendingListener.takeUpdates()
                            registration = createListenerRegistration(
                                pending.modelIds, update.listener, this@processUpdateActions, update.snapshotBoundary,
                                update.refreshReferencedView,
                            )
                            remove(pending)
                            register(registration)
                            update.pendingListener.activate(update.listener)
                            for (bufferedUpdate in pendingUpdates) {
                                if (!registration.add(bufferedUpdate)) {
                                    throw UpdateListenerOverflowException(bufferedUpdate.update.dataModel.Meta.name)
                                }
                            }
                            update.onActivated?.invoke()
                            update.completion?.complete(Unit)
                        } catch (error: Throwable) {
                            remove(registration)
                            registration.cancel(error)
                            registration.join()
                            update.completion?.completeExceptionally(error)
                        }
                    }
                }
                is RemoveUpdateListenerAction -> {
                    val dataModelListeners = updateListeners[update.dataModelId]
                    if (dataModelListeners != null) {
                        val removedRegistrations = dataModelListeners.filter { registration ->
                            registration.matches(update.listener)
                        }
                        removedRegistrations.forEach {
                            remove(it)
                            it.cancel()
                        }
                        removedRegistrations.forEach { it.join() }
                    } else {
                        update.listener.close()
                    }
                    update.completion?.complete(Unit)
                }
                is RemovePendingUpdateListenerAction -> {
                    // Cancellation can reach this actor before the store has a read permit
                    // to send AddPending, even if other listeners already watch this model.
                    update.listener.cancel()
                    val dataModelListeners = updateListeners[update.dataModelId]
                    val activeListener = update.listener.activatedListener.value
                    if (dataModelListeners != null) {
                        val removedRegistrations = dataModelListeners.filter { registration ->
                            registration.matches(update.listener) ||
                                (activeListener != null && registration.matches(activeListener))
                        }
                        removedRegistrations.forEach {
                            remove(it)
                            it.cancel()
                        }
                        removedRegistrations.forEach { it.join() }
                    } else {
                        activeListener?.close()
                    }
                    update.completion?.complete(Unit)
                }
                is RemoveAllUpdateListenersAction -> {
                    removeAll()
                    update.completion?.complete(Unit)
                }
                is FailAllUpdateListenersAction -> {
                    removeAll(update.cause)
                    update.completion?.complete(Unit)
                }
                is FailModelUpdateListenersAction -> {
                    val registrations = updateListeners[update.modelId]?.toList().orEmpty()
                    registrations.forEach {
                        remove(it)
                        it.cancel(update.cause)
                    }
                    registrations.forEach { it.join() }
                }
                else -> throw RuntimeException("Unknown update listener action: $update")
            }
        }
    } finally {
        removeAll()
    }
}

private fun CoroutineScope.createListenerRegistration(
    modelIds: Set<UInt>,
    originalListener: UpdateListener<*, *>,
    dataStore: IsDataStore,
    snapshotBoundary: FlowSnapshotBoundary? = null,
    refreshReferencedView: ReferencedViewRefresh? = null,
): ActiveListenerRegistration {
    @Suppress("UNCHECKED_CAST")
    val listener = originalListener as UpdateListener<IsRootDataModel, *>
    val updates = Channel<FlowUpdate>(UPDATE_LISTENER_MAILBOX_CAPACITY)
    val job = launch {
        try {
            if (refreshReferencedView == null) {
                for (update in updates) listener.process(update.update, dataStore)
            } else {
                fun queuedUpdates() = buildList {
                    repeat(UPDATE_LISTENER_MAILBOX_CAPACITY) {
                        add(updates.tryReceive().getOrNull() ?: return@buildList)
                    }
                }
                for (update in updates) {
                    var batch = listOf(update) + queuedUpdates()
                    while (batch.isNotEmpty()) {
                        val remaining = refreshReferencedView(batch, ::queuedUpdates)
                        if (remaining.firstOrNull() === batch.first()) {
                            throw UpdateStreamGapException("Referenced subscription could not reach its queued commit")
                        }
                        batch = remaining
                    }
                }
            }
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            updates.close(error)
            listener.close(when {
                error is UpdateStreamGapException -> error
                refreshReferencedView != null -> UpdateStreamGapException("Referenced subscription could not refresh its view", error)
                else -> UpdateListenerProcessingException(listener.request.dataModel.Meta.name, error)
            })
        }
    }
    job.invokeOnCompletion { cause ->
        // A cancelled read or refresh belongs to this subscription. Store shutdown and
        // explicit removal already close the listener and own their termination cause.
        if (cause is CancellationException && isActive && updates.close(cause)) listener.close(cause)
    }
    return ActiveListenerRegistration(modelIds, originalListener, listener, updates, job, snapshotBoundary)
}

private sealed interface ListenerRegistration {
    val modelIds: Set<UInt>
    fun add(update: FlowUpdate): Boolean
    fun matches(listener: Any): Boolean
    fun cancel(cause: Throwable? = null)
    suspend fun join()
}

private class ActiveListenerRegistration(
    override val modelIds: Set<UInt>,
    private val originalListener: UpdateListener<*, *>,
    val listener: UpdateListener<IsRootDataModel, *>,
    private val updates: Channel<FlowUpdate>,
    private val job: Job,
    private val snapshotBoundary: FlowSnapshotBoundary?,
) : ListenerRegistration {
    override fun add(update: FlowUpdate): Boolean {
        if (snapshotBoundary?.let(update::isIncludedIn) == true) return true
        val result = updates.trySend(update)
        if (result.isFailure && !result.isClosed) {
            cancel(UpdateListenerOverflowException(update.update.dataModel.Meta.name))
        }
        return result.isSuccess
    }

    override fun matches(listener: Any) = originalListener === listener

    override fun cancel(cause: Throwable?) {
        listener.close(cause)
        updates.close(cause)
        job.cancel()
    }

    override suspend fun join() = job.join()
}

private class PendingListenerRegistration(
    override val modelIds: Set<UInt>,
    private val listener: PendingUpdateListener,
) : ListenerRegistration {
    fun setSnapshotBoundary(boundary: FlowSnapshotBoundary) = listener.setSnapshotBoundary(boundary)
    override fun add(update: FlowUpdate): Boolean {
        listener.add(update)
        // Keep the pending registration until activation can report its stored failure.
        return true
    }
    override fun matches(listener: Any) = this.listener === listener
    override fun cancel(cause: Throwable?) = listener.cancel(cause)
    override suspend fun join() = Unit
}
