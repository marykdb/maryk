package maryk.datastore.indexeddb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.requests.add
import maryk.core.query.requests.atomicRequest
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.datastore.test.assertStatusIs
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.shared.updates.Update
import maryk.datastore.shared.executeAtomic
import maryk.test.models.SimpleMarykModel
import maryk.test.models.Person
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val listenerTestDispatcher = Dispatchers.Default.limitedParallelism(1)

private suspend fun Channel<Any>.receiveResponse(): Any = withContext(listenerTestDispatcher) {
    withTimeout(5_000.milliseconds) { receive() }
}

private suspend fun Channel<Any>.receiveQuietly(timeoutMillis: Long): Any? = withContext(listenerTestDispatcher) {
    withTimeoutOrNull(timeoutMillis.milliseconds) { receive() }
}

internal fun twoInstancesAllocateStrictlyIncreasingVersions() = runTest {
    installIndexedDbForTests()
    val databaseName = "maryk-indexeddb-cross-context-clock-${Random.nextInt()}"
    val first = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
    val second = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))

    try {
        withFixedWallClockForTests(first.byteStore.currentEpochMillis().toDouble()) {
            val firstVersion = assertStatusIs<AddSuccess<SimpleMarykModel>>(
                first.execute(
                    SimpleMarykModel.add(
                        SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 1 }) to
                            SimpleMarykModel.create { value with "ha first context" }
                    )
                ).statuses.single()
            ).version
            val secondVersion = assertStatusIs<AddSuccess<SimpleMarykModel>>(
                second.execute(
                    SimpleMarykModel.add(
                        SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 2 }) to
                            SimpleMarykModel.create { value with "ha second context" }
                    )
                ).statuses.single()
            ).version

            assertTrue(secondVersion > firstVersion, "$secondVersion must be greater than $firstVersion")
        }
    } finally {
        first.close()
        second.close()
    }
}

internal fun flowObservesDurableCrossContextAddChangeDeleteOnce() = runTest {
    installIndexedDbForTests()
    val databaseName = "maryk-indexeddb-cross-context-flow-${Random.nextInt()}"
    val reader = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
    val writer = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
    val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 3 })

    try {
        val responses = Channel<Any>(capacity = 5)
        val listener = launch {
            reader.executeFlow(SimpleMarykModel.getUpdates(key, filterSoftDeleted = false)).collect(responses::send)
        }
        suspend fun next() = responses.receiveResponse()
        try {
            assertIs<OrderedKeysUpdate<*>>(next())
            assertEquals(emptyList(), assertIs<InitialValuesUpdate<*>>(next()).values)

            val initialValues = SimpleMarykModel.create { value with "ha cross-context add" }
            val add = writer.execute(SimpleMarykModel.add(key to initialValues))
            val addVersion = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).version
            assertIs<AdditionUpdate<SimpleMarykModel>>(next()).also { update ->
                assertEquals(key, update.key)
                assertEquals(addVersion, update.version)
                assertEquals(initialValues, update.values)
            }

            val change = Change(SimpleMarykModel.ref { value } with "ha cross-context change")
            val changeResponse = writer.execute(SimpleMarykModel.change(key.change(change)))
            val changeVersion = assertStatusIs<ChangeSuccess<SimpleMarykModel>>(changeResponse.statuses.single()).version
            assertIs<ChangeUpdate<SimpleMarykModel>>(next()).also { update ->
                assertEquals(key, update.key)
                assertEquals(changeVersion, update.version)
                assertEquals(listOf(change), update.changes)
            }

            val delete = writer.execute(SimpleMarykModel.delete(key, hardDelete = true))
            val deleteVersion = assertStatusIs<DeleteSuccess<SimpleMarykModel>>(delete.statuses.single()).version
            assertIs<RemovalUpdate<SimpleMarykModel>>(next()).also { update ->
                assertEquals(key, update.key)
                assertEquals(deleteVersion, update.version)
                assertEquals(HardDelete, update.reason)
            }

            assertEquals(null, responses.receiveQuietly(250))
        } finally {
            reader.closeAllListeners()
            listener.cancelAndJoin()
        }
    } finally {
        reader.close()
        writer.close()
    }
}

