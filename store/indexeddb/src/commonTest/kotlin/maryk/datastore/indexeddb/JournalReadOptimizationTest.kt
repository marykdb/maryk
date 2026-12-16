package maryk.datastore.indexeddb

import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexDelete
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import maryk.core.query.changes.change
import maryk.core.query.requests.change
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.indexeddb.processors.encodeVersionedChange
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertOrderedReconnectAfterSameRevisionRestore
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JournalReadOptimizationTest {
    @Test
    fun consumerCleanupValidatesAllPagesBeforeDeletingAndHonorsLateAcknowledgements() = runTest {
        installIndexedDbForTests()
        val writer = IndexedDbDataStore.open("journal-consumer-pages-${Random.nextInt()}", mapOf(1u to SimpleMarykModel))
        val store = writer.byteStore as AtomicAwareIndexedDbByteStore
        val paused = indexedDbJournalPollingPausedForTests
        indexedDbJournalPollingPausedForTests = true
        try {
            val expired = encodeJournalConsumer(0uL, null)
            val entries = List(520) { index ->
                IndexedDbWriteOperation.Put(CommitConsumerStoreName, byteArrayOf(0, (index shr 8).toByte(), index.toByte()), expired)
            }
            val latePeer = byteArrayOf(-1)
            store.writeBatch(entries + IndexedDbWriteOperation.Put(CommitConsumerStoreName, latePeer, byteArrayOf(1)))
            val pages = mutableListOf<Int>()
            store.onReadBatch = { name, size -> if (name == CommitConsumerStoreName) pages += size }
            val values = SimpleMarykModel.create { value with "ha-paged-journal" }
            val request = SimpleMarykModel.get(SimpleMarykModel.key(values))
            assertFailsWith<StorageException> { writer.execute(SimpleMarykModel.add(values)) }
            assertFailsWith<StorageException> { writer.executeFlow(request).first() }
            assertTrue(pages.size >= 6 && pages.all { it <= 256 }, "Consumer reads: $pages")
            store.onReadBatch = null
            assertEquals(entries.size + 2, store.getAllKeys(CommitConsumerStoreName).size)
            assertTrue(writer.execute(request).values.isEmpty())

            store.put(CommitConsumerStoreName, latePeer, encodeJournalConsumer(store.currentEpochMillis(), null))
            pages.clear()
            store.onReadBatch = { name, size -> if (name == CommitConsumerStoreName) pages += size }
            val added = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(SimpleMarykModel.add(values)).statuses.single())
            store.onReadBatch = null
            assertTrue(pages.isNotEmpty() && pages.all { it <= 256 }, "Consumer reads: $pages")
            assertEquals(2, store.getAllKeys(CommitConsumerStoreName).size)
            assertNotNull(store.get(CommitConsumerStoreName, latePeer))
            assertContentEquals(createCommitJournalKey(added.version, 0u), store.getAllKeys(CommitJournalStoreName).single())
        } finally {
            store.onReadBatch = null
            indexedDbJournalPollingPausedForTests = paused
            writer.close()
        }
    }

    @Test
    fun journalPollingContinuesAfterItsWriteLeaseIsTakenOver() = runTest {
        installIndexedDbForTests()
        withoutWebLocks {
            withoutBroadcastChannelForTests {
                val database = "journal-lease-takeover-${Random.nextInt()}"
                val model = LaggedSnapshotRecord
                val writer = IndexedDbDataStore.open(database, mapOf(1u to model))
                val reader = IndexedDbDataStore.open(database, mapOf(1u to model))
                val key = model.key(ByteArray(model.Meta.keyByteSize))
                val items = model.ref { items }
                val request = model.get(key)
                val replies = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(Channel.UNLIMITED)
                val beforeAcknowledgment = CompletableDeferred<Unit>()
                val finishPoll = CompletableDeferred<Unit>()
                var listener: Job? = null
                try {
                    assertIs<AddSuccess<LaggedSnapshotRecord>>(writer.execute(model.add(key to model.create {
                        enabled with "yes"
                        rank with "one"
                        this.items with listOf("seed")
                    })).statuses.single())
                    listener = launch(journalListenerDispatcher) { reader.executeFlow(request).collect(replies::send) }
                    withContext(journalListenerDispatcher) {
                        withTimeout(10_000) {
                            var cache = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(replies.receive()).values
                            reader.beforeJournalUpdateEmission = {
                                reader.beforeJournalUpdateEmission = null
                                beforeAcknowledgment.complete(Unit)
                                finishPoll.await()
                            }
                            suspend fun append(value: String): ULong =
                                assertIs<ChangeSuccess<LaggedSnapshotRecord>>(writer.execute(model.change(key.change(
                                    ListChange(items.change(addValuesToEnd = listOf(value))),
                                ))).statuses.single()).version

                            val first = append("before takeover")
                            beforeAcknowledgment.await()
                            val second = withFixedWallClockForTests(writer.byteStore.currentEpochMillis().toDouble() + 31_000) {
                                append("after takeover")
                            }
                            finishPoll.complete(Unit)

                            for (revision in listOf(first, second)) {
                                val update = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(replies.receive())
                                assertEquals(revision, update.version)
                                cache = processUpdateResponse(update, cache)
                            }
                            assertEquals(writer.execute(request).values, cache)
                            assertEquals(listOf("seed", "before takeover", "after takeover"), cache.single().values[items])
                        }
                    }
                } finally {
                    finishPoll.complete(Unit)
                    listener?.cancelAndJoin()
                    replies.cancel()
                    reader.close()
                    writer.close()
                }
            }
        }
    }

    @Test
    fun activeConsumerWithoutAcknowledgementPreventsOrdinaryPruning() = runTest {
        installIndexedDbForTests()
        val writer = IndexedDbDataStore.open("journal-no-ack-${Random.nextInt()}", mapOf(1u to SimpleMarykModel))
        try {
            val consumer = byteArrayOf(42)
            writer.byteStore.put(CommitConsumerStoreName, consumer,
                encodeJournalConsumer(writer.byteStore.currentEpochMillis(), null))
            val status = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha-awaiting-acknowledgement" },
            )).statuses.single())
            val retained = writer.byteStore.getAllKeys(CommitJournalStoreName)
            assertContentEquals(createCommitJournalKey(status.version, 0u), retained.single())
            writer.byteStore.delete(CommitConsumerStoreName, consumer)
        } finally {
            writer.close()
        }
    }

    @Test
    fun peerRestoreAdditionPreservesCreationRevision() = runTest {
        installIndexedDbForTests()
        withContext(Dispatchers.Default) {
            val database = "journal-restore-creation-${Random.nextInt()}"
            suspend fun open() = IndexedDbDataStore.open(database, mapOf(1u to LaggedSnapshotRecord), keepAllVersions = false)
            val writer = open()
            try {
                val reader = open()
                try {
                    assertOrderedReconnectAfterSameRevisionRestore(writer, listenerStore = reader)
                } finally {
                    reader.close()
                }
            } finally {
                writer.close()
            }
        }
    }

    @Test
    fun snapshotAndJournalDrainAgreeWhenPeerCommitsDuringOpen() = runTest {
        assertSnapshotAndDrain(usePointUpdates = false)
    }

    @Test
    fun pointUpdateSnapshotAndJournalDrainAgreeWhenPeerCommitsDuringOpen() = runTest {
        assertSnapshotAndDrain(usePointUpdates = true)
    }

    private suspend fun assertSnapshotAndDrain(usePointUpdates: Boolean) {
        installIndexedDbForTests()
        withContext(Dispatchers.Default) {
            withTimeout(15_000) {
                val model = LaggedSnapshotRecord
                val database = "journal-snapshot-race-${Random.nextInt()}"
                suspend fun open() = IndexedDbDataStore.open(database, mapOf(1u to model))
                val writer = open()
                try {
                    val reader = open()
                    try {
                        val added = assertIs<AddSuccess<LaggedSnapshotRecord>>(writer.execute(model.add(model.create {
                            enabled with "yes"
                            rank with "one"
                            items with listOf("seed")
                        })).statuses.single())
                        suspend fun append(value: String) = assertIs<ChangeSuccess<LaggedSnapshotRecord>>(writer.execute(
                            model.change(added.key.change(ListChange(model.ref { items }.change(addValuesToEnd = listOf(value))))),
                        ).statuses.single()).version

                        reader.beforeFlowSnapshotRead = {
                            reader.beforeFlowSnapshotRead = null
                            append("during open")
                        }
                        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(4)
                        val listener = launch {
                            val flow = if (usePointUpdates) reader.executeFlow(model.getUpdates(added.key))
                                else reader.executeFlow(model.get(added.key))
                            flow.collect { events.send(it) }
                        }
                        try {
                            val initial = if (usePointUpdates) {
                                val header = assertIs<OrderedKeysUpdate<LaggedSnapshotRecord>>(events.receive())
                                val reset = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive())
                                val row = assertIs<AdditionUpdate<LaggedSnapshotRecord>>(events.receive())
                                assertEquals(listOf(added.key), header.keys)
                                assertEquals(header.version, row.version)
                                assertEquals(emptyList(), reset.values)
                                processUpdateResponse(row, reset.values)
                            } else {
                                assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive()).values
                            }
                            assertEquals(listOf("seed", "during open"), initial.single().values { items })
                            val later = append("after open")
                            val expected = reader.execute(model.get(added.key)).values
                            val update = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receive())
                            assertEquals(later, update.version, "The opening snapshot's list append was sent again")
                            assertEquals(expected, processUpdateResponse(update, initial))
                        } finally {
                            listener.cancelAndJoin()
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

    @Test
    fun soleConsumerBulkPruningLeavesAConsistentFloorForNewPeers() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val paused = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            val database = "sole-bulk-journal-${Random.nextInt()}"
            val writer = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            try {
                val entries = Array(64) { index ->
                    SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { if (it == 0) index.toByte() else 0 }) to
                        SimpleMarykModel.create { value with "ha-$index" }
                }
                val result = writer.execute(SimpleMarykModel.add(*entries))
                val statuses = result.statuses.map { assertIs<AddSuccess<SimpleMarykModel>>(it) }
                assertEquals(0, writer.byteStore.getAllKeys(CommitJournalStoreName).size)
                assertContentEquals(createCommitJournalKey(statuses.last().version, 63u),
                    writer.byteStore.get("meta", CommitJournalFloorMetadataKey))
                val peer = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
                try {
                    peer.executeFlow(SimpleMarykModel.get(entries.first().first)).first()
                    assertEquals(64, peer.execute(SimpleMarykModel.get(*entries.map { it.first }.toTypedArray())).values.size)
                } finally { peer.close() }
            } finally {
                writer.close()
                indexedDbJournalPollingPausedForTests = paused
            }
        }
    }
    @Test
    fun unchangedJournalClockAvoidsAcknowledgingActiveReadsAndPeerCommitsStillCatchUp() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val paused = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            val database = "active-read-journal-${Random.nextInt()}"
            val reader = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            val writer = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            val added = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "ha-original" })
            ).statuses.single())
            val ready = CompletableDeferred<Unit>()
            val changed = CompletableDeferred<Unit>()
            var responses = 0
            val listener = launch(journalListenerDispatcher) {
                reader.executeFlow(SimpleMarykModel.get(added.key)).collect {
                    if (++responses == 1) ready.complete(Unit) else changed.complete(Unit)
                }
            }
            try {
                withContext(journalListenerDispatcher) { withTimeout(5_000) { ready.await() } }
                reader.execute(SimpleMarykModel.get(added.key))
                val consumerKey = reader.byteStore.contextId().encodeToByteArray()
                val current = decodeJournalConsumer(assertNotNull(reader.byteStore.get(CommitConsumerStoreName, consumerKey)))
                val staleHeartbeat = encodeJournalConsumer(0uL, current.cursor)
                reader.byteStore.put(CommitConsumerStoreName, consumerKey, staleHeartbeat)
                reader.execute(SimpleMarykModel.get(added.key))
                assertContentEquals(staleHeartbeat, reader.byteStore.get(CommitConsumerStoreName, consumerKey))
                reader.byteStore.put(CommitConsumerStoreName, consumerKey,
                    encodeJournalConsumer(reader.byteStore.currentEpochMillis(), current.cursor))
                writer.execute(SimpleMarykModel.change(added.key.change(
                    Change(SimpleMarykModel.ref { value } with "ha-changed")
                )))
                assertEquals("ha-changed", reader.execute(SimpleMarykModel.get(added.key)).values.single().values { value })
                withContext(journalListenerDispatcher) { withTimeout(5_000) { changed.await() } }
            } finally {
                listener.cancelAndJoin()
                reader.close()
                writer.close()
                indexedDbJournalPollingPausedForTests = paused
            }
        }
    }

    @Test
    fun unchangedClockRefreshesActiveConsumerAfterLongPause() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val paused = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            val reader = IndexedDbDataStore.open("resume-journal-${Random.nextInt()}", mapOf(1u to SimpleMarykModel))
            val ready = CompletableDeferred<Unit>()
            var listener: Job? = null
            try {
                val epoch = reader.byteStore.currentEpochMillis()
                withFixedWallClockForTests(epoch.toDouble()) {
                    val added = assertIs<AddSuccess<SimpleMarykModel>>(reader.execute(
                        SimpleMarykModel.add(SimpleMarykModel.create { value with "ha-resume" })
                    ).statuses.single())
                    listener = launch(journalListenerDispatcher) {
                        reader.executeFlow(SimpleMarykModel.get(added.key)).collect { ready.complete(Unit) }
                    }
                    withContext(journalListenerDispatcher) { withTimeout(5_000) { ready.await() } }
                    reader.execute(SimpleMarykModel.get(added.key))
                    val consumerKey = reader.byteStore.contextId().encodeToByteArray()
                    val resumedAt = epoch + JournalConsumerTimeoutMillis / 2uL + 1uL
                    withFixedWallClockForTests(resumedAt.toDouble()) {
                        reader.execute(SimpleMarykModel.get(added.key))
                        assertEquals(resumedAt, decodeJournalConsumer(assertNotNull(
                            reader.byteStore.get(CommitConsumerStoreName, consumerKey)
                        )).heartbeatMillis)
                    }
                }
            } finally {
                listener?.cancelAndJoin()
                reader.close()
                indexedDbJournalPollingPausedForTests = paused
            }
        }
    }

    @Test
    fun bulkRequestsKeepPerRecordCommitsAndOrderedJournalEntries() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val paused = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            val database = "bulk-journal-${Random.nextInt()}"
            val reader = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            val writer = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            try {
                val entries = Array(64) { index ->
                    SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { if (it == 0) index.toByte() else 0 }) to
                        SimpleMarykModel.create { value with "ha-$index" }
                }
                val result = writer.execute(SimpleMarykModel.add(*entries))
                val statuses = result.statuses.map { assertIs<AddSuccess<SimpleMarykModel>>(it) }
                assertEquals(64, statuses.size)
                val journal = writer.byteStore.getAllKeys(CommitJournalStoreName)
                assertEquals(64, journal.size)
                assertContentEquals(createCommitJournalKey(statuses.first().version, 0u), journal.first())
                assertContentEquals(createCommitJournalKey(statuses.last().version, 63u), journal.last())
                assertEquals(64, reader.execute(SimpleMarykModel.get(*entries.map { it.first }.toTypedArray())).values.size)
            } finally {
                reader.close()
                writer.close()
                indexedDbJournalPollingPausedForTests = paused
            }
        }
    }
    @Test
    fun bulkPruningAdvancesTheExactFloorAndGapsALaggingPeer() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val originalLimit = indexedDbMaxRetainedJournalEntries
            val wasPaused = indexedDbJournalPollingPausedForTests
            indexedDbMaxRetainedJournalEntries = 2
            indexedDbJournalPollingPausedForTests = true
            val database = "bulk-journal-gap-${Random.nextInt()}"
            val model = SimpleMarykModel
            val writer = IndexedDbDataStore.open(database, mapOf(1u to model))
            val reader = IndexedDbDataStore.open(database, mapOf(1u to model))
            val keys = Array(6) { index ->
                model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = index.toByte() })
            }
            val query = model.get(*keys)
            val responses = Channel<Any>(2)
            fun listen() = launch(journalListenerDispatcher) {
                try {
                    reader.executeFlow(query).collect(responses::send)
                } catch (gap: UpdateStreamGapException) {
                    responses.send(gap)
                }
            }
            var listener = listen()
            try {
                withContext(journalListenerDispatcher) {
                    withTimeout(10_000) {
                        assertEquals(emptyList(), assertIs<InitialValuesUpdate<SimpleMarykModel>>(responses.receive()).values)
                    }
                }
                writer.beforeJournalUpdateEmission = {
                    // One durable record can be awaiting pruning at every emission boundary.
                    assertTrue(writer.byteStore.getAllKeys(CommitJournalStoreName).size <= 3)
                }
                val entries = keys.mapIndexed { index, key -> key to model.create { value with "ha-$index" } }
                val statuses = writer.execute(model.add(*entries.toTypedArray())).statuses
                    .map { assertIs<AddSuccess<SimpleMarykModel>>(it) }
                val committedKeys = statuses.mapIndexed { index, status -> createCommitJournalKey(status.version, index.toUInt()) }
                assertContentEquals(committedKeys[3], writer.byteStore.get("meta", CommitJournalFloorMetadataKey))
                val actual = writer.byteStore.getAllKeys(CommitJournalStoreName)
                assertEquals(2, actual.size)
                assertContentEquals(committedKeys[4], actual[0])
                assertContentEquals(committedKeys[5], actual[1])

                assertFailsWith<UpdateStreamGapException> { reader.execute(query) }
                withContext(journalListenerDispatcher) {
                    withTimeout(10_000) { assertIs<UpdateStreamGapException>(responses.receive()) }
                }
                listener.join()
                listener = listen()
                var reopened = withContext(journalListenerDispatcher) {
                    withTimeout(10_000) { assertIs<InitialValuesUpdate<SimpleMarykModel>>(responses.receive()).values }
                }
                assertEquals(writer.execute(query).values, reopened)

                val revisions = keys.take(2).mapIndexed { index, key ->
                    assertIs<ChangeSuccess<SimpleMarykModel>>(writer.execute(model.change(key.change(
                        Change(model.ref { value } with "ha-after-gap-$index"),
                    ))).statuses.single()).version
                }
                val primary = reader.execute(query).values
                withContext(journalListenerDispatcher) {
                    withTimeout(10_000) {
                        for ((index, revision) in revisions.withIndex()) {
                            val update = assertIs<ChangeUpdate<SimpleMarykModel>>(responses.receive())
                            assertEquals(keys[index], update.key)
                            assertEquals(revision, update.version)
                            reopened = processUpdateResponse(update, reopened)
                        }
                    }
                }
                assertEquals(primary, reopened)
                assertTrue(responses.tryReceive().isFailure)
            } finally {
                listener.cancelAndJoin()
                reader.close()
                writer.close()
                responses.cancel()
                indexedDbJournalPollingPausedForTests = wasPaused
                indexedDbMaxRetainedJournalEntries = originalLimit
            }
        }
    }

    @Test
    fun ordinaryReadsAvoidJournalAcknowledgementsButFlowSnapshotsCatchUp() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val paused = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            val database = "read-without-journal-${Random.nextInt()}"
            val reader = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            val writer = IndexedDbDataStore.open(database, mapOf(1u to SimpleMarykModel))
            try {
                val consumerKey = reader.byteStore.contextId().encodeToByteArray()
                val before = assertNotNull(reader.byteStore.get(CommitConsumerStoreName, consumerKey))
                val added = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(
                    SimpleMarykModel.add(SimpleMarykModel.create { value with "ha-first" })
                ).statuses.single())
                assertEquals("ha-first", reader.execute(SimpleMarykModel.get(added.key)).values.single().values { value })
                assertContentEquals(before, reader.byteStore.get(CommitConsumerStoreName, consumerKey))
                reader.executeFlow(SimpleMarykModel.get(added.key)).first()
                val caughtUp = assertNotNull(reader.byteStore.get(CommitConsumerStoreName, consumerKey))
                assertFalse(decodeJournalConsumer(before).cursor.contentEquals(decodeJournalConsumer(caughtUp).cursor))
                val second = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(
                    SimpleMarykModel.add(SimpleMarykModel.create { value with "ha-second" })
                ).statuses.single())
                assertEquals("ha-second", reader.execute(SimpleMarykModel.get(second.key)).values.single().values { value })
                assertContentEquals(caughtUp, reader.byteStore.get(CommitConsumerStoreName, consumerKey))
            } finally {
                reader.close()
                writer.close()
                indexedDbJournalPollingPausedForTests = paused
            }
        }
    }
    @Test
    fun keyEnumerationUsesNativeCapabilityAndPreservesFallbackAndStagedWrites() = runTest {
        installIndexedDbForTests()
        val native = openIndexedDbByteStore("journal-keys-${Random.nextInt()}", setOf("rows"))
        try {
            native.put("rows", byteArrayOf(1), ByteArray(1_048_576))
            native.put("rows", byteArrayOf(1, 0), byteArrayOf(2))
            native.put("rows", byteArrayOf(255.toByte()), byteArrayOf(3))
            val expected = listOf(byteArrayOf(1), byteArrayOf(1, 0), byteArrayOf(255.toByte()))
            val keyOnly = object : IndexedDbByteStore by native, IndexedDbKeyReadStore {
                override suspend fun getAllKeys(storeName: String, startKey: ByteArray?, endKey: ByteArray?, includeStart: Boolean, limit: Int?) =
                    (native as IndexedDbKeyReadStore).getAllKeys(storeName, startKey, endKey, includeStart, limit)
                override suspend fun scan(storeName: String, startKey: ByteArray?, includeStart: Boolean,
                    endKey: ByteArray?, includeEnd: Boolean, reverse: Boolean, limit: UInt): List<Pair<ByteArray, ByteArray>> =
                    error("Key enumeration must not read journal payloads")
            }
            val routed = AtomicAwareIndexedDbByteStore(keyOnly, Any()).getAllKeys("rows")
            for (index in expected.indices) assertContentEquals(expected[index], routed[index])
            assertEquals(expected.size, routed.size)
            val fallback = object : IndexedDbByteStore by native {}
            val fallbackKeys = fallback.getAllKeys("rows")
            for (index in expected.indices) assertContentEquals(expected[index], fallbackKeys[index])
            val staged = StagedIndexedDbByteStore(native)
            staged.delete("rows", byteArrayOf(1))
            staged.put("rows", byteArrayOf(0), byteArrayOf(4))
            val stagedKeys = staged.getAllKeys("rows")
            assertContentEquals(byteArrayOf(0), stagedKeys.first())
            assertEquals(3, stagedKeys.size)
            assertContentEquals(expected.last(), stagedKeys.last())
        } finally { native.close() }
    }

    @Test
    fun nativePruneReadReturnsOnlyTheExactDeletablePrefix() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore(
            "journal-prune-prefix-${Random.nextInt()}", setOf(CommitJournalStoreName),
        )
        try {
            val native = assertIs<IndexedDbJournalPruneReadStore>(store)
            val keys = listOf(byteArrayOf(1), byteArrayOf(2, 5), byteArrayOf(8), byteArrayOf(17), byteArrayOf(-1))
            for (key in keys) store.put(CommitJournalStoreName, key, byteArrayOf(0))

            suspend fun checkPrefix(ack: ByteArray?, limit: Int, deleted: Int) {
                val plan = native.readJournalPrunePrefix(ack, limit)
                assertEquals(keys.size - deleted, plan.remaining)
                assertEquals(deleted, plan.keys.size)
                for (index in 0 until deleted) assertContentEquals(keys[index], plan.keys[index])
            }
            checkPrefix(byteArrayOf(0), 5, 0)
            checkPrefix(byteArrayOf(2, 4), 5, 1)
            checkPrefix(keys[1], 5, 2)
            checkPrefix(byteArrayOf(2, 6), 5, 2)
            checkPrefix(keys.first(), 2, 3)
            checkPrefix(null, 1, 4)
            checkPrefix(keys.last(), 5, 5)
            checkPrefix(null, 0, 5)
            assertFailsWith<IllegalArgumentException> { native.readJournalPrunePrefix(null, -1) }
            assertEquals(keys.size, store.getAllKeys(CommitJournalStoreName).size)
        } finally { store.close() }
    }

    @Test
    fun largeChangeJournalKeepsItsOrdinaryAndIndexReplayFormat() = runTest {
        val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize))
        val ordinary = Change(SimpleMarykModel.ref { value } with ("ha" + "x".repeat(131_072)))
        val indexes = IndexChange(List(128) { index ->
            if (index % 2 == 0) IndexUpdate(Bytes(byteArrayOf(1)), Bytes(byteArrayOf(index.toByte())),
                if (index % 4 == 0) Bytes(byteArrayOf(42)) else null)
            else IndexDelete(Bytes(byteArrayOf(1)), Bytes(byteArrayOf(index.toByte())))
        })
        val versioned = DataObjectVersionedChange(key, changes = listOf(VersionedChanges(2uL, listOf(ordinary))))
        val fields = IndexedDbSensitiveFieldSupport(mapOf(1u to SimpleMarykModel), null)
        val payload = encodeChangeJournalPayload(SimpleMarykModel, 1u, fields, key.bytes, 2uL,
            encodeVersionedChange(SimpleMarykModel, versioned), listOf(ordinary, indexes))
        val update = Update.Change(SimpleMarykModel, key, 2uL, listOf(ordinary, indexes))
        val encoded = encodeCommitJournalEntry(1u, update, payload)
        val replayed = assertIs<Update.Change<*>>(decodeCommitJournalEntry(
            mapOf(1u to SimpleMarykModel), fields, createCommitJournalKey(2uL, 0u), encoded,
        ))
        assertEquals(update.changes, replayed.changes)
        for (invalid in listOf(encoded.copyOf(encoded.size - 1), encoded + 0.toByte(), encoded.copyOf(encoded.size - payload.size))) {
            assertFailsWith<StorageException> {
                decodeCommitJournalEntry(mapOf(1u to SimpleMarykModel), fields, createCommitJournalKey(2uL, 0u), invalid)
            }
        }
    }
}

private val journalListenerDispatcher = Dispatchers.Default.limitedParallelism(1)
