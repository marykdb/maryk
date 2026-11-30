package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

object ReferencedIndexOwner : RootDataModel<ReferencedIndexOwner>(
    indexes = { listOf(ReferencedIndexOwner.rank.ref()) },
) {
    val rank by number(1u, SInt32)
    val target by reference(2u, dataModel = { LiveReferencedRecord })
    val label by string(3u)
}

val referencedIndexFlowBoundaryModels = mapOf(1u to ReferencedIndexOwner, 2u to LiveReferencedRecord)

enum class ReferencedIndexAnchorChange {
    MoveOutside, MoveInside, HardDelete,
}

/** Refreshes caused by a dereferenced predicate still use the same ordering origin as the opening read. */
suspend fun assertReferencedIndexFlowBoundary(
    store: IsDataStore,
    descending: Boolean,
    anchorChange: ReferencedIndexAnchorChange,
    updates: Boolean,
) = withContext(Dispatchers.Default.limitedParallelism(1)) {
    val model = ReferencedIndexOwner
    val targetKey = assertIs<AddSuccess<LiveReferencedRecord>>(store.execute(
        LiveReferencedRecord.add(LiveReferencedRecord.create { name with "matching" }),
    ).statuses.single()).key
    val keys = (1..5).map { slot -> model.key(ByteArray(model.Meta.keyByteSize) { slot.toByte() }) }
    val additions = keys.mapIndexed { index, key ->
        key to model.create { rank with (index + 1) * 10; target with targetKey; label with "owner-$index" }
    }
    store.execute(model.add(*additions.toTypedArray())).statuses.forEach { assertIs<AddSuccess<ReferencedIndexOwner>>(it) }

    val anchor = keys[if (descending) 3 else 1]
    val anchorRank = if (descending) 40 else 20
    val select = model.graph { listOf(label) }
    val where = Equals(model.ref { target { name } } with "matching")
    val order = if (descending) model.rank.ref().descending() else model.rank.ref().ascending()
    val scan = model.scan(startKey = anchor, includeStart = false, where = where, order = order, select = select, limit = 2u)
    val events = Channel<IsUpdateResponse<ReferencedIndexOwner>>(Channel.UNLIMITED)
    val collector = launch {
        val flow = if (updates) store.executeFlow(model.scanUpdates(
            startKey = anchor, includeStart = false, where = where, order = order,
            select = select, limit = 2u, orderedKeys = emptyList(),
        )) else store.executeFlow(scan)
        flow.collect(events::send)
    }

    try {
        var view = emptyList<ValuesWithMetaData<ReferencedIndexOwner>>()
        val initialKeys = if (descending) listOf(keys[2], keys[1]) else listOf(keys[2], keys[3])
        withTimeout(10.seconds) {
            while (view.map { it.key } != initialKeys) view = processUpdateResponse(events.receive(), view)
        }
        if (anchorChange == ReferencedIndexAnchorChange.HardDelete) {
            assertIs<DeleteSuccess<ReferencedIndexOwner>>(store.execute(model.delete(anchor, hardDelete = true)).statuses.single())
        } else {
            val movedRank = if (anchorChange == ReferencedIndexAnchorChange.MoveInside) {
                if (descending) 25 else 35
            } else {
                if (descending) 55 else 5
            }
            assertIs<ChangeSuccess<ReferencedIndexOwner>>(store.execute(model.change(
                anchor.change(Change(model.rank.ref() with movedRank)),
            )).statuses.single())
        }
        assertIs<DeleteSuccess<ReferencedIndexOwner>>(store.execute(model.delete(keys[2], hardDelete = true)).statuses.single())

        val targets = store.execute(LiveReferencedRecord.get(targetKey)).values
            .filter { it.values { name } == "matching" }.map { it.key }.toSet()
        val rows = store.execute(model.get(*keys.toTypedArray())).values.filter {
            val rank = checkNotNull(it.values { rank })
            it.values { target } in targets && if (descending) rank < anchorRank else rank > anchorRank
        }.sortedBy { it.values { rank } }
        val expected = (if (descending) rows.asReversed() else rows).take(2)
            .map { it.copy(values = it.values.filterWithSelect(select)) }
        val expectedKeys = when {
            anchorChange == ReferencedIndexAnchorChange.MoveInside -> listOf(anchor, keys[if (descending) 1 else 3])
            descending -> listOf(keys[1], keys[0])
            else -> listOf(keys[3], keys[4])
        }
        assertEquals(expectedKeys, expected.map { it.key })

        val outside = if (descending) keys.last() else keys.first()
        withTimeout(10.seconds) {
            while (view != expected) {
                view = processUpdateResponse(events.receive(), view)
                assertTrue(view.none { it.key == outside }, "Live view crossed the opening index boundary")
            }
        }
    } finally {
        collector.cancelAndJoin()
        events.close()
    }
}