internal fun orderedFlowReplaysCrossContextIndexChange() = runTest {
    installIndexedDbForTests()
    val databaseName = "maryk-indexeddb-cross-context-index-${Random.nextInt()}"
    val reader = IndexedDbDataStore.open(databaseName, mapOf(1u to Person))
    val writer = IndexedDbDataStore.open(databaseName, mapOf(1u to Person))
    val firstKey = Person.key(ByteArray(Person.Meta.keyByteSize) { 4 })
    val secondKey = Person.key(ByteArray(Person.Meta.keyByteSize) { 5 })

    try {
        writer.execute(
            Person.add(
                firstKey to Person.create { firstName with "A"; surname with "Same" },
                secondKey to Person.create { firstName with "B"; surname with "Same" },
            )
        )
        val responses = Channel<Any>(capacity = 3)
        val listener = launch {
            reader.executeFlow(
                Person.scan(
                    order = Orders(Person.ref { surname }.ascending(), Person.ref { firstName }.ascending())
                )
            ).collect(responses::send)
        }
        suspend fun next() = responses.receiveResponse()
        try {
            assertIs<InitialValuesUpdate<*>>(next()).also { initial ->
                assertEquals(listOf(firstKey, secondKey), initial.values.map { it.key })
            }
            writer.execute(Person.change(firstKey.change(Change(Person.ref { firstName } with "Z"))))
            assertIs<ChangeUpdate<Person>>(next()).also { update ->
                assertEquals(firstKey, update.key)
                assertEquals(1, update.index)
            }
            assertEquals(null, responses.receiveQuietly(250))
        } finally {
            reader.closeAllListeners()
            listener.cancelAndJoin()
        }
    } finally {
        reader.close()
        writer.close()
    }
}

internal fun pollingDeliversWithoutBroadcastChannel() = runTest {
    withoutBroadcastChannelForTests {
        installIndexedDbForTests()
        val databaseName = "maryk-indexeddb-polling-${Random.nextInt()}"
        val reader = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
        val writer = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
        val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 6 })
        val responses = Channel<Any>(capacity = 3)
        val listener = launch {
            reader.executeFlow(SimpleMarykModel.getUpdates(key)).collect(responses::send)
        }
        try {
            assertIs<OrderedKeysUpdate<*>>(responses.receiveResponse())
            assertEquals(emptyList(), assertIs<InitialValuesUpdate<*>>(responses.receiveResponse()).values)
            writer.execute(
                SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha polling" })
            )
            assertIs<AdditionUpdate<*>>(responses.receiveResponse())
            assertEquals(null, responses.receiveQuietly(500))
        } finally {
            reader.closeAllListeners()
            listener.cancelAndJoin()
            reader.close()
            writer.close()
        }
    }
}

internal fun failedBroadcastHintsPreserveCommitAndPeerDelivery() = runTest {
    installIndexedDbForTests()
    withoutWebLocks {
        val databaseName = "maryk-indexeddb-broadcast-failure-${Random.nextInt()}"
        val models = mapOf(1u to SimpleMarykModel)
        val reader = IndexedDbDataStore.open(databaseName, models)
        val writer = IndexedDbDataStore.open(databaseName, models)
        val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 6 })
        val events = Channel<Any>(capacity = 4)
        val listener = launch {
            reader.executeFlow(SimpleMarykModel.getUpdates(key)).collect(events::send)
        }
        try {
            assertIs<OrderedKeysUpdate<*>>(events.receiveResponse())
            val initial = assertIs<InitialValuesUpdate<SimpleMarykModel>>(events.receiveResponse())
            val restore = installBroadcastPostFailureForTests(databaseName) ?: return@withoutWebLocks
            val hints: Int
            try {
                val added = assertIs<AddSuccess<SimpleMarykModel>>(writer.execute(
                    SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha ordinary" })
                ).statuses.single())
                val addition = assertIs<AdditionUpdate<SimpleMarykModel>>(events.receiveResponse())
                assertEquals(added.version, addition.version)
                val request = atomicRequest(databaseName) {
                    change(SimpleMarykModel, key.change(Change(SimpleMarykModel.ref { value } with "ha atomic")))
                }
                val committed = writer.executeAtomic(request)
                assertEquals(AtomicStatus.Committed, committed.status)
                val update = assertIs<ChangeUpdate<SimpleMarykModel>>(events.receiveResponse())
                val cache = processUpdateResponse(update, processUpdateResponse(addition, initial.values))
                assertEquals(reader.execute(SimpleMarykModel.get(key)).values, cache)
                assertEquals(committed, reader.executeAtomic(request))
                assertEquals(null, events.receiveQuietly(500))
            } finally {
                hints = restore()
            }
            assertEquals(3, hints, "Both native hint channels must fail")
        } finally {
            listener.cancelAndJoin()
            reader.close()
            writer.close()
        }
    }
}

