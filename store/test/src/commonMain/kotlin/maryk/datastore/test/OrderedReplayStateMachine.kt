package maryk.datastore.test

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.updates.UpdateStreamGapException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Run common ordered replay scenarios against a fresh store per attempt.
 * Pass the printed replay token to repeat an exact sequence, including a minimized failure.
 */
suspend fun assertOrderedReplayStateMachine(
    seeds: List<Int> = listOf(0, 17, 343, 20261129),
    replay: String? = null,
    withStore: suspend (suspend (IsDataStore) -> Unit) -> Unit,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val traces = if (replay == null) seeds.map(OrderedReplayTrace::generate)
    else listOf(OrderedReplayTrace.decode(replay))
    for (trace in traces) {
        val failure = runReplayTrace(trace, withStore) ?: continue
        if (replay != null) throw AssertionError("Ordered replay token=${trace.encode()}: ${failure.message}", failure)

        var minimized = trace
        var minimizedFailure = failure
        var attempts = 0
        val reproduced = runReplayTrace(trace, withStore)?.signature == failure.signature
        val started = TimeSource.Monotonic.markNow()
        var exhausted = false
        if (reproduced) {
            minimizeOrderedReplayTrace(trace, canAttempt = {
                exhausted = attempts >= 48 || started.elapsedNow() >= 35.seconds
                !exhausted
            }) { candidate ->
                attempts++
                val result = runReplayTrace(candidate, withStore)
                if (result?.signature == failure.signature) {
                    minimized = candidate
                    minimizedFailure = result
                    true
                } else false
            }
        }
        val reduction = when {
            !reproduced -> "original failure did not reproduce on a fresh store"
            !exhausted -> "deletion-minimal with the same failure signature"
            else -> "best reproducing trace within the reduction budget"
        }
        throw AssertionError(
            "Ordered replay seed=${trace.seed}, original replay=${trace.encode()}, " +
                "minimized replay=${minimized.encode()} ($reduction): ${minimizedFailure.message}",
            minimizedFailure,
        )
    }
}

private suspend fun runReplayTrace(
    trace: OrderedReplayTrace,
    withStore: suspend (suspend (IsDataStore) -> Unit) -> Unit,
): ReplayViolation? {
    var violation: ReplayViolation? = null
    withStore { store ->
        val scenario = OrderedReplayScenario(store, trace)
        try {
            scenario.run()
        } catch (failure: ReplayViolation) {
            violation = failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            violation = scenario.violation("exception:${failure::class.simpleName}", failure.toString(), failure)
        }
    }
    return violation
}

private class ReplayViolation(val signature: String, detail: String, cause: Throwable? = null) :
    IllegalStateException("$signature $detail", cause)

private class OrderedReplayScenario(private val store: IsDataStore, private val trace: OrderedReplayTrace) {
    private val model = LaggedSnapshotRecord
    private val keys = List(4) { id ->
        model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
    }
    private val records = mutableMapOf<Int, ReplayRow>()
    private val deletions = mutableMapOf<Key<LaggedSnapshotRecord>, MutableSet<ULong>>()
    private val where = Equals(model.enabled.ref() with "visible")
    private val select = model.graph { listOf(items) }
    private val order = model.rank.ref().ascending()
    private val query = model.scan(where = where, select = select, order = order, limit = 2u)
    private var latestWrite = 0uL
    private var phase = "seed rows"
    private var eventCount = 0

    fun violation(rule: String, detail: String, cause: Throwable? = null) =
        ReplayViolation("$phase/$rule", "(history=${store.keepAllVersions}, event=$eventCount) $detail", cause)

    private fun verify(condition: Boolean, rule: String, detail: () -> String) {
        if (!condition) throw violation(rule, detail())
    }

    private fun <T> equal(expected: T, actual: T, rule: String) {
        verify(expected == actual, rule) { "expected <$expected>, received <$actual>" }
    }

    private fun window() = records.values.filter { it.visible }
        .sortedWith(compareBy({ it.rank }, { it.id })).take(2).map { row(it) }

    private fun row(image: ReplayRow) = ValuesWithMetaData(
        keys[image.id], model.create { items with image.items }, image.created, image.revision, false,
    )

