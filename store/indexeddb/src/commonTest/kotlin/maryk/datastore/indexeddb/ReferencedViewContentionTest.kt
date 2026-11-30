package maryk.datastore.indexeddb

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.test.HistoryFilterOwner
import maryk.datastore.test.LiveReferencedRecord
import maryk.datastore.test.liveReferenceModels
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class ReferencedViewContentionTest {
    @Test
    fun peerWritesDuringReferencedRefreshKeepTheSubscriptionLive() = runTest {
        installIndexedDbForTests()
        withContext(Dispatchers.Default) {
            withTimeout(15.seconds) {
                val database = "referenced-view-contention-${Random.nextInt()}"
                suspend fun open() = IndexedDbDataStore.open(database, liveReferenceModels)
                val writer = open()
                try {
                    val reader = open()
                    try {
                        val target = assertIs<AddSuccess<LiveReferencedRecord>>(
                            writer.execute(LiveReferencedRecord.add(LiveReferencedRecord.create { name with "excluded" }))
                                .statuses.single(),
                        ).key
                        val owner = assertIs<AddSuccess<HistoryFilterOwner>>(
                            writer.execute(HistoryFilterOwner.add(HistoryFilterOwner.create {
                                name with "before"
                                this.target with target
                            })).statuses.single(),
                        ).key

                        suspend fun renameOwner(name: String) = assertIs<ChangeSuccess<HistoryFilterOwner>>(
                            writer.execute(HistoryFilterOwner.change(
                                owner.change(Change(HistoryFilterOwner.name.ref() with name)),
                            )).statuses.single(),
                        )
                        val request = HistoryFilterOwner.get(
                            owner, where = Equals(HistoryFilterOwner.ref { this.target { name } } with "included"),
                        )
                        val events = Channel<IsUpdateResponse<HistoryFilterOwner>>(8)
                        val subscription = launch {
                            try {
                                reader.executeFlow(request).collect { events.send(it) }
                            } catch (error: Throwable) {
                                events.close(error)
                            }
                        }
                        try {
                            val initial = assertIs<InitialValuesUpdate<HistoryFilterOwner>>(events.receive()).values
                            assertEquals(emptyList(), initial)
                            val fencedAttempts = mutableListOf<Boolean>()
                            val testScope = this
                            reader.beforeFlowSnapshotRead = { underWriterFence ->
                                fencedAttempts += underWriterFence
                                val attempt = fencedAttempts.size
                                if (attempt == 3) reader.beforeFlowSnapshotRead = null
                                if (underWriterFence) {
                                    val pendingWrite = testScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        renameOwner("attempt-$attempt")
                                    }
                                    assertFalse(pendingWrite.isCompleted)
                                } else {
                                    renameOwner("attempt-$attempt")
                                }
                            }
                            assertIs<ChangeSuccess<LiveReferencedRecord>>(writer.execute(LiveReferencedRecord.change(
                                target.change(Change(LiveReferencedRecord.name.ref() with "included")),
                            )).statuses.single())
                            val addition = assertIs<AdditionUpdate<HistoryFilterOwner>>(events.receive())
                            assertEquals("attempt-2", addition.values { name })
                            val update = assertIs<InitialValuesUpdate<HistoryFilterOwner>>(events.receive())
                            val final = processUpdateResponse(update, processUpdateResponse(addition, initial))
                            assertEquals("attempt-3", final.single().values { name })
                            assertEquals(reader.execute(request).values, final)
                            assertEquals(listOf(false, false, true), fencedAttempts)
                        } finally {
                            subscription.cancelAndJoin()
                            events.cancel()
                        }
                    } finally {
                        reader.close()
                    }
                } finally {
                    writer.close()
                }
            }
        }
    }
}