internal fun unknownModelJournalEntriesDoNotStopPolling() = runTest {
    withoutBroadcastChannelForTests {
        installIndexedDbForTests()
        val databaseName = "maryk-indexeddb-unknown-model-journal-${Random.nextInt()}"
        val reader = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
        val writer = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
        val observedKey = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 61 })
        val ignoredKey = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 62 })
        val responses = Channel<Any>(capacity = 2)
        val listener = launch {
            reader.executeFlow(SimpleMarykModel.getUpdates(observedKey)).collect(responses::send)
        }

        try {
            assertIs<OrderedKeysUpdate<*>>(responses.receiveResponse())
            assertEquals(emptyList(), assertIs<InitialValuesUpdate<*>>(responses.receiveResponse()).values)
            writer.byteStore.put(
                CommitJournalStoreName,
                createCommitJournalKey(1uL, 0u),
                encodeCommitJournalEntry(
                    999u,
                    Update.Deletion(SimpleMarykModel, ignoredKey, 1uL, isHardDelete = true),
                    null,
                ),
            )

            val add = writer.execute(
                SimpleMarykModel.add(
                    observedKey to SimpleMarykModel.create { value with "ha after unknown model" }
                )
            )
            val addVersion = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).version
            assertEquals(addVersion, assertIs<AdditionUpdate<SimpleMarykModel>>(responses.receiveResponse()).version)
        } finally {
            reader.closeAllListeners()
            listener.cancelAndJoin()
            reader.close()
            writer.close()
        }
    }
}

internal fun localCommitCannotSkipPendingExternalCommit() = runTest {
    installIndexedDbForTests()
    withoutBroadcastChannelForTests {
        val databaseName = "maryk-indexeddb-cursor-race-${Random.nextInt()}"
        val readerAndWriter = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
        val externalWriter = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
        val externalKey = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 7 })
        val localKey = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 8 })
        val responses = Channel<Any>(capacity = 4)
        val listener = launch {
            readerAndWriter.executeFlow(SimpleMarykModel.getUpdates(externalKey, localKey)).collect(responses::send)
        }
        try {
            assertIs<OrderedKeysUpdate<*>>(responses.receiveResponse())
            assertEquals(emptyList(), assertIs<InitialValuesUpdate<*>>(responses.receiveResponse()).values)
            externalWriter.execute(
                SimpleMarykModel.add(externalKey to SimpleMarykModel.create { value with "ha external" })
            )
            readerAndWriter.execute(
                SimpleMarykModel.add(localKey to SimpleMarykModel.create { value with "ha local" })
            )
            assertEquals(
                listOf(externalKey, localKey),
                listOf(
                    assertIs<AdditionUpdate<SimpleMarykModel>>(responses.receiveResponse()).key,
                    assertIs<AdditionUpdate<SimpleMarykModel>>(responses.receiveResponse()).key,
                )
            )
            assertEquals(null, responses.receiveQuietly(500))
        } finally {
            readerAndWriter.closeAllListeners()
            listener.cancelAndJoin()
            readerAndWriter.close()
            externalWriter.close()
        }
    }
}

