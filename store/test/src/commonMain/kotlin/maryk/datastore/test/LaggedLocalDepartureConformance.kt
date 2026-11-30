package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.IsChangeResponseStatus
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.UpdateListenerForGet
import maryk.datastore.shared.updates.UpdateStreamGapException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

enum class LocalDeparture { MatchedEdit, HardDelete, SoftDelete, PredicateExit, Replacement }

/** Delivers ordered write notices after primary storage has already applied every write. */
suspend fun assertLaggedLocalDeparture(
    store: IsDataStore,
    departure: LocalDeparture,
    overtakingStore: IsDataStore = store,
    expectGap: Boolean = false,
) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val subject = key(91)
        val barrier = key(92)
        val where = Equals(model.ref { enabled } with "yes")
        val request = model.get(subject, barrier, subject, where = where)

        suspend fun add(target: Key<LaggedSnapshotRecord>, label: String): Update.Addition<LaggedSnapshotRecord> {
            val row = model.create {
                enabled with "yes"
                rank with label
                items with listOf(label)
            }
            val added = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(target to row)).statuses.single())
            return Update.Addition(model, target, added.version, row)
        }

        suspend fun edit(target: Key<LaggedSnapshotRecord>, propertyChange: Change): Update.Change<LaggedSnapshotRecord> {
            val result = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(target.change(propertyChange))).statuses.single())
            return Update.Change(model, target, result.version, listOf(propertyChange) + result.changes.orEmpty())
        }

        add(subject, "opening")
        add(barrier, "barrier")
        val listener = UpdateListenerForGet(request, store.execute(request))
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
        val collector = launch { listener.getFlow().collect(events::send) }
        try {
            var image = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(withTimeout(10.seconds) { events.receive() }).values
            assertEquals(listOf(subject, barrier, subject), image.map { it.key })

            val firstEdit = edit(subject, Change(model.ref { rank } with "ordinary edit"))
            val queued = mutableListOf<Update<LaggedSnapshotRecord>>(firstEdit)
            val expectedRemoval = when (departure) {
                LocalDeparture.MatchedEdit -> null
                LocalDeparture.HardDelete, LocalDeparture.SoftDelete, LocalDeparture.Replacement -> {
                    val hard = departure != LocalDeparture.SoftDelete
                    val deleted = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
                        overtakingStore.execute(model.delete(subject, hardDelete = hard)).statuses.single(),
                    )
                    queued += Update.Deletion(model, subject, deleted.version, hard)
                    if (departure == LocalDeparture.Replacement) queued += add(subject, "replacement")
                    RemovalUpdate(subject, deleted.version, if (hard) RemovalReason.HardDelete else RemovalReason.SoftDelete)
                }
                LocalDeparture.PredicateExit -> {
                    val exited = edit(subject, Change(model.ref { enabled } with "no"))
                    queued += exited
                    RemovalUpdate(subject, exited.version, RemovalReason.NotInRange)
                }
            }
            val fence = edit(barrier, Change(model.ref { rank } with "after"))
            if (expectGap) {
                assertFailsWith<UpdateStreamGapException> { listener.process(firstEdit, store) }
                assertTrue(events.tryReceive().isFailure)
                assertEquals(listOf(barrier), store.execute(request).values.map { it.key })
                return@withContext
            }
            for (update in queued) listener.process(update, store)
            listener.process(fence, store)
            val subjectEvents = mutableListOf<IsUpdateResponse<LaggedSnapshotRecord>>()
            withTimeout(10.seconds) {
                do {
                    val event = events.receive()
                    image = processUpdateResponse(event, image)
                    if (event.version != fence.version) subjectEvents += event
                } while (event.version != fence.version)
            }

            assertEquals(listOfNotNull(expectedRemoval), subjectEvents.filterIsInstance<RemovalUpdate<LaggedSnapshotRecord>>(), departure.name)
            if (departure == LocalDeparture.MatchedEdit) {
                assertEquals(listOf(0, 2), subjectEvents.map {
                    val changed = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(it)
                    assertEquals(firstEdit.version, changed.version)
                    changed.index
                })
            }
            if (departure == LocalDeparture.Replacement) {
                val replacement = assertIs<Update.Addition<LaggedSnapshotRecord>>(queued.last())
                assertEquals(listOf(0, 2), subjectEvents.filterIsInstance<AdditionUpdate<LaggedSnapshotRecord>>().map {
                    assertEquals(replacement.version, it.firstVersion)
                    assertEquals(replacement.version, it.version)
                    it.insertionIndex
                })
            }
            assertEquals(store.execute(request).values, image, departure.name)
        } finally {
            collector.cancelAndJoin()
            listener.close()
            events.close()
            store.execute(model.delete(subject, barrier, hardDelete = true))
        }
    }