    suspend fun run() {
        for (id in keys.indices) add(id, "r$id", true, listOf("initial-$id"))
        val baseline = window()
        equal(baseline, store.execute(query).values, "initial query")
        val checkpoint = baseline.maxOf { it.lastVersion }

        phase = "edits before opening"
        for (edit in trace.beforeOpening) apply(edit)
        equal(window(), store.execute(query).values, "primary query")

        phase = "interrupted opening"
        val partial = interruptOpening(baseline, checkpoint)

        phase = "resumed opening"
        val delivered = collectOpening(partial, checkpoint, cutAfterRows = null)
        equal(window(), delivered, "final live view")
        equal(window(), store.execute(query).values, "final primary query")
    }

    private suspend fun add(id: Int, rank: String, visible: Boolean, payload: List<String>) {
        val values = model.create {
            this.rank with rank
            enabled with if (visible) "visible" else "hidden"
            items with payload
        }
        val response = store.execute(model.add(keys[id] to values)).statuses.single()
        if (response !is AddSuccess) throw violation("add response", response.toString())
        recordWrite(response.version)
        records[id] = ReplayRow(id, rank, visible, payload, response.version)
    }

    private fun recordWrite(revision: ULong) {
        verify(revision >= latestWrite, "write revision") { "$revision precedes $latestWrite" }
        latestWrite = revision
    }

    private suspend fun apply(edit: ReplayEdit) {
        val old = records.getValue(edit.key)
        if (edit.kind == ReplayEditKind.Recreate) {
            val response = store.execute(model.delete(keys[edit.key], hardDelete = true)).statuses.single()
            if (response !is DeleteSuccess) throw violation("delete response", response.toString())
            recordWrite(response.version)
            deletions.getOrPut(keys[edit.key]) { mutableSetOf() }.add(response.version)
            add(edit.key, "r${edit.argument}", old.visible, listOf("recreated-${edit.argument}"))
            return
        }

        val next = when (edit.kind) {
            ReplayEditKind.Rank -> {
                val rank = "r${edit.argument}"
                old.copy(rank = if (rank == old.rank) "r${(edit.argument + 1) % 6}" else rank)
            }
            ReplayEditKind.ToggleMembership -> old.copy(visible = !old.visible)
            ReplayEditKind.Append -> old.copy(items = old.items + "append-${edit.argument}")
            ReplayEditKind.Recreate -> error("Recreation handled above")
        }
        val change = when (edit.kind) {
            ReplayEditKind.Rank -> Change(model.rank.ref() with next.rank)
            ReplayEditKind.ToggleMembership -> Change(model.enabled.ref() with if (next.visible) "visible" else "hidden")
            ReplayEditKind.Append -> ListChange(model.items.ref().change(addValuesToEnd = listOf(next.items.last())))
            ReplayEditKind.Recreate -> error("Recreation handled above")
        }
        val response = store.execute(model.change(keys[edit.key].change(change))).statuses.single()
        if (response !is ChangeSuccess) throw violation("change response", response.toString())
        recordWrite(response.version)
        records[edit.key] = next.copy(revision = response.version)
    }

    private suspend fun interruptOpening(
        cached: List<ValuesWithMetaData<LaggedSnapshotRecord>>,
        checkpoint: ULong,
    ): List<ValuesWithMetaData<LaggedSnapshotRecord>> = supervisorScope {
        val cutReached = CompletableDeferred<List<ValuesWithMetaData<LaggedSnapshotRecord>>>()
        val releaseCut = CompletableDeferred<Unit>()
        val subscription = async {
            collectOpening(cached, checkpoint, trace.cutAfterRows) { prefix ->
                cutReached.complete(prefix)
                releaseCut.await()
            }
        }
        val partial = select {
            cutReached.onAwait { it }
            subscription.onAwait { throw violation("missing interruption", "subscription ended before the cut") }
        }
        phase = "edits at cut"
        for (edit in trace.atCut) apply(edit)
        releaseCut.complete(Unit)
        try {
            subscription.await()
        } catch (gap: UpdateStreamGapException) {
            // The interrupted listener may lose the evidence it needs while the writer
            // advances. Recovery below must still rebuild the view from this prefix.
            if (trace.atCut.isEmpty()) throw gap
        }
        partial
    }