internal fun checkOnlyChangeRemainsSuccessful() = runTest {
    installIndexedDbForTests()
    val databaseName = "maryk-indexeddb-check-only-${Random.nextInt()}"
    val dataStore = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
    val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 41 })

    try {
        val addVersion = assertStatusIs<AddSuccess<SimpleMarykModel>>(
            dataStore.execute(
                SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha check-only" })
            ).statuses.single()
        ).version

        assertStatusIs<ChangeSuccess<SimpleMarykModel>>(
            dataStore.execute(
                SimpleMarykModel.change(
                    key.change(
                        Check(SimpleMarykModel.ref { value } with "ha check-only"),
                        lastVersion = addVersion,
                    )
                )
            ).statuses.single()
        )
    } finally {
        dataStore.close()
    }
}

internal fun reopenStartsAtPersistedJournalFloor() = runTest {
    installIndexedDbForTests()
    val databaseName = "maryk-indexeddb-journal-floor-${Random.nextInt()}"
    val key = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize) { 43 })
    val first = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))

    try {
        first.execute(
            SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha retained floor" })
        )
        assertTrue(first.byteStore.scan(CommitJournalStoreName).isEmpty())
        assertTrue(first.byteStore.get("meta", CommitJournalFloorMetadataKey) != null)
    } finally {
        first.close()
    }

    val reopened = IndexedDbDataStore.open(databaseName, mapOf(1u to SimpleMarykModel))
    try {
        assertTrue(runCatching { reopened.execute(SimpleMarykModel.getUpdates(key)) }.isSuccess)
    } finally {
        reopened.close()
    }
}

internal fun retentionGapFailsListenerExplicitly() = runTest {
    installIndexedDbForTests()
    withoutBroadcastChannelForTests {
        val originalLimit = indexedDbMaxRetainedJournalEntries
        val wasPaused = indexedDbJournalPollingPausedForTests
        indexedDbMaxRetainedJournalEntries = 2
        indexedDbJournalPollingPausedForTests = true
        val model = LaggedSnapshotRecord
        val databaseName = "maryk-indexeddb-journal-gap-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(databaseName, mapOf(1u to model))
        val first = open()
        val second = open()
        val key = model.key(ByteArray(model.Meta.keyByteSize) { 42 })
        val items = model.ref { items }
        val request = model.get(key)
        val events = Channel<Any>(8)
        var listener: Job? = null
        val reader = open()
        fun listen() = launch {
            try {
                reader.executeFlow(request).collect { events.send(it) }
            } catch (gap: UpdateStreamGapException) {
                events.send(gap)
            }
        }
        suspend fun append(writer: IndexedDbDataStore, item: String) =
            assertStatusIs<ChangeSuccess<LaggedSnapshotRecord>>(writer.execute(
                model.change(key.change(ListChange(items.change(addValuesToEnd = listOf(item))))),
            ).statuses.single())
        try {
            assertStatusIs<AddSuccess<LaggedSnapshotRecord>>(first.execute(model.add(key to model.create {
                enabled with "yes"
                rank with "one"
                this.items with listOf("seed")
            })).statuses.single())
            listener = listen()
            assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receiveResponse())

            append(first, "first")
            append(second, "second")
            append(first, "third")
            append(second, "fourth")
            assertTrue(first.byteStore.scan(CommitJournalStoreName).size <= 2)
            assertTrue(first.byteStore.get("meta", CommitJournalFloorMetadataKey) != null)
            indexedDbJournalPollingPausedForTests = false
            assertIs<UpdateStreamGapException>(events.receiveResponse())
            listener.join()

            listener = listen()
            val fresh = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receiveResponse()).values
            assertEquals(listOf("seed", "first", "second", "third", "fourth"), fresh.single().values[items])
            assertEquals(first.execute(request).values, fresh)

            val later = append(second, "after reconnect")
            val change = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receiveResponse())
            assertEquals(later.version, change.version)
            assertEquals(first.execute(request).values, processUpdateResponse(change, fresh))
            assertEquals(null, events.receiveQuietly(250))
        } finally {
            listener?.cancelAndJoin()
            reader.close()
            second.close()
            first.close()
            events.cancel()
            indexedDbJournalPollingPausedForTests = wasPaused
            indexedDbMaxRetainedJournalEntries = originalLimit
        }
    }
}