/** Ordinary same-key edits can share a revision while producing distinct notices. */
suspend fun assertSharedRevisionLocalDeparture(store: IsDataStore) =
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        val model = LaggedSnapshotRecord
        fun key(id: Int) = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
        val subject = key(91)
        val barrier = key(92)
        val where = Equals(model.ref { enabled } with "yes")
        val point = model.get(subject, subject, barrier, where = where)
        val order = model.ref { rank }.ascending()
        val scan = model.scan(where = where, order = order)
        fun append(item: String) = ListChange(model.ref { items }.change(addValuesToEnd = listOf(item)))

        for (indexed in listOf(false, true)) {
            for ((target, rankValue) in listOf(subject to "a", barrier to "z")) {
                assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(target to model.create {
                    enabled with "yes"
                    rank with rankValue
                    items with listOf("opening")
                })).statuses.single())
            }
            val updates = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
            val collector = launch {
                val flow = if (indexed) store.executeFlow(scan) else store.executeFlow(point)
                flow.collect(updates::send)
            }
            try {
                var image = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(
                    withTimeout(10.seconds) { updates.receive() }
                ).values
                assertEquals(if (indexed) listOf(subject, barrier) else listOf(subject, subject, barrier), image.map { it.key })
                val creation = image.first().firstVersion

                suspend fun foldThroughBarrier(label: String): List<IsUpdateResponse<LaggedSnapshotRecord>> {
                    val fence = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(
                        store.execute(model.change(barrier.change(append(label)))).statuses.single()
                    ).version
                    return withTimeout(10.seconds) {
                        buildList {
                            while (true) {
                                val event = updates.receive()
                                image = processUpdateResponse(event, image)
                                if (event.version == fence) break
                                add(event)
                            }
                        }
                    }
                }

                fun assertSharedRevision(statuses: List<IsChangeResponseStatus<LaggedSnapshotRecord>>): ULong {
                    val versions = statuses.map { assertIs<ChangeSuccess<LaggedSnapshotRecord>>(it).version }
                    assertEquals(2, versions.size)
                    return versions.distinct().single()
                }

                suspend fun assertPrimary(revision: ULong, deleted: Boolean, items: List<String>) {
                    val current = store.execute(model.get(subject, filterSoftDeleted = false)).values.single()
                    assertEquals(creation, current.firstVersion)
                    assertEquals(revision, current.lastVersion)
                    assertEquals(deleted, current.isDeleted)
                    assertEquals(items, current.values { this.items })
                    if (store.keepAllVersions) {
                        assertEquals(current, store.execute(model.get(
                            subject, filterSoftDeleted = false, toVersion = revision,
                        )).values.single())
                    }
                }

                val appends = assertSharedRevision(store.execute(model.change(
                    subject.change(append("one")), subject.change(append("two")),
                )).statuses)
                assertTrue(foldThroughBarrier("after appends").none { it is RemovalUpdate })
                assertPrimary(appends, false, listOf("opening", "one", "two"))
                assertEquals(if (indexed) store.execute(scan).values else store.execute(point).values, image)

                val priorImage = image
                val unresolved = if (indexed) null else UpdateListenerForGet(point, store.execute(point))
                val lastAppend = append("three")
                val departure = assertSharedRevision(store.execute(model.change(
                    subject.change(lastAppend), subject.change(ObjectSoftDeleteChange(true)),
                )).statuses)
                if (unresolved != null) {
                    try {
                        // The same evidence without authoritative notices must still fail closed.
                        val withoutNotice = object : IsDataStore by store {}
                        assertFailsWith<UpdateStreamGapException> {
                            unresolved.process(Update.Change(model, subject, departure, listOf(lastAppend)), withoutNotice)
                        }
                    } finally {
                        unresolved.close()
                    }
                }
                assertPrimary(departure, true, listOf("opening", "one", "two", "three"))
                if (store.keepAllVersions) {
                    val response = if (indexed) store.execute(model.scanUpdates(
                        where = where, order = order, fromVersion = departure, orderedKeys = priorImage.map { it.key },
                    )) else store.execute(model.getUpdates(subject, subject, barrier, where = where, fromVersion = departure))
                    assertEquals(priorImage.filterNot { it.key == subject }, processUpdateResponse(response, priorImage))
                }
                assertEquals(
                    listOf(RemovalUpdate(subject, departure, RemovalReason.SoftDelete)),
                    foldThroughBarrier("after delete").filterIsInstance<RemovalUpdate<LaggedSnapshotRecord>>(),
                )
                assertEquals(if (indexed) store.execute(scan).values else store.execute(point).values, image)
            } finally {
                collector.cancelAndJoin()
                updates.close()
                store.execute(model.delete(subject, barrier, hardDelete = true))
            }
        }
    }
