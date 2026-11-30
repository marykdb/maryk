package maryk.datastore.remote

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.orders.Order
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.atomicRequest
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.updates.UpdateStreamGapException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private object TransportFaultRow : RootDataModel<TransportFaultRow>(
    indexes = { listOf(TransportFaultRow.rank.ref()) },
) {
    val rank by number(1u, SInt32)
    val items by list(2u, valueDefinition = StringDefinition())
}

private object IndexedSearchRow : RootDataModel<IndexedSearchRow>(
    name = "TransportSearchRow",
    keyDefinition = { IndexedSearchRow.id.ref() },
    indexes = { listOf(AnyOf("text", IndexedSearchRow.text.ref())) },
) {
    val id by number(1u, SInt32, final = true)
    val text by string(2u)
}

private object LocalSearchRow : RootDataModel<LocalSearchRow>(
    name = "TransportSearchRow",
    keyDefinition = { LocalSearchRow.id.ref() },
) {
    val id by number(1u, SInt32, final = true)
    val text by string(2u)
}

class RemoteTransportFaultTest {
    @Test
    fun committedAtomicResponseLostByProxyReplaysWithoutSecondAppend() = runBoundedIntegrationTest {
        withFaultProxy { origin, proxy, remote ->
            val seed = origin.addRow(10, "seed")
            lateinit var generated: Key<TransportFaultRow>
            val request = atomicRequest("loopback-response-loss") {
                expectVersion(TransportFaultRow, seed.key, seed.version)
                change(TransportFaultRow, seed.key.change(append("committed-once")))
                generated = add(TransportFaultRow, record(20, "generated"))
            }

            val lost = proxy.observeNextExecute(dropResponse = true)
            val first = withTimeout(15_000) { remote.executeAtomic(request) }
            assertEquals(AtomicStatus.OutcomeUnknown, first.status)
            val originallyEncoded = withTimeout(15_000) { lost.await() }
            assertTrue(originallyEncoded.isNotEmpty())

            val committedSeed = origin.execute(TransportFaultRow.get(seed.key)).values.single()
            assertEquals(listOf("seed", "committed-once"), committedSeed.values { items })
            val committedAdd = origin.execute(TransportFaultRow.get(generated)).values.single()
            assertEquals(record(20, "generated"), committedAdd.values)
            assertTrue(committedSeed.lastVersion > seed.version)
            assertEquals(committedSeed.lastVersion, committedAdd.firstVersion)

            val retryWire = proxy.observeNextExecute(dropResponse = false)
            val retry = withTimeout(15_000) { remote.executeAtomic(request) }
            assertEquals(AtomicStatus.Committed, retry.status)
            assertContentEquals(originallyEncoded, withTimeout(15_000) { retryWire.await() })
            val change = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(retry.responses[0]).statuses.single())
            val add = assertIs<AddSuccess<*>>(assertIs<AddResponse<*>>(retry.responses[1]).statuses.single())
            assertEquals(generated, add.key)
            assertEquals(committedSeed.lastVersion, change.version)
            assertEquals(committedAdd.firstVersion, add.version)
            assertEquals(retry, remote.executeAtomic(request))
            assertEquals(
                listOf(committedSeed, committedAdd),
                origin.execute(TransportFaultRow.get(seed.key, generated)).values,
            )
            assertEquals(
                setOf(seed.key, generated),
                origin.execute(TransportFaultRow.scan(allowTableScan = true)).values.map { it.key }.toSet(),
            )
            proxy.verifyForwarding()
        }
    }

    @Test
    fun truncatedOrderedFlowRebuildsWhileCommitsContinue() = runBoundedIntegrationTest {
        withFaultProxy { origin, proxy, remote ->
            val first = origin.addRow(10, "first")
            val second = origin.addRow(20, "second")
            val order = TransportFaultRow.rank.ref().ascending()
            suspend fun primaryView() = origin.execute(TransportFaultRow.scan(allowTableScan = true))
                .values.sortedBy { it.values { rank } }.take(2)
            coroutineScope {
                val updates = Channel<IsUpdateResponse<TransportFaultRow>>(Channel.UNLIMITED)
                val listener = launch {
                    remote.executeFlow(TransportFaultRow.scanUpdates(order = order, limit = 2u))
                        .collect { updates.send(it) }
                }
                var view = emptyList<ValuesWithMetaData<TransportFaultRow>>()
                suspend fun next() = withTimeout(15_000) { updates.receive() }.also {
                    view = processUpdateResponse(it, view)
                }
                val reconnect = proxy.holdFlowConnection(2)
                try {
                    assertEquals(listOf(first.key, second.key), assertIs<OrderedKeysUpdate<*>>(next()).keys)
                    for ((index, seed) in listOf(first, second).withIndex()) {
                        val addition = assertIs<AdditionUpdate<*>>(next())
                        assertEquals(seed.key, addition.key)
                        assertEquals(index, addition.insertionIndex)
                    }
                    assertEquals(primaryView(), view, "first opening")
                    assertEquals(1, proxy.flowConnectionCount)
                    val warm = origin.appendTo(first.key, "before-cut")
                    assertAppend(next(), first.key, 0, warm, "before-cut")
                    assertEquals(primaryView(), view, "first connection's live append")

                    val interruptedFrame = proxy.truncateNextFlowFrame()
                    origin.appendTo(first.key, "cut-frame")
                    assertTrue(withTimeout(15_000) { interruptedFrame.await() } > 1)
                    withTimeout(15_000) { reconnect.await() }
                    assertEquals(2, proxy.flowConnectionCount)

                    // Hold the second HTTP request before the server opens its replacement snapshot.
                    val moved = origin.execute(TransportFaultRow.change(
                        second.key.change(Change(TransportFaultRow.rank.ref() with 40))
                    )).statuses.single()
                    assertIs<ChangeSuccess<*>>(moved)
                    val newcomer = origin.addRow(5, "newcomer")
                    val during = origin.appendTo(first.key, "while-reconnecting")
                    val expected = primaryView()
                    assertEquals(listOf(newcomer.key, first.key), expected.map { it.key })
                    assertEquals(listOf("first", "before-cut", "cut-frame", "while-reconnecting"), expected[1].values { items })
                    proxy.allowFlowConnection(2)

                    val opening = assertIs<OrderedKeysUpdate<*>>(next())
                    assertEquals(expected.map { it.key }, opening.keys)
                    assertEquals(during, opening.version)
                    val reset = assertIs<InitialValuesUpdate<*>>(next())
                    assertEquals(opening.version, reset.version)
                    assertTrue(reset.values.isEmpty())
                    assertTrue(view.isEmpty())
                    for ((index, row) in expected.withIndex()) {
                        assertSnapshot(row, index, assertIs<AdditionUpdate<*>>(next()))
                    }
                    assertEquals(expected, view, "rebuilt view")
                    assertEquals(expected, remote.execute(TransportFaultRow.scan(order = order, limit = 2u)).values)

                    val after = origin.appendTo(first.key, "after-reconnect")
                    assertAppend(next(), first.key, 1, after, "after-reconnect")
                    assertEquals(primaryView(), view, "second connection's live append")
                    val marker = origin.appendTo(newcomer.key, "ordered-marker")
                    assertAppend(next(), newcomer.key, 0, marker, "ordered-marker")
                    assertEquals(primaryView(), view, "second connection's ordered marker")
                    assertEquals(2, proxy.flowConnectionCount)
                    assertEquals(
                        listOf("first", "before-cut", "cut-frame", "while-reconnecting", "after-reconnect"),
                        remote.execute(TransportFaultRow.get(first.key)).values.single().values { items },
                    )
                    proxy.verifyForwarding()
                } finally {
                    proxy.allowFlowConnection(2)
                    listener.cancelAndJoin()
                    updates.cancel()
                }
            }
        }
    }

    @Test
    fun interruptedOpeningReportsGapWhenItsIndexAnchorMoves() = assertInterruptedIndexStart(hardDelete = false)

    @Test
    fun interruptedOpeningReportsGapWhenItsIndexAnchorIsDeleted() = assertInterruptedIndexStart(hardDelete = true)

    @Test
    fun indexStartRetryUsesTheServerModelWhenTheClientOmitsItsIndex() = runBoundedIntegrationTest {
        withFaultProxy(model = IndexedSearchRow) { origin, proxy, remote ->
            val rows = (1..5).map { number ->
                IndexedSearchRow.create {
                    id with number
                    text with "hit-$number"
                }
            }
            val keys = rows.map(IndexedSearchRow::key)
            assertTrue(origin.execute(IndexedSearchRow.add(*rows.toTypedArray())).statuses.all { it is AddSuccess<*> })
            val cut = proxy.truncateNextFlowFrame(afterFrames = 2, holdCut = true)
            proxy.holdFlowConnection(2)
            val updates = Channel<IsUpdateResponse<LocalSearchRow>>(Channel.UNLIMITED)
            val listener = launch {
                try {
                    remote.executeFlow(LocalSearchRow.scanUpdates(
                        startKey = LocalSearchRow.key(keys[1].bytes), where = MatchesPrefix("text" with "hit-"),
                        limit = 2u, orderedKeys = emptyList(),
                    )).collect(updates::send)
                    updates.close()
                } catch (failure: Throwable) {
                    updates.close(failure)
                }
            }
            try {
                val opening = assertIs<OrderedKeysUpdate<*>>(withTimeout(15_000) { updates.receive() })
                assertEquals(keys.subList(1, 3), opening.keys)
                assertTrue(opening.sortingKeys != null)
                val row = assertIs<AdditionUpdate<LocalSearchRow>>(withTimeout(15_000) { updates.receive() })
                assertEquals(2, row.values { id })
                assertIs<ChangeSuccess<*>>(origin.execute(IndexedSearchRow.change(
                    keys[1].change(Change(IndexedSearchRow.text.ref() with "outside")),
                )).statuses.single())
                val expected = origin.execute(IndexedSearchRow.get(*keys.toTypedArray())).values
                    .filter { it.values { text }!!.startsWith("hit-") && it.values { text }!! >= "hit-2" }
                    .sortedBy { it.values { text } }.take(2).map { it.key }
                proxy.allowFlowConnection(2)
                proxy.allowFlowCut(1)
                assertTrue(withTimeout(15_000) { cut.await() } > 1)
                val received = withTimeout(15_000) { updates.receiveCatching() }
                (received.getOrNull() as? OrderedKeysUpdate)?.let {
                    assertEquals(expected.map { key -> key.toHex() }, it.keys.map { key -> key.toHex() },
                        "Reconnect widened the advertised index bound")
                }
                assertIs<UpdateStreamGapException>(received.exceptionOrNull())
                assertEquals(1, proxy.flowConnectionCount)
                proxy.verifyForwarding()
            } finally {
                proxy.allowFlowCut(1)
                proxy.allowFlowConnection(2)
                listener.cancelAndJoin()
                updates.cancel()
            }
        }
    }

    private fun assertInterruptedIndexStart(hardDelete: Boolean) = runBoundedIntegrationTest {
        withFaultProxy { origin, proxy, remote ->
            origin.addRow(10, "before-bound")
            val anchor = origin.addRow(20, "anchor")
            origin.addRow(30, "first")
            origin.addRow(40, "second")
            suspend fun primaryView() = origin.execute(TransportFaultRow.scan(allowTableScan = true)).values
                .filter { it.values { rank }!! >= 20 }.sortedBy { it.values { rank } }.take(2)

            val initial = primaryView()
            val interruptedFrame = proxy.truncateNextFlowFrame(afterFrames = 2, holdCut = true)
            proxy.holdFlowConnection(2)
            val updates = Channel<IsUpdateResponse<TransportFaultRow>>(Channel.UNLIMITED)
            val listener = launch {
                try {
                    remote.executeFlow(TransportFaultRow.scanUpdates(
                        startKey = anchor.key, order = TransportFaultRow.rank.ref().ascending(), limit = 2u,
                        orderedKeys = emptyList(),
                    )).collect(updates::send)
                    updates.close()
                } catch (failure: Throwable) {
                    updates.close(failure)
                }
            }
            try {
                val opening = assertIs<OrderedKeysUpdate<*>>(withTimeout(15_000) { updates.receive() })
                assertEquals(initial.map { it.key }, opening.keys)
                val first = withTimeout(15_000) { updates.receive() }
                assertSnapshot(initial.first(), 0, assertIs<AdditionUpdate<*>>(first))
                assertEquals(initial.take(1), processUpdateResponse(first, emptyList()))
                proxy.allowFlowCut(1)
                assertTrue(withTimeout(15_000) { interruptedFrame.await() } > 1)

                if (hardDelete) {
                    assertIs<DeleteSuccess<*>>(origin.execute(TransportFaultRow.delete(anchor.key, hardDelete = true)).statuses.single())
                } else {
                    assertIs<ChangeSuccess<*>>(origin.execute(TransportFaultRow.change(
                        anchor.key.change(Change(TransportFaultRow.rank.ref() with 50))
                    )).statuses.single())
                }
                val expected = primaryView()
                proxy.allowFlowConnection(2)
                val received = withTimeout(15_000) { updates.receiveCatching() }
                (received.getOrNull() as? OrderedKeysUpdate)?.let {
                    assertEquals(expected.map { row -> row.key }, it.keys, "Reconnect changed the opening index bound")
                }
                assertIs<UpdateStreamGapException>(received.exceptionOrNull())
                assertEquals(1, proxy.flowConnectionCount)
                proxy.verifyForwarding()
            } finally {
                proxy.allowFlowCut(1)
                proxy.allowFlowConnection(2)
                listener.cancelAndJoin()
                updates.cancel()
            }
        }
    }

    @Test
    fun primaryKeyStartSurvivesASecondInterruptedOpening() = assertStableStartRecovery(useEqualityIndex = false)

    @Test
    fun equalityBoundIndexStartSurvivesASecondInterruptedOpening() = assertStableStartRecovery(useEqualityIndex = true)

    private fun assertStableStartRecovery(useEqualityIndex: Boolean) = runBoundedIntegrationTest {
        withFaultProxy(retryAttempts = 2u) { origin, proxy, remote ->
            repeat(4) { origin.addRow(if (useEqualityIndex) 1 else it, "seed-$it") }
            val seed = origin.execute(TransportFaultRow.scan(allowTableScan = true)).values.sortedBy { it.key }
            val anchor = seed.first().key
            val where = if (useEqualityIndex) Equals(TransportFaultRow.rank.ref() with 1) else null
            suspend fun primaryView() = origin.execute(TransportFaultRow.scan(allowTableScan = true)).values
                .filter { it.key >= anchor }.sortedBy { it.key }.take(2)

            val firstCut = proxy.truncateNextFlowFrame(connection = 1, afterFrames = 2, holdCut = true)
            val secondCut = proxy.truncateNextFlowFrame(connection = 2, afterFrames = 2, holdCut = true)
            val secondConnection = proxy.holdFlowConnection(2)
            val thirdConnection = proxy.holdFlowConnection(3)
            val updates = Channel<IsUpdateResponse<TransportFaultRow>>(Channel.UNLIMITED)
            val listener = launch {
                remote.executeFlow(TransportFaultRow.scanUpdates(
                    startKey = anchor, where = where, order = Order.ascending, limit = 2u, orderedKeys = emptyList(),
                )).collect(updates::send)
            }
            var view = emptyList<ValuesWithMetaData<TransportFaultRow>>()
            suspend fun next(expected: List<ValuesWithMetaData<TransportFaultRow>>) = withTimeout(15_000) { updates.receive() }.also {
                view = processUpdateResponse(it, view)
                assertEquals(expected, view)
            }
            suspend fun assertOpening(expected: List<ValuesWithMetaData<TransportFaultRow>>, retry: Boolean) {
                val opening = assertIs<OrderedKeysUpdate<*>>(next(view))
                assertEquals(expected.map { it.key }, opening.keys)
                assertEquals(useEqualityIndex, opening.sortingKeys != null)
                if (retry) assertIs<InitialValuesUpdate<*>>(next(emptyList()))
                assertSnapshot(expected.first(), 0, assertIs<AdditionUpdate<*>>(next(expected.take(1))))
            }
            try {
                assertOpening(seed.take(2), retry = false)
                proxy.allowFlowCut(1)
                assertTrue(withTimeout(15_000) { firstCut.await() } > 1)
                withTimeout(15_000) { secondConnection.await() }
                assertIs<DeleteSuccess<*>>(origin.execute(TransportFaultRow.delete(anchor, hardDelete = true)).statuses.single())
                val rebuilt = primaryView()
                proxy.allowFlowConnection(2)

                assertOpening(rebuilt, retry = true)
                proxy.allowFlowCut(2)
                assertTrue(withTimeout(15_000) { secondCut.await() } > 1)
                withTimeout(15_000) { thirdConnection.await() }
                val head = rebuilt.first().key
                origin.appendTo(head, "during-second-cut")
                val finalOpening = primaryView()
                proxy.allowFlowConnection(3)

                assertOpening(finalOpening, retry = true)
                assertSnapshot(finalOpening[1], 1, assertIs<AdditionUpdate<*>>(next(finalOpening)))
                val after = origin.appendTo(head, "after-reconnect")
                assertAppend(next(primaryView()), head, 0, after, "after-reconnect")
                assertEquals(3, proxy.flowConnectionCount)
                proxy.verifyForwarding()
            } finally {
                proxy.allowFlowCut(1)
                proxy.allowFlowCut(2)
                proxy.allowFlowConnection(2)
                proxy.allowFlowConnection(3)
                listener.cancelAndJoin()
                updates.cancel()
            }
        }
    }

    private suspend fun withFaultProxy(
        retryAttempts: UInt = 1u,
        model: IsRootDataModel = TransportFaultRow,
        test: suspend (InMemoryDataStore, LoopbackRemoteFaultProxy, RemoteDataStore) -> Unit,
    ) {
        val origin = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        try {
            val originPort = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val server = RemoteStoreServer(origin).start(
                "127.0.0.1", originPort, wait = false, config = RemoteStoreServerConfig(flowHeartbeatMillis = null),
            )
            try {
                LoopbackRemoteFaultProxy(originPort).use { proxy ->
                    val remote = RemoteDataStore.connect(RemoteStoreConfig(
                        baseUrl = proxy.baseUrl,
                        flowRetryPolicy = RemoteFlowRetryPolicy(
                            maxReconnectAttempts = retryAttempts, initialDelayMillis = 0, maxDelayMillis = 0,
                        ),
                    ))
                    try {
                        test(origin, proxy, remote)
                    } finally {
                        remote.close()
                    }
                }
            } finally {
                server.stop(0, 1_000)
            }
        } finally {
            origin.close()
        }
    }

    private fun record(rank: Int, item: String) = TransportFaultRow.create {
        TransportFaultRow.rank with rank
        items with listOf(item)
    }

    private fun append(item: String) = ListChange(TransportFaultRow.items.ref().change(addValuesToEnd = listOf(item)))

    private suspend fun InMemoryDataStore.addRow(rank: Int, item: String): AddSuccess<TransportFaultRow> =
        assertIs<AddSuccess<TransportFaultRow>>(execute(TransportFaultRow.add(record(rank, item))).statuses.single())

    private suspend fun InMemoryDataStore.appendTo(key: Key<TransportFaultRow>, item: String): ULong =
        assertIs<ChangeSuccess<*>>(execute(TransportFaultRow.change(key.change(append(item)))).statuses.single()).version

    private fun assertAppend(
        update: IsUpdateResponse<TransportFaultRow>, key: Key<TransportFaultRow>, index: Int, version: ULong, item: String,
    ) {
        val change = assertIs<ChangeUpdate<TransportFaultRow>>(update)
        assertEquals(key, change.key)
        assertEquals(index, change.index)
        assertEquals(version, change.version)
        assertEquals(listOf(append(item)), change.changes)
    }

    private fun assertSnapshot(expected: ValuesWithMetaData<TransportFaultRow>, index: Int, snapshot: AdditionUpdate<*>) {
        assertEquals(expected.key, snapshot.key)
        assertEquals(expected.values, snapshot.values)
        assertEquals(expected.firstVersion, snapshot.firstVersion)
        assertEquals(expected.lastVersion, snapshot.recordVersion ?: snapshot.version)
        assertEquals(index, snapshot.insertionIndex)
        assertFalse(snapshot.isDeleted)
    }
}