    private suspend fun collectOpening(
        cached: List<ValuesWithMetaData<LaggedSnapshotRecord>>,
        previousCheckpoint: ULong,
        cutAfterRows: Int?,
        onCut: suspend (List<ValuesWithMetaData<LaggedSnapshotRecord>>) -> Unit = {},
    ): List<ValuesWithMetaData<LaggedSnapshotRecord>> {
        val target = window()
        val cut = cutAfterRows?.coerceAtMost(target.size)
        val pendingMembership = cached.mapTo(mutableSetOf()) { it.key }
        val reportedDeletes = mutableSetOf<Pair<Key<LaggedSnapshotRecord>, ULong>>()
        var expected = cached
        var actual = cached
        var added = 0
        var openingCheckpoint: ULong? = null
        var live: ExpectedLive? = null
        var completedLive = 0
        val request = model.scanUpdates(
            where = where, select = select, order = order, limit = 2u,
            fromVersion = previousCheckpoint + 1uL, orderedKeys = cached.map { it.key },
        )

        val finished = withTimeoutOrNull(10.seconds) {
            store.executeFlow(request).first { event ->
                eventCount++
                val announced = openingCheckpoint
                val liveUpdate = live
                if (liveUpdate != null) {
                    checkLiveEvent(liveUpdate, event)
                    expected = window()
                    completedLive++
                } else if (announced == null) {
                    if (event !is OrderedKeysUpdate) throw violation("opening header", event.toString())
                    equal(target.map { it.key }, event.keys, "opening keys")
                    val floor = maxOf(previousCheckpoint, target.maxOfOrNull { it.lastVersion } ?: 0uL)
                    verify(event.version in floor..latestWrite, "opening checkpoint") {
                        "${event.version} is outside [$floor, $latestWrite]"
                    }
                    openingCheckpoint = event.version
                } else when (event) {
                    is RemovalUpdate -> {
                        equal(0, added, "removal before snapshots")
                        verify(cached.any { it.key == event.key }, "removal key") { event.toString() }
                        when (event.reason) {
                            NotInRange -> {
                                equal(announced, event.version, "membership revision")
                                verify(pendingMembership.remove(event.key), "duplicate membership removal") { event.toString() }
                                expected = expected.filterNot { it.key == event.key }
                            }
                            HardDelete -> {
                                verify(event.version > previousCheckpoint &&
                                    event.version in deletions[event.key].orEmpty() &&
                                    reportedDeletes.add(event.key to event.version), "retained hard delete") { event.toString() }
                                expected = expected.filterNot { it.key == event.key && it.firstVersion <= event.version }
                            }
                            else -> throw violation("opening removal reason", event.toString())
                        }
                    }
                    is AdditionUpdate -> {
                        verify(pendingMembership.isEmpty(), "reset before insertion") { pendingMembership.toString() }
                        equal(added, event.insertionIndex, "opening insertion index")
                        equal(announced, event.version, "snapshot checkpoint")
                        val expectedRow = target.getOrNull(added) ?: throw violation("extra snapshot row", event.toString())
                        equal(expectedRow.key, event.key, "snapshot key")
                        expected = target.take(++added)
                    }
                    else -> throw violation("opening event", event.toString())
                }
                actual = try {
                    processUpdateResponse(event, actual)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    throw violation("apply event", event.toString(), error)
                }
                equal(expected, actual, "delivered prefix")

                if (cut != null && added == cut) {
                    onCut(actual)
                    return@first true
                }
                if (completedLive == 2) return@first true
                if (cut == null && added == target.size && pendingMembership.isEmpty()) {
                    phase = "live tail"
                    live = writeLiveEvent(completedLive)
                }
                false
            }
            true
        }
        verify(finished == true, "delivery timeout") { "snapshot rows=$added/${target.size}, live events=$completedLive" }
        return actual
    }

    private data class ExpectedLive(val key: Key<LaggedSnapshotRecord>, val revision: ULong, val addsMember: Boolean)

    private suspend fun writeLiveEvent(sequence: Int): ExpectedLive {
        val first = window().firstOrNull()
        val id = first?.let { keys.indexOf(it.key) } ?: 0
        val kind = if (first == null) ReplayEditKind.ToggleMembership else ReplayEditKind.Append
        apply(ReplayEdit(kind, id, sequence))
        return ExpectedLive(keys[id], records.getValue(id).revision, first == null)
    }

    private fun checkLiveEvent(live: ExpectedLive, event: IsUpdateResponse<LaggedSnapshotRecord>) {
        equal(live.revision, event.version, "live revision")
        if (live.addsMember && event is AdditionUpdate) {
            equal(live.key, event.key, "live member key")
            equal(0, event.insertionIndex, "live insertion index")
        } else if (!live.addsMember && event is ChangeUpdate) {
            equal(live.key, event.key, "live change key")
            equal(0, event.index, "live change index")
        } else throw violation("live event", event.toString())
    }

    private data class ReplayRow(
        val id: Int, val rank: String, val visible: Boolean, val items: List<String>,
        val created: ULong, val revision: ULong = created,
    )
}
