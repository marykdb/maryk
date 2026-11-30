package maryk.datastore.foundationdb

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.AtomicStatus.Committed
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.test.HistoryFilterOwner
import maryk.datastore.test.LiveReferencedRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

class ReferencedRefreshPeerTest {
    @Test
    fun snapshotCheckpointIncludesTargetCommitWhileItsNoticeIsDelayed() = runTest {
        assertDelayedTargetRefresh(includesSoftDeletion = false)
    }

    @Test
    fun sameLifetimeOwnerCanDepartBeforeItsSoftDeleteNoticeIsDelivered() = runTest {
        assertDelayedTargetRefresh(includesSoftDeletion = true)
    }

    private suspend fun assertDelayedTargetRefresh(includesSoftDeletion: Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(25_000) {
                val target = LiveReferencedRecord
                val owner = HistoryFilterOwner
                val directory = listOf("maryk", "referenced-delayed-peer", Uuid.random().toString())
                suspend fun open(consumer: String?) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                    dataModelsById = mapOf(1u to target, 2u to owner),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = consumer != null, clusterUpdateLogConsumerId = consumer,
                        clusterUpdateLogShardCount = 1, clusterUpdateLogBatchSize = 1,
                    ),
                )
                val setup = open(null)
                val targets = setup.execute(target.add(
                    target.create { name with "watched" }, target.create { name with "irrelevant" },
                )).statuses.map { assertIs<AddSuccess<LiveReferencedRecord>>(it).key }
                val ownerKey = assertIs<AddSuccess<HistoryFilterOwner>>(setup.execute(owner.add(owner.create {
                    name with "owner"
                    this.target with targets[0]
                })).statuses.single()).key
                setup.close()

                val writer = open("writer")
                val reader = open("reader")
                val releaseFirst = CountDownLatch(1)
                val releaseSecond = CountDownLatch(1)
                val firstDecoded = CompletableDeferred<Unit>()
                val secondDecoded = CompletableDeferred<Unit>()
                val batches = AtomicInteger()
                val where = Equals(owner.ref { this.target { name } } with "watched")
                val query = owner.get(ownerKey, where = where, filterSoftDeleted = !includesSoftDeletion)
                val events = Channel<IsUpdateResponse<HistoryFilterOwner>>(4)
                val collector = launch { reader.executeFlow(query).collect(events::send) }

                try {
                    assertEquals(ownerKey, assertIs<InitialValuesUpdate<HistoryFilterOwner>>(events.receive()).values.single().key)
                    reader.afterClusterTailBatch.value = { _, hasUpdates ->
                        if (hasUpdates) when (batches.incrementAndGet()) {
                            1 -> {
                                firstDecoded.complete(Unit)
                                check(releaseFirst.await(15, TimeUnit.SECONDS))
                            }
                            2 -> {
                                secondDecoded.complete(Unit)
                                check(releaseSecond.await(15, TimeUnit.SECONDS))
                            }
                        }
                    }

                    val trigger = (writer.execute(target.change(targets[1].change(
                        Change(target.ref { name } with "irrelevant changed"),
                    ))).statuses.single() as ChangeSuccess).version
                    firstDecoded.await()
                    val targetChange = target.change(targets[0].change(
                        Change(target.ref { name } with "watched changed"),
                    ))
                    val membership = if (includesSoftDeletion) {
                        val commit = writer.executeAtomic(AtomicRequest(
                            "include-soft-and-referenced", owner.delete(ownerKey), targetChange,
                        ))
                        assertEquals(Committed, commit.status)
                        val included = reader.execute(owner.get(ownerKey, filterSoftDeleted = false)).values.single()
                        assertEquals(true, included.isDeleted)
                        included.lastVersion
                    } else assertIs<ChangeSuccess<LiveReferencedRecord>>(
                        writer.execute(targetChange).statuses.single(),
                    ).version
                    check(trigger < membership)
                    releaseFirst.countDown()
                    secondDecoded.await()

                    val removal = events.receive()
                    assertEquals(RemovalUpdate(ownerKey, membership, NotInRange), removal)
                } finally {
                    releaseFirst.countDown()
                    releaseSecond.countDown()
                    reader.afterClusterTailBatch.value = null
                    collector.cancelAndJoin()
                    reader.close()
                    writer.close()
                }
            }
        }
    }
}
