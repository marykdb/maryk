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
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.atomicRequest
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.foundationdb.clusterlog.ClusterLogRetentionGapException
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.remote.RemoteDataStore
import maryk.datastore.remote.RemoteStoreConfig
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.datastore.test.HistoryBoundsModel
import maryk.datastore.test.liveReferenceModels
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertLiveReplayWatermark
import maryk.datastore.test.assertOrderedReconnectAfterSameRevisionRestore
import maryk.datastore.test.assertReferencedTargetRefillsLiveWindow
import maryk.datastore.test.assertIncludedSoftDeletionIsMembershipOnly
import maryk.datastore.test.assertReferencedTargetChangesLiveView
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.uuid.Uuid

class ClusterSnapshotBoundaryTest {
    @Test
    fun retentionGapKeepsIndependentModelSubscriptionActive() = runBoundedIntegrationTest {
        val directory = listOf("maryk", "isolated-retention-gap", Uuid.random().toString())
        val firstModel = LaggedSnapshotRecord
        val otherModel = SimpleMarykModel
        suspend fun open(id: String) = FoundationDBDataStore.open(
            directoryPath = directory, dataModelsById = mapOf(1u to firstModel, 2u to otherModel),
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true, clusterUpdateLogConsumerId = id, clusterUpdateLogShardCount = 1,
            ),
        )
        val writer = open("writer")
        val reader = open("reader")
        val firstKey = firstModel.key(ByteArray(firstModel.Meta.keyByteSize) { 1 })
        val otherKey = otherModel.key(ByteArray(otherModel.Meta.keyByteSize) { 2 })
        val firstEvents = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(8)
        val otherEvents = Channel<IsUpdateResponse<SimpleMarykModel>>(8)
        val firstFailure = CompletableDeferred<Throwable>()
        val decoded = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val pauseOnce = AtomicBoolean(true)
        val firstListener = launch {
            try {
                reader.executeFlow(firstModel.get(firstKey)).collect { firstEvents.send(it) }
            } catch (error: ClusterLogRetentionGapException) {
                firstFailure.complete(error)
            }
        }
        val otherListener = launch {
            try {
                reader.executeFlow(otherModel.get(otherKey)).collect { otherEvents.send(it) }
            } catch (error: ClusterLogRetentionGapException) {
                otherEvents.close(error)
            }
        }
        try {
            assertIs<InitialValuesUpdate<*>>(firstEvents.receive())
            assertIs<InitialValuesUpdate<*>>(otherEvents.receive())
            assertIs<AddSuccess<*>>(writer.execute(firstModel.add(firstKey to firstModel.create {
                enabled with "yes"
                rank with "seed"
                items with listOf("seed")
            })).statuses.single())
            assertIs<AdditionUpdate<*>>(firstEvents.receive())
            reader.afterClusterTailBatch.value = { _, hasUpdates ->
                if (hasUpdates && pauseOnce.compareAndSet(true, false)) {
                    decoded.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                }
            }
            suspend fun changeRank(value: String) {
                assertIs<ChangeSuccess<*>>(writer.execute(firstModel.change(firstKey.change(Change(firstModel.rank.ref() with value)))).statuses.single())
            }
            changeRank("buffered")
            decoded.await()
            changeRank("pruned")
            writer.runTransaction { transaction ->
                requireNotNull(writer.clusterUpdateLog).clearBefore(transaction, 0, 1u, ULong.MAX_VALUE)
            }
            release.countDown()
            assertIs<ClusterLogRetentionGapException>(firstFailure.await())
            assertIs<AddSuccess<*>>(writer.execute(otherModel.add(otherKey to otherModel.create { value with "haha independent" })).statuses.single())
            assertEquals(otherKey, assertIs<AdditionUpdate<*>>(otherEvents.receive()).key)
        } finally {
            release.countDown()
            reader.afterClusterTailBatch.value = null
            firstListener.cancelAndJoin()
            otherListener.cancelAndJoin()
            reader.close()
            writer.close()
        }
    }

    @Test
    fun preparedWriteFailurePreservesPrimaryIndexAndHistory() = runBoundedIntegrationTest {
        val model = LaggedSnapshotRecord
        val directory = listOf("maryk", "prepared-write-rejection", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
            dataModelsById = mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        val store = open()
        try {
            val seed = assertIs<AddSuccess<LaggedSnapshotRecord>>(store.execute(model.add(model.create {
                enabled with "yes"
                rank with "original"
                items with listOf("seed")
            })).statuses.single())
            val get = model.get(seed.key)
            val history = model.getChanges(seed.key)
            val original = store.execute(get).values.single()
            val originalHistory = store.execute(history).changes
            val write = model.change(seed.key.change(
                Change(model.ref { rank } with "new"),
                ListChange(model.ref { items }.change(addValuesToEnd = listOf("append"))),
            ))
            store.afterOrdinaryMutationPrepared.value = { throw StorageException("Injected prepared-write rejection") }
            val rejected = assertIs<ServerFail<LaggedSnapshotRecord>>(store.execute(write).statuses.single())
            assertEquals("Injected prepared-write rejection", rejected.cause?.message)
            store.close()

            val reopened = open()
            try {
                suspend fun rowsAtRank(rank: String) = reopened.execute(model.scan(where = Equals(model.rank.ref() with rank))).values
                assertEquals(listOf(original), reopened.execute(get).values)
                assertEquals(originalHistory, reopened.execute(history).changes)
                assertEquals(listOf(original), rowsAtRank("original"))
                assertEquals(emptyList(), rowsAtRank("new"))
                assertIs<ChangeSuccess<LaggedSnapshotRecord>>(reopened.execute(write).statuses.single())
                val changed = reopened.execute(get).values.single()
                assertEquals(listOf("seed", "append"), changed.values { items })
                assertEquals(emptyList(), rowsAtRank("original"))
                assertEquals(listOf(changed), rowsAtRank("new"))
            } finally {
                reopened.close()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun peerChangesToAReferencedModelReachTheOwnerView() = runTest {
        val directory = listOf("maryk", "snapshot-referenced-peer", Uuid.random().toString())
        suspend fun open(consumer: String) = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
            dataModelsById = liveReferenceModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true, clusterUpdateLogConsumerId = consumer,
                clusterUpdateLogShardCount = 4,
            ),
        )
        val writer = open("writer")
        try {
            val reader = open("reader")
            try {
                assertReferencedTargetChangesLiveView(reader, writer, updatesRequest = true)
                assertReferencedTargetRefillsLiveWindow(reader, newestFirst = true, writer = writer)
                assertIncludedSoftDeletionIsMembershipOnly(reader)
            } finally {
                reader.close()
            }
        } finally {
            writer.close()
        }
    }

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
                        val (first, second) = ClusterTailGate(reader).use { gate ->
                            val peerVersion = peer.append(key, "peer")
                            gate.decoded.await()
                            peerVersion to reader.append(key, "local")
                        }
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
    fun delayedPeerEditPreservesDuplicateFilteredGetAcrossLocalReplacement() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(25_000) {
                val model = LaggedSnapshotRecord
                val key = model.key(ByteArray(model.Meta.keyByteSize))
                val sentinel = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
                val request = model.get(key, sentinel, key, where = Equals(model.ref { enabled } with "yes"))
                val directory = listOf("maryk", "snapshot-mixed-writer-replacement", Uuid.random().toString())
                suspend fun open(consumer: String) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                    dataModelsById = mapOf(1u to model),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = true, clusterUpdateLogConsumerId = consumer,
                        clusterUpdateLogShardCount = 1,
                    ),
                )
                suspend fun FoundationDBDataStore.addMatching(key: Key<LaggedSnapshotRecord>, label: String) =
                    assertIs<AddSuccess<LaggedSnapshotRecord>>(execute(model.add(key to model.create {
                        enabled with "yes"
                        rank with label
                        items with listOf(label)
                    })).statuses.single()).version

                val peer = open("peer")
                try {
                    val reader = open("reader-writer")
                    val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                    val live = launch { reader.executeFlow(request).collect { events.send(it) } }
                    try {
                        var image = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive()).values
                        assertEquals(emptyList(), image)
                        // Drain the seed writes before the gate so it can only stop the peer edit.
                        peer.addMatching(sentinel, "sentinel")
                        image = processUpdateResponse(assertIs<AdditionUpdate<LaggedSnapshotRecord>>(events.receive()), image)
                        val originalVersion = peer.addMatching(key, "original")
                        repeat(2) {
                            image = processUpdateResponse(assertIs<AdditionUpdate<LaggedSnapshotRecord>>(events.receive()), image)
                        }
                        assertEquals(peer.execute(request).values, image)
                        assertEquals(listOf(key, sentinel, key), image.map { it.key })

                        val (deletionVersion, replacementVersion) = ClusterTailGate(reader).use { gate ->
                            peer.append(key, "delayed peer edit")
                            gate.decoded.await()
                            val deletion = assertIs<DeleteSuccess<LaggedSnapshotRecord>>(
                                reader.execute(model.delete(key, hardDelete = true)).statuses.single(),
                            )
                            deletion.version to reader.addMatching(key, "replacement")
                        }
                        val sentinelVersion = reader.append(sentinel, "after replacement")
                        val deletions = mutableListOf<RemovalUpdate<LaggedSnapshotRecord>>()
                        val replacements = mutableListOf<AdditionUpdate<LaggedSnapshotRecord>>()
                        do {
                            val event = events.receive()
                            if (event is RemovalUpdate && event.key == key && event.reason == RemovalReason.HardDelete) {
                                assertEquals(listOf(originalVersion, originalVersion), image.filter { it.key == key }.map { it.firstVersion })
                                deletions += event
                            }
                            if (event is AdditionUpdate && event.key == key && event.firstVersion != originalVersion) {
                                replacements += event
                            }
                            image = processUpdateResponse(event, image)
                        } while (image.singleOrNull { it.key == sentinel }?.lastVersion != sentinelVersion)

                        assertEquals(listOf(RemovalUpdate(key, deletionVersion, RemovalReason.HardDelete)), deletions)
                        assertEquals(listOf(0, 2), replacements.map { it.insertionIndex })
                        for (replacement in replacements) {
                            assertEquals(replacementVersion, replacement.firstVersion)
                            assertEquals(replacementVersion, replacement.version)
                        }
                        assertEquals(peer.execute(request).values, image)
                    } finally {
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

    private suspend fun FoundationDBDataStore.append(key: Key<LaggedSnapshotRecord>, value: String): ULong {
        val model = LaggedSnapshotRecord
        val request = model.change(key.change(ListChange(model.ref { items }.change(addValuesToEnd = listOf(value)))))
        return assertIs<ChangeSuccess<LaggedSnapshotRecord>>(execute(request).statuses.single()).version
    }

    private class ClusterTailGate(private val reader: FoundationDBDataStore) : AutoCloseable {
        private val release = CountDownLatch(1)
        val decoded = CompletableDeferred<Unit>()

        init {
            reader.afterClusterTailBatch.value = { _, hasUpdates ->
                if (hasUpdates && decoded.complete(Unit)) {
                    check(release.await(15, TimeUnit.SECONDS)) { "Tail delivery was never released" }
                }
            }
        }

        override fun close() {
            release.countDown()
            reader.afterClusterTailBatch.value = null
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

    @Test
    fun oneRetentionGapRecoversAllPrunedShardsBeforeResubscription() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(20_000) {
                val model = LaggedSnapshotRecord
                val directory = listOf("maryk", "multiple-pruned-shards", Uuid.random().toString())
                suspend fun open(consumer: String) = FoundationDBDataStore.open(
                    fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
                    dataModelsById = mapOf(1u to model),
                    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                        enableClusterUpdateLog = true, clusterUpdateLogConsumerId = consumer, clusterUpdateLogShardCount = 4,
                    ),
                )
                val writer = open("writer")
                try {
                    // Store the four initial positions before this consumer goes offline.
                    val original = open("reader")
                    try {
                        val log = requireNotNull(original.clusterUpdateLog)
                        original.runTransaction { tr ->
                            for (shard in 0..3) {
                                val cursor = assertNotNull(log.tailOnce(tr, shard, 1u, null, 1).lastKey)
                                log.writeCursorKey(tr, shard, 1u, cursor)
                            }
                        }
                    } finally {
                        original.close()
                    }
                    suspend fun add(i: Int): Key<LaggedSnapshotRecord> {
                        val key = model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = i.toByte() })
                        assertIs<AddSuccess<LaggedSnapshotRecord>>(writer.execute(model.add(key to model.create {
                            enabled with "yes"
                            rank with "row-$i"
                            items with listOf("seed")
                        })).statuses.single())
                        return key
                    }

                    val before = (0..3).map { add(it) }
                    val writerLog = requireNotNull(writer.clusterUpdateLog)
                    writer.runTransaction { tr ->
                        for (shard in 0..3) writerLog.clearBefore(tr, shard, 1u, ULong.MAX_VALUE)
                    }
                    val reader = open("reader")
                    try {
                        val query = model.scan(allowTableScan = true)
                        val gap = runCatching { reader.executeFlow(query).collect {} }.exceptionOrNull()
                        assertIs<ClusterLogRetentionGapException>(gap)
                        val stream = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(8)
                        val collector = launch {
                            try {
                                reader.executeFlow(query).collect { stream.send(it) }
                            } catch (error: ClusterLogRetentionGapException) {
                                stream.close(error)
                            }
                        }
                        try {
                            val initial = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(stream.receive())
                            assertEquals(before.toSet(), initial.values.map { it.key }.toSet())
                            val after = (4..7).map { add(it) }
                            val delivered = after.map { assertIs<AdditionUpdate<LaggedSnapshotRecord>>(stream.receive()).key }
                            assertEquals(after.toSet(), delivered.toSet())
                        } finally {
                            collector.cancelAndJoin()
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

    @Test
    fun committedReceiptAndViewSurviveRetryAroundPruneAndReopen() = runTest {
        for (overHttp in listOf(false, true)) {
            for (retryAt in RetryAt.entries) {
                assertPruningUnreadCommitScenario(overHttp, retryAt)
            }
        }
    }

    private enum class RetryAt { BeforePrune, AfterPrune, AfterOpening }

    private fun assertPruningUnreadCommit(overHttp: Boolean) = runTest {
        assertPruningUnreadCommitScenario(overHttp)
    }

    private suspend fun assertPruningUnreadCommitScenario(overHttp: Boolean, retryAt: RetryAt? = null) {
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
                    val unpublishedReply = CompletableDeferred<AtomicResponse>()
                    val serverStore = if (overHttp && retryAt != null) object : IsDataStore by reader, AtomicDataStore by reader {
                        override suspend fun executeAtomic(request: AtomicRequest): AtomicResponse {
                            unpublishedReply.complete(reader.executeAtomic(request))
                            throw StorageException("Injected interruption after commit and before acknowledgement")
                        }
                    } else reader
                    val server = port?.let { RemoteStoreServer(serverStore).start("127.0.0.1", it, wait = false) }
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
                            val beforeAtomic = append("decoded")
                            decoded.await()
                            val peer = open("second-writer")
                            lateinit var atomicallyAdded: Key<LaggedSnapshotRecord>
                            val journal = atomicRequest("pruned-atomic-journal") {
                                expectVersion(model, key, beforeAtomic)
                                change(model, key.change(ListChange(model.ref { items }.change(addValuesToEnd = listOf("atomic")))))
                                atomicallyAdded = add(model, model.create {
                                    enabled with "yes"
                                    rank with "generated in atomic write"
                                    items with listOf("independent row")
                                })
                            }
                            val original = try {
                                val committed = retryAt?.let {
                                    val response = if (remote == null) peer.executeAtomic(journal) else {
                                        assertEquals(AtomicStatus.OutcomeUnknown, remote.executeAtomic(journal).status)
                                        unpublishedReply.await()
                                    }
                                    assertEquals(AtomicStatus.Committed, response.status)
                                    response
                                }
                                append("pruned before read", peer)
                                committed
                            } finally {
                                peer.close()
                            }
                            fun receiptBytes(): ByteArray = writer.tc.run { transaction ->
                                val prefix = writer.rootDirectory.open(transaction, listOf("__meta__", "atomic_receipts")).awaitResult().pack()
                                assertNotNull(readAtomicReceipt(transaction, prefix, journal.changeSetId))
                            }
                            val receipt = retryAt?.let { receiptBytes() }
                            suspend fun retryExactly(at: RetryAt) {
                                if (retryAt != at) return
                                val retryWriter = open("reopened-writer")
                                try {
                                    assertEquals(original, retryWriter.executeAtomic(journal), "$at must resolve the original receipt")
                                    assertContentEquals(assertNotNull(receipt), receiptBytes())
                                    val addedRow = retryWriter.execute(model.get(atomicallyAdded)).values.single()
                                    assertEquals(listOf(addedRow), retryWriter.execute(model.scan(
                                        where = Equals(model.ref { rank } with "generated in atomic write"),
                                    )).values)
                                } finally {
                                    retryWriter.close()
                                }
                            }
                            retryExactly(RetryAt.BeforePrune)
                            val log = requireNotNull(writer.clusterUpdateLog)
                            writer.runTransaction { log.clearBefore(it, 0, 1u, ULong.MAX_VALUE) }
                            retryExactly(RetryAt.AfterPrune)
                            release.countDown()
                            val gap = failure.await()
                            assertIs<UpdateStreamGapException>(gap)
                            if (!overHttp) assertIs<ClusterLogRetentionGapException>(gap)
                            live.join()

                            val resumed = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                            val collector = launch { listener.executeFlow(model.get(key)).collect { resumed.send(it) } }
                            try {
                                val initial = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(resumed.receive()).values
                                val expectedItems = if (retryAt == null) listOf("seed", "decoded", "pruned before read")
                                    else listOf("seed", "decoded", "atomic", "pruned before read")
                                assertEquals(expectedItems, initial.single().values { items })
                                assertEquals(writer.execute(model.get(key)).values, initial)
                                retryExactly(RetryAt.AfterOpening)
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
