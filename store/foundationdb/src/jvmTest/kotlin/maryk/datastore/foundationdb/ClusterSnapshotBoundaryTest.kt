package maryk.datastore.foundationdb

import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.key
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.foundationdb.clusterlog.ClusterLogRetentionGapException
import maryk.datastore.remote.RemoteDataStore
import maryk.datastore.remote.RemoteStoreConfig
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertLiveReplayWatermark
import maryk.datastore.test.assertOrderedReconnectAfterSameRevisionRestore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

class ClusterSnapshotBoundaryTest {
    @Test
    fun retainedNativeCommitSurvivesALaterSourceRevisionFloor() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(25_000) {
                val model = LaggedSnapshotRecord
                val key = model.key(ByteArray(model.Meta.keyByteSize))
                val other = HistoryBoundsModel
                val otherKey = other.key(ByteArray(other.Meta.keyByteSize))
                val directory = listOf("maryk", "snapshot-lazy-tail", Uuid.random().toString())
                suspend fun open(consumer: String) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                    dataModelsById = mapOf(1u to model, 2u to other),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = true, clusterUpdateLogConsumerId = consumer,
                        clusterUpdateLogShardCount = 1,
                    ),
                )
                val peer = open("peer")
                try {
                    val reader = open("reader")
                    val log = requireNotNull(reader.clusterUpdateLog)
                    val release = CountDownLatch(1)
                    val decoded = CompletableDeferred<Unit>()
                    val pauseOnce = AtomicBoolean(true)
                    val first = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                    val second = Channel<IsUpdateResponse<HistoryBoundsModel>>(4)
                    val existing = launch { reader.executeFlow(model.get(key)).collect { first.send(it) } }
                    try {
                        assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(first.receive())
                        while (reader.runTransaction { log.readCursorKey(it, 0, 1u) } == null) delay(10)
                        reader.afterClusterTailBatch.value = { _, hasUpdates ->
                            if (hasUpdates && pauseOnce.compareAndSet(true, false)) {
                                decoded.complete(Unit)
                                check(release.await(15, TimeUnit.SECONDS)) { "Tail delivery was never released" }
                            }
                        }
                        assertIs<AddSuccess<LaggedSnapshotRecord>>(peer.execute(model.add(key to model.create {
                            enabled with "yes"
                            rank with "one"
                            items with listOf("seed")
                        })).statuses.single())
                        decoded.await()

                        val joined = launch { reader.executeFlow(other.get(otherKey)).collect { second.send(it) } }
                        try {
                            val opening = assertIs<InitialValuesUpdate<HistoryBoundsModel>>(second.receive()).values
                            assertEquals(emptyList(), opening)
                            val added = assertIs<AddSuccess<HistoryBoundsModel>>(peer.execute(other.add(otherKey to other.create {
                                this.first with "retained"
                                this.second with "after opening"
                            })).statuses.single())
                            // Persist the cursor a sufficiently delayed first tail pass would choose.
                            reader.runTransaction {
                                log.writeCursorKey(it, 0, 2u, log.initialCursorAtOrAfter(0, 2u, added.version + 1uL))
                            }
                            release.countDown()
                            val addition = assertIs<AdditionUpdate<HistoryBoundsModel>>(withTimeout(5_000) { second.receive() })
                            assertEquals(added.version, addition.version)
                            assertEquals(reader.execute(other.get(otherKey)).values, processUpdateResponse(addition, opening))
                        } finally {
                            release.countDown()
                            joined.cancelAndJoin()
                        }
                    } finally {
                        release.countDown()
                        reader.afterClusterTailBatch.value = null
                        existing.cancelAndJoin()
                        first.cancel()
                        second.cancel()
                        reader.close()
                    }
                } finally {
                    peer.close()
                }
            }
        }
    }

    @Test
    fun localAppendCannotOvertakeADelayedPeerAppend() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(25_000) {
                val model = LaggedSnapshotRecord
                val key = model.key(ByteArray(model.Meta.keyByteSize))
                val directory = listOf("maryk", "snapshot-mixed-writers", Uuid.random().toString())
                suspend fun open(consumer: String) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                    dataModelsById = mapOf(1u to model),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = true, clusterUpdateLogConsumerId = consumer,
                        clusterUpdateLogShardCount = 4,
                    ),
                )
                val peer = open("peer")
                try {
                    val reader = open("reader-writer")
                    val release = CountDownLatch(1)
                    val decoded = CompletableDeferred<Unit>()
                    val pauseOnce = AtomicBoolean(true)
                    val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                    val live = launch { reader.executeFlow(model.get(key)).collect { events.send(it) } }
                    try {
                        assertEquals(emptyList(), assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive()).values)
                        assertIs<AddSuccess<LaggedSnapshotRecord>>(peer.execute(model.add(key to model.create {
                            enabled with "yes"
                            rank with "one"
                            items with listOf("seed")
                        })).statuses.single())
                        val initial = processUpdateResponse(assertIs<AdditionUpdate<LaggedSnapshotRecord>>(events.receive()), emptyList())
                        reader.afterClusterTailBatch.value = { _, hasUpdates ->
                            if (hasUpdates && pauseOnce.compareAndSet(true, false)) {
                                decoded.complete(Unit)
                                check(release.await(15, TimeUnit.SECONDS)) { "Tail delivery was never released" }
                            }
                        }
                        suspend fun append(store: FoundationDBDataStore, value: String) =
                            assertIs<ChangeSuccess<LaggedSnapshotRecord>>(store.execute(model.change(
                                key.change(ListChange(model.ref { items }.change(addValuesToEnd = listOf(value)))),
                            )).statuses.single()).version

                        val first = append(peer, "peer")
                        decoded.await()
                        val second = append(reader, "local")
                        release.countDown()
                        val changes = List(2) { assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receive()) }
                        assertEquals(listOf(first, second), changes.map { it.version })
                        val afterSeparateCommits = changes.fold(initial) { cache, change ->
                            processUpdateResponse(change, cache)
                        }
                        assertEquals(reader.execute(model.get(key)).values, afterSeparateCommits)

                        val tx = reader.beginTransaction()
                        for (item in listOf("first in transaction", "second in transaction")) {
                            tx.execute(model.change(key.change(ListChange(
                                model.ref { items }.change(addValuesToEnd = listOf(item)),
                            ))))
                        }
                        assertEquals(TransactionStatus.Committed, tx.commit().status)
                        val transactionChanges = List(2) { assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receive()) }
                        assertEquals(reader.execute(model.get(key)).values, transactionChanges.fold(afterSeparateCommits) { cache, change ->
                            processUpdateResponse(change, cache)
                        })
                    } finally {
                        release.countDown()
                        reader.afterClusterTailBatch.value = null
                        live.cancelAndJoin()
                        events.cancel()
                        reader.close()
                    }
                } finally {
                    peer.close()
                }
            }
        }
    }

    @Test
    fun peerRestoreAdditionPreservesCreationRevision() = runTest {
        withContext(Dispatchers.Default) {
            val directory = listOf("maryk", "snapshot-restore-creation", Uuid.random().toString())
            suspend fun open(consumer: String) = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = directory,
                dataModelsById = mapOf(1u to LaggedSnapshotRecord),
                keepAllVersions = false,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = consumer,
                    clusterUpdateLogShardCount = 1,
                ),
            )
            val writer = open("writer")
            try {
                val reader = open("reader")
                try {
                    assertOrderedReconnectAfterSameRevisionRestore(writer, listenerStore = reader)
                    assertLiveReplayWatermark(writer, listenerStore = reader)
                } finally {
                    reader.close()
                }
            } finally {
                writer.close()
            }
        }
    }

    @Test
    fun pruningUnreadCommitFailsLiveCollectorAndReconnects() = assertPruningUnreadCommit(overHttp = false)

    @Test
    fun pruningUnreadCommitReportsGapOverHttp() = assertPruningUnreadCommit(overHttp = true)

    private fun assertPruningUnreadCommit(overHttp: Boolean) = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(25_000) {
                val model = LaggedSnapshotRecord
                val key = model.key(ByteArray(model.Meta.keyByteSize))
                val directory = listOf("maryk", "snapshot-retention-gap", Uuid.random().toString())
                suspend fun open(consumer: String) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster",
                    directoryPath = directory,
                    dataModelsById = mapOf(1u to model),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = true,
                        clusterUpdateLogConsumerId = consumer,
                        clusterUpdateLogShardCount = 1,
                    ),
                )
                val writer = open("writer")
                try {
                    val reader = open("reader")
                    val port = if (overHttp) ServerSocket(0).use { it.localPort } else null
                    val server = port?.let { RemoteStoreServer(reader).start("127.0.0.1", it, wait = false) }
                    var remote: RemoteDataStore? = null
                    try {
                        if (port != null) {
                            remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
                        }
                        val listener = remote ?: reader
                        suspend fun append(value: String, connection: FoundationDBDataStore = writer) = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(connection.execute(
                            model.change(key.change(ListChange(model.ref { items }.change(addValuesToEnd = listOf(value))))),
                        ).statuses.single()).version

                        val release = CountDownLatch(1)
                        val decoded = CompletableDeferred<Unit>()
                        val pauseOnce = AtomicBoolean(true)
                        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                        val failure = CompletableDeferred<Throwable>()
                        val live = launch {
                            try {
                                listener.executeFlow(model.get(key)).collect { events.send(it) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Throwable) {
                                failure.complete(error)
                            }
                        }
                        try {
                            assertEquals(emptyList(), assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive()).values)
                            assertIs<AddSuccess<LaggedSnapshotRecord>>(writer.execute(model.add(key to model.create {
                                enabled with "yes"
                                rank with "one"
                                items with listOf("seed")
                            })).statuses.single())
                            assertIs<AdditionUpdate<LaggedSnapshotRecord>>(events.receive())

                            reader.afterClusterTailBatch.value = { _, hasUpdates ->
                                if (hasUpdates && pauseOnce.compareAndSet(true, false)) {
                                    decoded.complete(Unit)
                                    check(release.await(15, TimeUnit.SECONDS)) { "Tail delivery was never released" }
                                }
                            }
                            append("decoded")
                            decoded.await()
                            val peer = open("second-writer")
                            try {
                                append("pruned before read", peer)
                            } finally {
                                peer.close()
                            }
                            val log = requireNotNull(writer.clusterUpdateLog)
                            writer.runTransaction { log.clearBefore(it, 0, 1u, ULong.MAX_VALUE) }
                            release.countDown()
                            val gap = failure.await()
                            assertIs<UpdateStreamGapException>(gap)
                            if (!overHttp) assertIs<ClusterLogRetentionGapException>(gap)
                            live.join()

                            val resumed = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                            val collector = launch { listener.executeFlow(model.get(key)).collect { resumed.send(it) } }
                            try {
                                val initial = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(resumed.receive()).values
                                assertEquals(listOf("seed", "decoded", "pruned before read"), initial.single().values { items })
                                val later = append("after reconnect")
                                val change = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(resumed.receive())
                                assertEquals(later, change.version)
                                assertEquals(reader.execute(model.get(key)).values, processUpdateResponse(change, initial))
                                assertEquals(null, withTimeoutOrNull(250) { resumed.receive() })
                            } finally {
                                collector.cancelAndJoin()
                                resumed.cancel()
                            }
                        } finally {
                            release.countDown()
                            reader.afterClusterTailBatch.value = null
                            live.cancelAndJoin()
                            events.cancel()
                        }
                    } finally {
                        remote?.close()
                        server?.stop(500, 500)
                        reader.close()
                    }
                } finally {
                    writer.close()
                }
            }
        }
    }

    @Test
    fun listenerIgnoresSnapshotCoveredCommitDeliveredAfterActivation() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(25_000) {
                val model = LaggedSnapshotRecord
                val key = model.key(ByteArray(model.Meta.keyByteSize))
                val directory = listOf("maryk", "snapshot-boundary", Uuid.random().toString())
                suspend fun open(consumer: String) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster",
                    directoryPath = directory,
                    dataModelsById = mapOf(1u to model),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = true,
                        clusterUpdateLogConsumerId = consumer,
                        clusterUpdateLogShardCount = 1,
                    ),
                )

                val writer = open("writer")
                try {
                    val reader = open("reader")
                    val release = CountDownLatch(1)
                    val decoded = CompletableDeferred<Unit>()
                    val pauseOnce = AtomicBoolean(true)
                    val first = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                    val second = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                    val live = launch { reader.executeFlow(model.get(key)).collect { first.send(it) } }
                    try {
                        assertEquals(emptyList(), assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(first.receive()).values)
                        val added = assertIs<AddSuccess<LaggedSnapshotRecord>>(writer.execute(model.add(key to model.create {
                            enabled with "yes"
                            rank with "one"
                            items with listOf("seed")
                        })).statuses.single())
                        assertEquals(added.version, assertIs<AdditionUpdate<LaggedSnapshotRecord>>(first.receive()).version)

                        reader.afterClusterTailBatch.value = { _, hasUpdates ->
                            if (hasUpdates && pauseOnce.compareAndSet(true, false)) {
                                decoded.complete(Unit)
                                check(release.await(15, TimeUnit.SECONDS)) { "Tail delivery was never released" }
                            }
                        }
                        suspend fun append(value: String) = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(writer.execute(
                            model.change(key.change(ListChange(model.ref { items }.change(addValuesToEnd = listOf(value))))),
                        ).statuses.single()).version

                        val covered = append("before snapshot")
                        decoded.await()
                        val joined = launch { reader.executeFlow(model.get(key)).collect { second.send(it) } }
                        try {
                            val initial = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(second.receive()).values
                            assertEquals(listOf("seed", "before snapshot"), initial.single().values { items })
                            release.countDown()
                            val after = append("after snapshot")
                            assertEquals(covered, assertIs<ChangeUpdate<LaggedSnapshotRecord>>(first.receive()).version)
                            assertEquals(after, assertIs<ChangeUpdate<LaggedSnapshotRecord>>(first.receive()).version)
                            val next = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(second.receive())
                            assertEquals(after, next.version, "The new listener replayed a commit already covered by its snapshot")
                            assertEquals(reader.execute(model.get(key)).values, processUpdateResponse(next, initial))
                        } finally {
                            release.countDown()
                            joined.cancelAndJoin()
                        }
                    } finally {
                        release.countDown()
                        reader.afterClusterTailBatch.value = null
                        live.cancelAndJoin()
                        first.cancel()
                        second.cancel()
                        reader.close()
                    }
                } finally {
                    writer.close()
                }
            }
        }
    }
}