internal fun interruptedJournalPublicationRequiresFreshSnapshot(local: Boolean) = runTest {
    installIndexedDbForTests()
    withoutBroadcastChannelForTests {
        val wasPaused = indexedDbJournalPollingPausedForTests
        indexedDbJournalPollingPausedForTests = true
        val model = LaggedSnapshotRecord
        val databaseName = "maryk-indexeddb-publication-gap-$local-${Random.nextInt()}"
        val reader = IndexedDbDataStore.open(databaseName, mapOf(1u to model))
        val writer = if (local) reader else IndexedDbDataStore.open(databaseName, mapOf(1u to model))
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val itemsRef = model.ref { items }
        val request = model.get(key)
        fun append(item: String) = model.change(key.change(ListChange(itemsRef.change(addValuesToEnd = listOf(item)))))
        val events = Channel<Any>(Channel.UNLIMITED)
        fun listen() = launch {
            try {
                reader.executeFlow(request).collect { events.send(it) }
            } catch (gap: UpdateStreamGapException) {
                events.send(gap)
            }
        }
        var listener: Job? = null
        try {
            val seed = model.create { enabled with "yes"; items with listOf("initial"); rank with "rank" }
            assertStatusIs<AddSuccess<LaggedSnapshotRecord>>(writer.execute(model.add(key to seed)).statuses.single())
            listener = listen()
            assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receiveResponse())
            reader.beforeJournalUpdateEmission = {
                reader.beforeJournalUpdateEmission = null
                throw StorageException("Injected interruption before journal notification")
            }
            if (local) {
                assertFailsWith<StorageException> { writer.execute(append("committed")) }
            } else {
                val write = writer.execute(append("committed"))
                assertStatusIs<ChangeSuccess<LaggedSnapshotRecord>>(write.statuses.single())
                assertFailsWith<StorageException> { reader.execute(request) }
            }
            val primary = writer.execute(request).values
            assertEquals(listOf("initial", "committed"), primary.single().values[itemsRef])
            assertIs<UpdateStreamGapException>(events.receiveQuietly(1_000))
            listener.join()

            listener = listen()
            val fresh = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receiveResponse())
            assertEquals(primary, fresh.values)
            val next = assertStatusIs<ChangeSuccess<LaggedSnapshotRecord>>(writer.execute(append("next")).statuses.single())
            if (!local) reader.execute(request)
            val live = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receiveResponse())
            assertEquals(next.version, live.version)
            assertEquals(writer.execute(request).values, processUpdateResponse(live, fresh.values))
        } finally {
            reader.beforeJournalUpdateEmission = null
            listener?.cancelAndJoin()
            reader.close()
            if (!local) writer.close()
            indexedDbJournalPollingPausedForTests = wasPaused
        }
    }
}

internal fun webLockAndFallbackLeaseShareOneFence() = runTest {
    installIndexedDbForTests()
    if (!webLocksAvailableForTests()) return@runTest

    val databaseName = "maryk-indexeddb-mixed-lock-${Random.nextInt()}"
    val webLockStore = openIndexedDbByteStore(databaseName, setOf("rows"))
    val fallbackStore = openIndexedDbByteStore(databaseName, setOf("rows"))
    val webLockEntered = CompletableDeferred<Unit>()
    val releaseWebLock = CompletableDeferred<Unit>()
    val events = mutableListOf<String>()

    try {
        val webLockWrite = async {
            webLockStore.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                events += "web-lock-start"
                webLockEntered.complete(Unit)
                releaseWebLock.await()
                events += "web-lock-end"
            }
        }
        webLockEntered.await()

        val fallbackWrite = async {
            withoutWebLocks {
                fallbackStore.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                    events += "fallback"
                }
            }
        }
        delay(50)
        assertEquals(listOf("web-lock-start"), events)

        releaseWebLock.complete(Unit)
        webLockWrite.await()
        fallbackWrite.await()
        assertEquals(listOf("web-lock-start", "web-lock-end", "fallback"), events)
    } finally {
        releaseWebLock.complete(Unit)
        webLockStore.close()
        fallbackStore.close()
    }
}
