package maryk.datastore.test

import kotlinx.datetime.LocalDateTime
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Not
import maryk.core.query.orders.Order.Companion.descending
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.lib.extensions.compare.compareTo
import maryk.test.models.TestMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.expect
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val t0 = TestMarykModel.create {
    string with "ha world 1"
    int with 0
    uint with 67u
    bool with true
    double with 2323.3
    dateTime with LocalDateTime(1989, 9, 8, 0, 0)
}
val t1 = TestMarykModel.create {
    string with "ha world 2"
    int with -10
    uint with 69u
    bool with false
    double with 0.1
    dateTime with LocalDateTime(2001, 4, 2, 0, 0)
}
val t2 = TestMarykModel.create {
    string with "ha world 3"
    int with 2
    uint with 1244u
    bool with true
    double with 444.0
    dateTime with LocalDateTime(2005, 11, 30, 0, 0)
}
val t3 = TestMarykModel.create {
    string with "ha world 4"
    int with -5
    uint with 52323u
    bool with false
    double with 2333.0
    dateTime with LocalDateTime(2012, 1, 28, 0, 0)
}
val t4 = TestMarykModel.create {
    string with "ha world 5"
    int with 4
    uint with 234234u
    bool with true
    double with 232523.3
    dateTime with LocalDateTime(2020, 3, 23, 0, 0)
}

class DataStoreScanUpdatesAndFlowTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val testKeys = mutableListOf<Key<TestMarykModel>>()
    private var lowestVersion = ULong.MAX_VALUE
    private var highestInitVersion = ULong.MIN_VALUE

    override val allTests = mapOf(
        "executeSimpleScanUpdatesRequest" to ::executeSimpleScanUpdatesRequest,
        "executeSimpleScanUpdatesRequestWithUpdateHistoryIndex" to ::executeSimpleScanUpdatesRequestWithUpdateHistoryIndex,
        "executeHistoryStyleScanUpdatesRequestFallsBackWithoutUpdateHistoryIndex" to ::executeHistoryStyleScanUpdatesRequestFallsBackWithoutUpdateHistoryIndex,
        "executeOrderedScanUpdatesRequest" to ::executeOrderedScanUpdatesRequest,
        "executeLimitedScanValuesAsFlowRefillsAfterDeletingOnlyVisibleKey" to ::executeLimitedScanValuesAsFlowRefillsAfterDeletingOnlyVisibleKey,
        "executeLimitedScanValuesAsFlowIgnoresAddAfterWindow" to ::executeLimitedScanValuesAsFlowIgnoresAddAfterWindow,
        "executeLimitedTableScanFlowRefillsValueThatEnteredAfterInitialScan" to ::executeLimitedTableScanFlowRefillsValueThatEnteredAfterInitialScan,
        "executeLimitedTableScanFlowEvictsLastValueWhenEarlierValueEnters" to ::executeLimitedTableScanFlowEvictsLastValueWhenEarlierValueEnters,
        "executeScanValuesAsFlowRequest" to ::executeScanValuesAsFlowRequest,
        "executeLiveScanIgnoresInitiallyDeletedReplicatedAddition" to ::executeLiveScanIgnoresInitiallyDeletedReplicatedAddition,
        "uncollectedFlowDoesNotBlockWritesOrLaterListeners" to ::uncollectedFlowDoesNotBlockWritesOrLaterListeners,
        "returnedFlowGivesConcurrentCollectorsIndependentListeners" to ::returnedFlowGivesConcurrentCollectorsIndependentListeners,
        "executeScanValuesAsFlowRequestWithUpdateHistoryIndexRefill" to ::executeScanValuesAsFlowRequestWithUpdateHistoryIndexRefill,
        "executeScanChangesAsFlowRequest" to ::executeScanChangesAsFlowRequest,
        "executeScanChangesFlowTracksKeyWithEmptyInitialHistory" to ::executeScanChangesFlowTracksKeyWithEmptyInitialHistory,
        "executeScanUpdatesAsFlowRequest" to ::executeScanUpdatesAsFlowRequest,
        "executeScanUpdatesAsFlowRequestWithUpdateHistoryIndex" to ::executeScanUpdatesAsFlowRequestWithUpdateHistoryIndex,
        "executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexTracksNewTopKey" to ::executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexTracksNewTopKey,
        "executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexStartKey" to ::executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexStartKey,
        "executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexRefillsAfterDeletion" to ::executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexRefillsAfterDeletion,
        "executeScanUpdatesAsFlowWithMutableWhereRequest" to ::executeScanUpdatesAsFlowWithMutableWhereRequest,
        "executeScanUpdatesIncludingInitValuesAsFlowRequest" to ::executeScanUpdatesIncludingInitValuesAsFlowRequest,
        "executeScanUpdatesAsFlowWithSelectRequest" to ::executeScanUpdatesAsFlowWithSelectRequest,
        "executeReversedScanUpdatesAsFlowRequest" to ::executeReversedScanUpdatesAsFlowRequest,
        "executeOrderedScanUpdatesAsFlowRequest" to ::executeOrderedScanUpdatesAsFlowRequest,
        "executeReverseOrderedScanUpdatesAsFlowRequest" to ::executeReverseOrderedScanUpdatesAsFlowRequest,
        "executeEmptyIndexedScanValuesAsFlowAddsChangedValue" to ::executeEmptyIndexedScanValuesAsFlowAddsChangedValue,
        "executeIndexedScanValuesFlowAdmitsMutableFilterMatch" to ::executeIndexedScanValuesFlowAdmitsMutableFilterMatch,
        "executeProjectedOrderedLimitedScanFlowMaintainsWindow" to ::executeProjectedOrderedLimitedScanFlowMaintainsWindow,
        "executeOrderedScanValuesAsFlowAddsNewTopValue" to ::executeOrderedScanValuesAsFlowAddsNewTopValue,
        "executeReverseOrderedScanValuesAsFlowAddsNewTopValue" to ::executeReverseOrderedScanValuesAsFlowAddsNewTopValue
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            TestMarykModel.add(t0, t1, t2, t3, t4)
        )
        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<TestMarykModel>>(status)
            testKeys.add(response.key)
            if (response.version < lowestVersion) {
                // Add lowest version for scan test
                lowestVersion = response.version
            }
            if (response.version > highestInitVersion) {
                highestInitVersion = response.version
            }
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            TestMarykModel.delete(*testKeys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        testKeys.clear()
        lowestVersion = ULong.MAX_VALUE
        highestInitVersion = ULong.MIN_VALUE
    }

    private suspend fun executeLiveScanIgnoresInitiallyDeletedReplicatedAddition() {
        val deletedValues = TestMarykModel.create {
            string with "ha replicated deleted"
            int with 99
            uint with 900_001u
            bool with true
            double with 1.0
            dateTime with LocalDateTime(2026, 9, 5, 0, 0)
        }
        val key = TestMarykModel.key(deletedValues)
        try {
            updateListenerTester(
                dataStore,
                TestMarykModel.scan(allowTableScan = true),
                2
            ) { responses ->
                assertIs<InitialValuesUpdate<*>>(responses[0].await())

                dataStore.processUpdate(
                    UpdateResponse(
                        TestMarykModel,
                        AdditionUpdate(key, 10uL, 10uL, 0, true, deletedValues),
                    )
                )

                val unexpectedResponse = withContext(Dispatchers.Default.limitedParallelism(1)) {
                    withTimeoutOrNull(250.milliseconds) { responses[1].await() }
                }
                assertNull(unexpectedResponse)
            }
        } finally {
            dataStore.execute(TestMarykModel.delete(key, hardDelete = true))
        }
    }

    private suspend fun uncollectedFlowDoesNotBlockWritesOrLaterListeners() {
        dataStore.executeFlow(TestMarykModel.scan(allowTableScan = true))

        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(30.seconds) {
                repeat(140) { index ->
                    val response = dataStore.execute(
                        TestMarykModel.add(
                            TestMarykModel.create {
                                string with "ha$index"
                                int with 0
                                uint with (1_000_000u + index.toUInt())
                                bool with true
                                double with index.toDouble()
                                dateTime with LocalDateTime(2026, 7, 9, 0, 0)
                            }
                        )
                    )
                    testKeys += assertStatusIs<AddSuccess<TestMarykModel>>(response.statuses.single()).key
                }

                dataStore.executeFlow(TestMarykModel.scan(allowTableScan = true))
                dataStore.closeAllListeners()
            }
        }
    }

    private suspend fun returnedFlowGivesConcurrentCollectorsIndependentListeners() = coroutineScope {
        val flow = dataStore.executeFlow(TestMarykModel.scan(allowTableScan = true))
        val firstResponses = Channel<IsUpdateResponse<TestMarykModel>>(3)
        val secondResponses = Channel<IsUpdateResponse<TestMarykModel>>(3)
        val firstCollector = launch { flow.collect(firstResponses::send) }
        val secondCollector = launch { flow.collect(secondResponses::send) }

        suspend fun receive(responseChannel: Channel<IsUpdateResponse<TestMarykModel>>) =
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5.seconds) { responseChannel.receive() }
            }

        try {
            assertIs<InitialValuesUpdate<*>>(receive(firstResponses))
            assertIs<InitialValuesUpdate<*>>(receive(secondResponses))

            val firstLiveValue = TestMarykModel.create {
                string with "ha live collector 1"
                int with 0
                uint with 1_100_000u
                bool with true
                double with 0.0
                dateTime with LocalDateTime(2026, 7, 9, 0, 0)
            }
            dataStore.execute(TestMarykModel.add(firstLiveValue)).also {
                testKeys += assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.single()).key
            }

            assertIs<AdditionUpdate<*>>(receive(firstResponses)).also {
                assertEquals(firstLiveValue, it.values)
            }
            assertIs<AdditionUpdate<*>>(receive(secondResponses)).also {
                assertEquals(firstLiveValue, it.values)
            }

            firstCollector.cancelAndJoin()

            val secondLiveValue = TestMarykModel.create {
                string with "ha live collector 2"
                int with 0
                uint with 1_100_001u
                bool with true
                double with 0.0
                dateTime with LocalDateTime(2026, 7, 9, 0, 0)
            }
            dataStore.execute(TestMarykModel.add(secondLiveValue)).also {
                testKeys += assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.single()).key
            }

            assertIs<AdditionUpdate<*>>(receive(secondResponses)).also {
                assertEquals(secondLiveValue, it.values)
            }
        } finally {
            firstCollector.cancelAndJoin()
            secondCollector.cancelAndJoin()
            dataStore.closeAllListeners()
        }
    }

    private suspend fun executeSimpleScanUpdatesRequest() {
        val scanResponse = dataStore.execute(
            TestMarykModel.scanUpdates(startKey = testKeys[1])
        )

        expect(5) { scanResponse.updates.size }

        assertIs<OrderedKeysUpdate<TestMarykModel>>(scanResponse.updates[0]).apply {
            assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), keys)
            assertNull(sortingKeys)
            assertEquals(highestInitVersion, version)
        }

        assertIs<AdditionUpdate<TestMarykModel>>(scanResponse.updates[1]).apply {
            assertEquals(testKeys[1], key)
            assertEquals(t1, values)
        }

        assertIs<AdditionUpdate<TestMarykModel>>(scanResponse.updates[4]).apply {
            assertEquals(testKeys[4], key)
            assertEquals(t4, values)
        }
    }

    private suspend fun executeOrderedScanUpdatesRequest() {
        val scanResponse = dataStore.execute(
            TestMarykModel.scanUpdates(
                startKey = testKeys[1],
                order = TestMarykModel.ref { int }.ascending(),
                limit = 2u,
                includeStart = false
            )
        )

        expect(3) { scanResponse.updates.size }

        assertIs<OrderedKeysUpdate<TestMarykModel>>(scanResponse.updates[0]).apply {
            assertEquals(listOf(testKeys[3], testKeys[0]), keys)
            assertEquals(highestInitVersion, version)
        }

        assertIs<AdditionUpdate<TestMarykModel>>(scanResponse.updates[1]).apply {
            assertEquals(testKeys[3], key)
            assertEquals(t3, values)
        }

        assertIs<AdditionUpdate<TestMarykModel>>(scanResponse.updates[2]).apply {
            assertEquals(testKeys[0], key)
            assertEquals(t0, values)
        }
    }

    private suspend fun executeSimpleScanUpdatesRequestWithUpdateHistoryIndex() {
        if (!dataStore.keepUpdateHistoryIndex) return

        val change1 = Change(TestMarykModel.ref { string } with "ha history 1")
        assertStatusIs<ChangeSuccess<*>>(
            dataStore.execute(TestMarykModel.change(testKeys[1].change(change1))).statuses.first()
        )

        val change2 = Change(TestMarykModel.ref { string } with "ha history 2")
        assertStatusIs<ChangeSuccess<*>>(
            dataStore.execute(TestMarykModel.change(testKeys[3].change(change2))).statuses.first()
        )

        val scanResponse = dataStore.execute(
            TestMarykModel.scanUpdates(limit = 3u)
        )
        val orderedKeys = assertIs<OrderedKeysUpdate<TestMarykModel>>(scanResponse.updates[0]).keys

        assertIs<FetchByUpdateHistoryIndex>(scanResponse.dataFetchType)
        assertEquals(3, orderedKeys.size)
        assertEquals(setOf(testKeys[1], testKeys[3]), orderedKeys.take(2).toSet())
        assertTrue(orderedKeys[2] in setOf(testKeys[0], testKeys[2], testKeys[4]))

        val additionUpdates = scanResponse.updates.drop(1).filterIsInstance<AdditionUpdate<TestMarykModel>>()
        assertEquals(3, additionUpdates.size)
        assertEquals(orderedKeys.toSet(), additionUpdates.map { it.key }.toSet())
    }

    private suspend fun executeHistoryStyleScanUpdatesRequestFallsBackWithoutUpdateHistoryIndex() {
        if (dataStore.keepUpdateHistoryIndex) return

        val change = Change(TestMarykModel.ref { string } with "ha history change update")
        assertStatusIs<ChangeSuccess<*>>(
            dataStore.execute(TestMarykModel.change(testKeys[1].change(change))).statuses.first()
        )

        val scanResponse = dataStore.execute(
            TestMarykModel.scanUpdates(
                fromVersion = highestInitVersion + 1uL,
                limit = 3u
            )
        )

        assertTrue(scanResponse.dataFetchType !is FetchByUpdateHistoryIndex)
        val orderedKeys = assertIs<OrderedKeysUpdate<TestMarykModel>>(scanResponse.updates.first()).keys
        assertIs<ChangeUpdate<TestMarykModel>>(scanResponse.updates[1]).apply {
            assertEquals(testKeys[1], key)
            assertEquals(listOf(change), changes)
            assertEquals(orderedKeys.indexOf(key), index)
        }
    }

    private suspend fun executeScanValuesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scan(
                startKey = testKeys[1]
            ),
            2
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), values.map { it.key })
                assertEquals(highestInitVersion, version)
            }

            val change = Change(TestMarykModel.ref { string } with "ha new message for values")
            dataStore.execute(TestMarykModel.change(
                testKeys[1].change(change)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate = responses[1].await()
            assertIs<ChangeUpdate<*>>(changeUpdate).apply {
                assertEquals(testKeys[1], key)
                assertEquals(listOf(change), changes)
            }
        }
    }

    private suspend fun executeLimitedScanValuesAsFlowRefillsAfterDeletingOnlyVisibleKey() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scan(limit = 1u),
            3
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[0]), values.map { it.key })
            }

            dataStore.execute(TestMarykModel.delete(testKeys[0], hardDelete = true)).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            assertIs<RemovalUpdate<*>>(responses[1].await()).apply {
                assertEquals(testKeys[0], key)
                assertEquals(HardDelete, reason)
            }

            assertIs<AdditionUpdate<TestMarykModel>>(responses[2].await()).apply {
                assertEquals(testKeys[1], key)
                assertEquals(t1, values)
                assertEquals(0, insertionIndex)
            }

            testKeys.removeAt(0)
        }
    }

    private suspend fun executeLimitedScanValuesAsFlowIgnoresAddAfterWindow() = coroutineScope {
        val responses = Channel<IsUpdateResponse<TestMarykModel>>(2)
        val listenJob = launch {
            dataStore.executeFlow(TestMarykModel.scan(limit = 2u)).collect {
                responses.send(it)
            }
        }

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            assertIs<InitialValuesUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(listOf(testKeys[0], testKeys[1]), values.map { it.key })
            }

            val newDataObject = TestMarykModel.create {
                string with "ha after window"
                int with 6
                uint with 999999u
                bool with true
                double with 10.0
                dateTime with LocalDateTime(2026, 5, 12, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(newDataObject)).also {
                testKeys.add(assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.first()).key)
            }

            val unexpectedResponse = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeoutOrNull(250.milliseconds) { responses.receive() }
            }
            assertNull(unexpectedResponse)
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeLimitedTableScanFlowRefillsValueThatEnteredAfterInitialScan() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scan(
                where = Equals(TestMarykModel.ref { string } with "ha world 1"),
                limit = 1u,
                allowTableScan = true
            ),
            3
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[0]), values.map { it.key })
            }

            assertStatusIs<ChangeSuccess<*>>(
                dataStore.execute(
                    TestMarykModel.change(
                        testKeys[1].change(Change(TestMarykModel.ref { string } with "ha world 1"))
                    )
                ).statuses.single()
            )
            assertStatusIs<ChangeSuccess<*>>(
                dataStore.execute(
                    TestMarykModel.change(
                        testKeys[0].change(Change(TestMarykModel.ref { string } with "ha outside flow"))
                    )
                ).statuses.single()
            )

            assertIs<RemovalUpdate<*>>(responses[1].await()).apply {
                assertEquals(testKeys[0], key)
                assertEquals(NotInRange, reason)
            }
            assertIs<AdditionUpdate<*>>(responses[2].await()).apply {
                assertEquals(testKeys[1], key)
                assertEquals(0, insertionIndex)
            }
        }
    }

    private suspend fun executeLimitedTableScanFlowEvictsLastValueWhenEarlierValueEnters() {
        val orderedKeys = testKeys.sortedWith { left, right -> left.bytes compareTo right.bytes }
        val earlierKey = orderedKeys.first()
        val laterKey = orderedKeys.last()

        dataStore.execute(
            TestMarykModel.change(
                earlierKey.change(Change(TestMarykModel.ref { string } with "ha outside limit")),
                laterKey.change(Change(TestMarykModel.ref { string } with "ha inside limit"))
            )
        )

        updateListenerTester(
            dataStore,
            TestMarykModel.scan(
                where = Equals(TestMarykModel.ref { string } with "ha inside limit"),
                limit = 1u,
                allowTableScan = true
            ),
            3
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(laterKey), values.map { it.key })
            }

            assertStatusIs<ChangeSuccess<*>>(
                dataStore.execute(
                    TestMarykModel.change(
                        earlierKey.change(Change(TestMarykModel.ref { string } with "ha inside limit"))
                    )
                ).statuses.single()
            )

            assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
                assertEquals(earlierKey, key)
                assertEquals(0, insertionIndex)
            }
            assertIs<RemovalUpdate<*>>(responses[2].await()).apply {
                assertEquals(laterKey, key)
                assertEquals(NotInRange, reason)
            }
        }
    }

    private suspend fun executeEmptyIndexedScanValuesAsFlowAddsChangedValue() = coroutineScope {
        val responses = Channel<IsUpdateResponse<TestMarykModel>>(2)
        val listenJob = launch {
            dataStore.executeFlow(
                TestMarykModel.scan(
                    where = Equals(TestMarykModel.ref { int } with 6),
                    order = TestMarykModel.ref { int }.ascending(),
                    limit = 2u
                )
            ).collect {
                responses.send(it)
            }
        }

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            assertIs<InitialValuesUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(emptyList(), values.map { it.key })
            }

            val change = Change(TestMarykModel.ref { int } with 6)
            dataStore.execute(TestMarykModel.change(testKeys[4].change(change))).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            assertIs<AdditionUpdate<TestMarykModel>>(receiveRealTimeResponse()).apply {
                assertEquals(testKeys[4], key)
                assertEquals(0, insertionIndex)
            }
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeOrderedScanValuesAsFlowAddsNewTopValue() = coroutineScope {
        val responses = Channel<IsUpdateResponse<TestMarykModel>>(3)
        val listenJob = launch {
            dataStore.executeFlow(
                TestMarykModel.scan(
                    order = TestMarykModel.ref { int }.ascending(),
                    limit = 2u
                )
            ).collect {
                responses.send(it)
            }
        }

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            assertIs<InitialValuesUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(listOf(testKeys[1], testKeys[3]), values.map { it.key })
            }

            val newDataObject = TestMarykModel.create {
                string with "ha new top"
                int with -20
                uint with 999998u
                bool with true
                double with 11.0
                dateTime with LocalDateTime(2026, 5, 12, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(newDataObject)).also {
                testKeys.add(assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.first()).key)
            }

            assertIs<AdditionUpdate<TestMarykModel>>(receiveRealTimeResponse()).apply {
                assertEquals(newDataObject, values)
                assertEquals(0, insertionIndex)
            }

            assertIs<RemovalUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(testKeys[3], key)
                assertEquals(NotInRange, reason)
            }
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeReverseOrderedScanValuesAsFlowAddsNewTopValue() = coroutineScope {
        val responses = Channel<IsUpdateResponse<TestMarykModel>>(3)
        val listenJob = launch {
            dataStore.executeFlow(
                TestMarykModel.scan(
                    order = TestMarykModel.ref { int }.descending(),
                    limit = 2u
                )
            ).collect {
                responses.send(it)
            }
        }

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            assertIs<InitialValuesUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(listOf(testKeys[4], testKeys[2]), values.map { it.key })
            }

            val newDataObject = TestMarykModel.create {
                string with "ha new reverse top"
                int with 6
                uint with 999999u
                bool with false
                double with 12.0
                dateTime with LocalDateTime(2026, 5, 13, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(newDataObject)).also {
                testKeys.add(assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.first()).key)
            }

            val newKey = testKeys.last()

            assertIs<AdditionUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(newKey, key)
                assertEquals(newDataObject, values)
                assertEquals(0, insertionIndex)
            }

            assertIs<RemovalUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(testKeys[2], key)
                assertEquals(NotInRange, reason)
            }
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeScanValuesAsFlowRequestWithUpdateHistoryIndexRefill() {
        if (!dataStore.keepUpdateHistoryIndex) return

        val change = Change(TestMarykModel.ref { string } with "ha refill ordering")
        dataStore.execute(TestMarykModel.change(testKeys[4].change(change))).also {
            assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
        }

        updateListenerTester(
            dataStore,
            TestMarykModel.scan(limit = 2u),
            3
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[0], testKeys[1]), values.map { it.key })
            }

            dataStore.execute(TestMarykModel.delete(testKeys[0], hardDelete = true)).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            assertIs<RemovalUpdate<*>>(responses[1].await()).apply {
                assertEquals(testKeys[0], key)
                assertEquals(HardDelete, reason)
            }

            assertIs<AdditionUpdate<TestMarykModel>>(responses[2].await()).apply {
                assertEquals(testKeys[2], key)
                assertEquals(t2, values)
            }

            testKeys.removeAt(0)
        }
    }

    private suspend fun executeScanChangesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanChanges(
                startKey = testKeys[1]
            ),
            2
        ) { responses ->
            assertIs<InitialChangesUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), changes.map { it.key })
                assertEquals(highestInitVersion, version)
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha new message for change")
            dataStore.execute(TestMarykModel.change(
                testKeys[1].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[1].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[1], key)
                assertEquals(listOf(change1), changes)
            }
        }
    }

    private suspend fun executeScanChangesFlowTracksKeyWithEmptyInitialHistory() = updateListenerTester(
        dataStore,
        TestMarykModel.scanChanges(
            limit = 2u,
            fromVersion = highestInitVersion + 1uL
        ),
        2
    ) { responses ->
        assertIs<InitialChangesUpdate<*>>(responses[0].await()).apply {
            assertEquals(emptyList(), changes)
        }

        val change = Change(TestMarykModel.ref { string } with "ha after empty scan history")
        dataStore.execute(TestMarykModel.change(testKeys[0].change(change)))

        assertIs<ChangeUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change), changes)
        }
    }

    private suspend fun executeIndexedScanValuesFlowAdmitsMutableFilterMatch() = updateListenerTester(
        dataStore,
        TestMarykModel.scan(
            where = Equals(TestMarykModel.ref { string } with "ha target"),
            order = TestMarykModel.ref { int }.ascending(),
            limit = 2u
        ),
        2
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
            assertEquals(emptyList(), values)
        }

        dataStore.execute(
            TestMarykModel.change(
                testKeys[0].change(Change(TestMarykModel.ref { string } with "ha target"))
            )
        )

        assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(0, insertionIndex)
        }
    }

    private suspend fun executeProjectedOrderedLimitedScanFlowMaintainsWindow() = updateListenerTester(
        dataStore,
        TestMarykModel.scan(
            select = TestMarykModel.graph { listOf(string) },
            order = TestMarykModel.ref { int }.ascending(),
            limit = 2u
        ),
        3
    ) { responses ->
        assertIs<InitialValuesUpdate<TestMarykModel>>(responses[0].await()).apply {
            assertEquals(listOf(testKeys[1], testKeys[3]), values.map { it.key })
            assertEquals(
                listOf(
                    TestMarykModel.create(setDefaults = false) { string with "ha world 2" },
                    TestMarykModel.create(setDefaults = false) { string with "ha world 4" }
                ),
                values.map { it.values }
            )
        }

        val addedKey = assertStatusIs<AddSuccess<TestMarykModel>>(
            dataStore.execute(
                TestMarykModel.add(
                    TestMarykModel.create {
                        string with "ha projected middle"
                        int with -7
                        uint with 9001u
                        bool with true
                        double with 1.0
                        dateTime with LocalDateTime(2026, 8, 31, 0, 0)
                    }
                )
            ).statuses.single()
        ).key
        testKeys += addedKey

        assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
            assertEquals(addedKey, key)
            assertEquals(1, insertionIndex)
        }
        assertIs<RemovalUpdate<*>>(responses[2].await()).apply {
            assertEquals(testKeys[3], key)
            assertEquals(NotInRange, reason)
        }
    }

    private suspend fun executeScanUpdatesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[1],
                fromVersion = highestInitVersion + 1uL,
                orderedKeys = listOf(testKeys[0], testKeys[1], testKeys[2], testKeys[4])
            ),
            13
        ) { responses ->
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), keys)
                assertEquals(highestInitVersion, version)
            }

            // The opening clears every declared key, then rebuilds the new window.
            for ((position, expectedKey) in listOf(testKeys[0], testKeys[1], testKeys[2], testKeys[4]).withIndex()) {
                assertIs<RemovalUpdate<*>>(responses[1 + position].await()).apply {
                    assertEquals(expectedKey, key)
                    assertEquals(NotInRange, reason)
                    assertEquals(highestInitVersion, version)
                }
            }

            for ((position, expectedKey) in testKeys.subList(1, 5).withIndex()) {
                assertIs<AdditionUpdate<*>>(responses[5 + position].await()).apply {
                    assertEquals(expectedKey, key)
                    assertEquals(highestInitVersion, version)
                    assertEquals(position, insertionIndex)
                    if (expectedKey == testKeys[3]) assertEquals<Values<*>>(t3, values)
                }
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha new message 1")
            dataStore.execute(TestMarykModel.change(
                testKeys[1].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[9].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[1], key)
                assertEquals(listOf(change1), changes)
            }

            // Ignored change because scan starts at later key,
            // next response should be for next change
            dataStore.execute(TestMarykModel.change(
                testKeys[0].change(
                    Change(TestMarykModel.ref { string } with "ha newer message 3")
                )
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val change2 = Change(TestMarykModel.ref { string } with "ha newer message 3")
            dataStore.execute(TestMarykModel.change(
                testKeys[2].change(change2)
            ))

            val changeUpdate2 = responses[10].await()
            assertIs<ChangeUpdate<*>>(changeUpdate2).apply {
                assertEquals(testKeys[2], key)
                assertEquals(listOf(change2), changes)
                assertEquals(1, index)
            }

            dataStore.execute(TestMarykModel.delete(testKeys[2], hardDelete = true)).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            val removalUpdate1 = responses[11].await()
            assertIs<RemovalUpdate<*>>(removalUpdate1).apply {
                assertEquals(testKeys[2], key)
                assertEquals(HardDelete, reason)
            }

            val newDataObject = TestMarykModel.create {
                string with "ha world 6"
                int with 6
                uint with 23425u
                bool with true
                double with 6968798.37465
                dateTime with LocalDateTime(1922, 12, 23, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(
                newDataObject
            )).also {
                assertStatusIs<AddSuccess<*>>(it.statuses.first())
            }

            val additionUpdate = responses[12].await()
            assertIs<AdditionUpdate<TestMarykModel>>(additionUpdate).apply {
                assertEquals(newDataObject, values)
                assertEquals(1, insertionIndex)
                testKeys.add(key)
            }

            // Delete all keys of removed items
            testKeys.removeAt(2)
        }
    }

    private suspend fun executeScanUpdatesAsFlowRequestWithUpdateHistoryIndex() {
        if (!dataStore.keepUpdateHistoryIndex) return

        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                limit = 5u
            ),
            2
        ) { responses ->
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[4], testKeys[3], testKeys[2], testKeys[1], testKeys[0]), keys)
                assertEquals(highestInitVersion, version)
            }

            val change = Change(TestMarykModel.ref { string } with "ha history flow")
            dataStore.execute(TestMarykModel.change(testKeys[1].change(change))).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            assertIs<ChangeUpdate<*>>(responses[1].await()).apply {
                assertEquals(testKeys[1], key)
                assertEquals(0, index)
                assertEquals(listOf(change), changes)
            }
        }
    }

    private suspend fun executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexTracksNewTopKey() = coroutineScope {
        if (!dataStore.keepUpdateHistoryIndex) return@coroutineScope

        val responses = Channel<IsUpdateResponse<TestMarykModel>>(8)
        val listenerSetupComplete = Channel<Unit>(1)
        val listenJob = launch {
            dataStore.executeFlow(
                TestMarykModel.scanUpdates(
                    limit = 2u
                )
            ).also {
                listenerSetupComplete.send(Unit)
            }.collect {
                responses.send(it)
            }
        }

        listenerSetupComplete.receive()

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            val initialUpdate = receiveRealTimeResponse()
            assertIs<OrderedKeysUpdate<*>>(initialUpdate).apply {
                assertEquals(listOf(testKeys[4], testKeys[3]), keys)
            }

            val change = Change(TestMarykModel.ref { string } with "ha enters top range")
            dataStore.execute(TestMarykModel.change(testKeys[1].change(change))).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val removalUpdate = receiveRealTimeResponse()
            assertIs<RemovalUpdate<*>>(removalUpdate).apply {
                assertEquals(testKeys[3], key)
                assertEquals(NotInRange, reason)
            }

            val additionUpdate = receiveRealTimeResponse()
            assertIs<AdditionUpdate<*>>(additionUpdate).apply {
                assertEquals(testKeys[1], key)
                assertEquals(0, insertionIndex)
            }

            val followUpChange = Change(TestMarykModel.ref { string } with "ha stays tracked")
            dataStore.execute(TestMarykModel.change(testKeys[1].change(followUpChange))).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val trackedChangeUpdate = receiveRealTimeResponse()
            assertIs<ChangeUpdate<*>>(trackedChangeUpdate).apply {
                assertEquals(testKeys[1], key)
                assertEquals(0, index)
                assertEquals(listOf(followUpChange), changes)
            }
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexStartKey() = coroutineScope {
        if (!dataStore.keepUpdateHistoryIndex) return@coroutineScope

        val responses = Channel<IsUpdateResponse<TestMarykModel>>(4)
        val listenJob = launch {
            dataStore.executeFlow(
                TestMarykModel.scanUpdates(
                    startKey = testKeys[2],
                    limit = 3u
                )
            ).collect {
                responses.send(it)
            }
        }

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            assertIs<OrderedKeysUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(listOf(testKeys[2], testKeys[3], testKeys[4]), keys)
            }

            repeat(3) {
                withContext(Dispatchers.Default.limitedParallelism(1)) {
                    withTimeoutOrNull(100.milliseconds) { responses.receive() }
                }?.let { update ->
                    assertIs<AdditionUpdate<*>>(update).apply {
                        assertTrue(key in setOf(testKeys[2], testKeys[3], testKeys[4]))
                    }
                }
            }

            val change = Change(TestMarykModel.ref { string } with "ha out of range")
            dataStore.execute(TestMarykModel.change(testKeys[1].change(change))).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            assertNull(
                withContext(Dispatchers.Default.limitedParallelism(1)) {
                    withTimeoutOrNull(250.milliseconds) { responses.receive() }
                }
            )
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeScanUpdatesAsFlowRequestWithUpdateHistoryIndexRefillsAfterDeletion() = coroutineScope {
        if (!dataStore.keepUpdateHistoryIndex) return@coroutineScope

        val beforeWindowChange = Change(TestMarykModel.ref { string } with "ha before listener window")
        assertStatusIs<ChangeSuccess<*>>(
            dataStore.execute(TestMarykModel.change(testKeys[2].change(beforeWindowChange))).statuses.first()
        )

        val refillCandidateChange = Change(TestMarykModel.ref { string } with "ha refill candidate")
        assertStatusIs<ChangeSuccess<*>>(
            dataStore.execute(TestMarykModel.change(testKeys[3].change(refillCandidateChange))).statuses.first()
        )

        val inWindowChange = Change(TestMarykModel.ref { string } with "ha inside listener window")
        assertStatusIs<ChangeSuccess<*>>(
            dataStore.execute(TestMarykModel.change(testKeys[4].change(inWindowChange))).statuses.first()
        )

        val responses = Channel<IsUpdateResponse<TestMarykModel>>(6)
        val listenJob = launch {
            dataStore.executeFlow(
                TestMarykModel.scanUpdates(
                    limit = 1u
                )
            ).collect {
                responses.send(it)
            }
        }

        try {
            suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5000.milliseconds) { responses.receive() }
            }

            assertIs<OrderedKeysUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(listOf(testKeys[4]), keys)
            }

            assertIs<ChangeUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(testKeys[4], key)
                assertEquals(listOf(inWindowChange), changes)
                assertEquals(0, index)
            }

            dataStore.execute(TestMarykModel.delete(testKeys[4], hardDelete = true)).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            assertIs<RemovalUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(testKeys[4], key)
                assertEquals(HardDelete, reason)
            }

            assertIs<AdditionUpdate<*>>(receiveRealTimeResponse()).apply {
                assertEquals(testKeys[3], key)
                assertEquals(0, insertionIndex)
            }

            testKeys.removeAt(4)
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeScanUpdatesAsFlowWithMutableWhereRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[1],
                where = Not(Equals(TestMarykModel.ref { string } with "ha filtered message")),
                fromVersion = highestInitVersion + 1uL
            ),
            2
        ) { responses ->
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), keys)
                assertEquals(highestInitVersion, version)
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha filtered message")
            dataStore.execute(TestMarykModel.change(
                testKeys[1].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[1].await()
            assertIs<RemovalUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[1], key)
                assertEquals(NotInRange, reason)
            }
        }
    }

    private suspend fun executeScanUpdatesIncludingInitValuesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[1]
            ),
            6
        ) { responses ->
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), keys)
                assertEquals(highestInitVersion, version)
            }

            val prevUpdate1 = responses[1].await()
            assertIs<AdditionUpdate<TestMarykModel>>(prevUpdate1).apply {
                assertEquals(testKeys[1], key)
                assertEquals(t1, values)
                assertEquals(0, insertionIndex)
            }

            responses[2].await()
            responses[3].await()
            // Expect this to be the last added value
            assertIs<AdditionUpdate<TestMarykModel>>(responses[4].await()).apply {
                assertEquals(testKeys[4], key)
                assertEquals(highestInitVersion, this.version)
                assertEquals(3, insertionIndex)
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha new message 1")
            dataStore.execute(TestMarykModel.change(
                testKeys[1].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[5].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[1], key)
                assertEquals(listOf(change1), changes)
            }
        }
    }

    private suspend fun executeScanUpdatesAsFlowWithSelectRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[1],
                select = TestMarykModel.graph {
                    listOf(string)
                },
                fromVersion = highestInitVersion + 1uL
            ),
            3
        ) { responses ->
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[1], testKeys[2], testKeys[3], testKeys[4]), keys)
                assertEquals(highestInitVersion, version)
            }

            val change1 = Change(
                TestMarykModel.ref { string } with "ha new message 1",
                TestMarykModel.ref { double } with 1.5
            )
            dataStore.execute(TestMarykModel.change(
                testKeys[1].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[1].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[1], key)
                assertEquals(listOf(
                    Change(TestMarykModel.ref { string } with "ha new message 1"),
                    IndexChange(listOf(
                        IndexUpdate(
                            index = Bytes("CyE"),
                            indexKey = Bytes("QAf_______8IAAAARQAAAQ"),
                            previousIndexKey = Bytes("QEZmZmZmZmUIAAAARQAAAQ")
                        )
                    ))
                ), changes)
            }

            val hiddenEdit = dataStore.execute(TestMarykModel.change(
                testKeys[1].change(
                    Change(
                        TestMarykModel.ref { double } with 2.5
                    )
                )
            ))
            val revision = assertStatusIs<ChangeSuccess<*>>(hiddenEdit.statuses.first()).version
            assertIs<ChangeUpdate<*>>(responses[2].await()).apply {
                assertEquals(testKeys[1], key)
                assertEquals(revision, version)
                assertEquals(emptyList(), changes)
            }
        }
    }

    private suspend fun executeReversedScanUpdatesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[3],
                order = descending,
                fromVersion = highestInitVersion + 1uL
            ),
            5
        ) { responses ->
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[3], testKeys[2], testKeys[1], testKeys[0]), keys)
                assertEquals(highestInitVersion, version)
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha new message 1")
            dataStore.execute(TestMarykModel.change(
                testKeys[3].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[1].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[3], key)
                assertEquals(listOf(change1), changes)
                assertEquals(0, index)
            }

            // Ignored change because scan starts at earlier key,
            // next response should be for next change
            dataStore.execute(TestMarykModel.change(
                testKeys[4].change(
                    Change(TestMarykModel.ref { string } with "ha new message 3")
                )
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val change2 = Change(TestMarykModel.ref { string } with "ha new message 3")
            dataStore.execute(TestMarykModel.change(
                testKeys[2].change(change2)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate2 = responses[2].await()
            assertIs<ChangeUpdate<*>>(changeUpdate2).apply {
                assertEquals(testKeys[2], key)
                assertEquals(listOf(change2), changes)
                assertEquals(1, index)
            }

            dataStore.execute(TestMarykModel.delete(testKeys[2], hardDelete = true)).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            val removalUpdate1 = responses[3].await()
            assertIs<RemovalUpdate<*>>(removalUpdate1).apply {
                assertEquals(testKeys[2], key)
                assertEquals(HardDelete, reason)
            }

            val newDataObject = TestMarykModel.create {
                string with "ha world 6"
                int with -20
                uint with 1u
                bool with true
                double with 6968798.37465
                dateTime with LocalDateTime(1922, 12, 23, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(
                newDataObject
            )).also {
                assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.first()).also { success ->
                    testKeys.add(success.key)
                }
            }

            val additionUpdate = responses[4].await()
            assertIs<AdditionUpdate<TestMarykModel>>(additionUpdate).apply {
                assertEquals(newDataObject, values)
                assertEquals(3, insertionIndex)
            }

            testKeys.remove(testKeys[2])
        }
    }

    private suspend fun executeOrderedScanUpdatesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[1],
                order = TestMarykModel.ref { int }.ascending(),
                limit = 2u,
                includeStart = false,
                fromVersion = highestInitVersion + 1uL
            ),
            12
        ) { responses ->
            // Order of keys is now: 1, 3, 0, 2, 4
            // Item at key1 is skipped so starts at 3 now
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[3], testKeys[0]), keys)
                assertEquals(highestInitVersion, version)
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha new message 1")
            dataStore.execute(TestMarykModel.change(
                testKeys[3].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[1].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[3], key)
                assertEquals(listOf(change1), changes)
            }

            // Ignored change because key is not within startKey to limit
            // next response should be for next change
            dataStore.execute(TestMarykModel.change(
                testKeys[2].change(
                    Change(TestMarykModel.ref { string } with "ha new message 3")
                )
            ))

            val change2 = Change(TestMarykModel.ref { string } with "ha new new message 3")
            dataStore.execute(TestMarykModel.change(
                testKeys[0].change(change2)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate2 = responses[2].await()
            assertIs<ChangeUpdate<*>>(changeUpdate2).apply {
                assertEquals(testKeys[0], key)
                assertEquals(listOf(change2), changes)
            }

            dataStore.execute(TestMarykModel.delete(testKeys[0])).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            val removalUpdate1 = responses[3].await()
            assertIs<RemovalUpdate<*>>(removalUpdate1).apply {
                assertEquals(testKeys[0], key)
                assertEquals(SoftDelete, reason)
            }

            val addUpdate = responses[4].await()
            assertIs<AdditionUpdate<*>>(addUpdate).apply {
                assertEquals(testKeys[2], key)
            }

            val newDataObject = TestMarykModel.create {
                string with "ha world 6"
                int with 6
                uint with 23133214u
                bool with true
                double with 6968798.37465
                dateTime with LocalDateTime(1922, 12, 23, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(
                newDataObject
            )).also {
                assertStatusIs<AddSuccess<*>>(it.statuses.first())
                testKeys.add((it.statuses[0] as AddSuccess<TestMarykModel>).key)
            }

            // no updates because is outside the limit otherwise next one will not match

            val newDataObject2 = TestMarykModel.create {
                string with "ha new world"
                int with -2
                uint with 4321u
                bool with false
                double with 1.1
                dateTime with LocalDateTime(1901, 1, 2, 0, 0)
            }

            // New object is added within range in already full list, so we expect an add and a delete
            dataStore.execute(TestMarykModel.add(
                newDataObject2
            )).also {
                assertStatusIs<AddSuccess<*>>(it.statuses.first())
            }

            val additionUpdate = responses[5].await()
            assertIs<AdditionUpdate<TestMarykModel>>(additionUpdate).apply {
                assertEquals(newDataObject2, values)
                assertEquals(1, insertionIndex)
                testKeys.add(key)
            }


            val removalUpdate2 = responses[6].await()
            assertIs<RemovalUpdate<TestMarykModel>>(removalUpdate2).apply {
                assertEquals(testKeys[2], key)
                assertEquals(NotInRange, reason)
            }

            // Change value which changes order
            val change3 = Change(TestMarykModel.ref { int } with 0)
            dataStore.execute(TestMarykModel.change(
                testKeys[3].change(change3)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate3 = responses[7].await()
            assertIs<ChangeUpdate<*>>(changeUpdate3).apply {
                assertEquals(testKeys[3], key)
                assertEquals(listOf(
                    change3,
                    IndexChange(listOf(
                        IndexUpdate(
                            index = TestMarykModel.Meta.indexes!!.first().referenceStorageByteArray,
                            indexKey = Bytes("f___sNzFfwABgAAAAAQCBwAAzGMAAAE"),
                            previousIndexKey = Bytes("f___sNzFfwABf___-wQCBwAAzGMAAAE")
                        ),
                        IndexUpdate(
                            index = Bytes("ChE"),
                            indexKey = Bytes("gAAAAAQAAMxjAAAB"),
                            previousIndexKey = Bytes("f___-wQAAMxjAAAB")
                        )
                    ))
                ), changes)
                assertEquals(1, index)
            }

            // Move item out of range by changing value on which index is determined

            val change4 = Change(TestMarykModel.ref { int } with 5)
            dataStore.execute(TestMarykModel.change(
                testKeys[3].change(change4)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val removalUpdate3 = responses[8].await()
            assertIs<RemovalUpdate<*>>(removalUpdate3).apply {
                assertEquals(testKeys[3], key)
                assertEquals(NotInRange, reason)
            }

            val additionUpdate2 = responses[9].await()
            assertIs<AdditionUpdate<*>>(additionUpdate2).apply {
                assertEquals(testKeys[2], key)
                assertEquals(1, insertionIndex)
            }

            // Move item back to its old position

            val change5 = Change(TestMarykModel.ref { int } with -1)
            dataStore.execute(TestMarykModel.change(
                testKeys[3].change(change5)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val removalUpdate4 = responses[10].await()
            assertIs<RemovalUpdate<*>>(removalUpdate4).apply {
                assertEquals(testKeys[2], key)
                assertEquals(NotInRange, reason)
            }

            val additionUpdate3 = responses[11].await()
            assertIs<AdditionUpdate<*>>(additionUpdate3).apply {
                assertEquals(testKeys[3], key)
                assertEquals(1, insertionIndex)
            }
        }
    }

    private suspend fun executeReverseOrderedScanUpdatesAsFlowRequest() {
        updateListenerTester(
            dataStore,
            TestMarykModel.scanUpdates(
                startKey = testKeys[4],
                order = TestMarykModel.ref { int }.descending(),
                limit = 2u,
                includeStart = false,
                fromVersion = highestInitVersion + 1uL
            ),
            8
        ) { responses ->
            // Order of keys is now: 4, 2, 0, 3, 1
            // Item at key4 is skipped so starts at 2 now
            assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
                assertEquals(listOf(testKeys[2], testKeys[0]), keys)
                assertEquals(highestInitVersion, version)
            }

            val change1 = Change(TestMarykModel.ref { string } with "ha new message 1")
            dataStore.execute(TestMarykModel.change(
                testKeys[2].change(change1)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate1 = responses[1].await()
            assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
                assertEquals(testKeys[2], key)
                assertEquals(listOf(change1), changes)
            }

            // Ignored change because key is not within startKey to limit
            // next response should be for next change
            dataStore.execute(TestMarykModel.change(
                testKeys[4].change(
                    Change(TestMarykModel.ref { string } with "ha new message 3")
                )
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val change2 = Change(TestMarykModel.ref { string } with "ha new message 3")
            dataStore.execute(TestMarykModel.change(
                testKeys[0].change(change2)
            ))

            val changeUpdate2 = responses[2].await()
            assertIs<ChangeUpdate<*>>(changeUpdate2).apply {
                assertEquals(testKeys[0], key)
                assertEquals(listOf(change2), changes)
            }

            dataStore.execute(TestMarykModel.delete(testKeys[0])).also {
                assertStatusIs<DeleteSuccess<*>>(it.statuses.first())
            }

            val removalUpdate1 = responses[3].await()
            assertIs<RemovalUpdate<*>>(removalUpdate1).apply {
                assertEquals(testKeys[0], key)
                assertEquals(SoftDelete, reason)
            }

            val addUpdate = responses[4].await()
            assertIs<AdditionUpdate<*>>(addUpdate).apply {
                assertEquals(testKeys[3], key)
            }

            val newDataObject = TestMarykModel.create {
                string with "ha world 6"
                int with 6
                uint with 23123214u
                bool with true
                double with 6968798.37465
                dateTime with LocalDateTime(1922, 12, 23, 0, 0)
            }

            dataStore.execute(TestMarykModel.add(
                newDataObject
            )).also {
                assertStatusIs<AddSuccess<TestMarykModel>>(it.statuses.first()).also { success ->
                    testKeys.add(success.key)
                }
            }

            // no updates because is outside the limit otherwise next one will not match

            val newDataObject2 = TestMarykModel.create {
                string with "ha new world"
                int with -1
                uint with 4321u
                bool with false
                double with 1.1
                dateTime with LocalDateTime(1901, 1, 2, 0, 0)
            }

            // New object is added within range in already full list, so we expect an add and a delete
            dataStore.execute(TestMarykModel.add(
                newDataObject2
            )).also {
                assertStatusIs<AddSuccess<*>>(it.statuses.first())
            }

            val additionUpdate = responses[5].await()
            assertIs<AdditionUpdate<TestMarykModel>>(additionUpdate).apply {
                assertEquals(newDataObject2, values)
                assertEquals(1, insertionIndex)
                testKeys.add(key)
            }

            val removalUpdate2 = responses[6].await()
            assertIs<RemovalUpdate<TestMarykModel>>(removalUpdate2).apply {
                assertEquals(testKeys[3], key)
                assertEquals(NotInRange, reason)
            }

            // Change value on a tracked key so its position within the visible window changes
            val change3 = Change(TestMarykModel.ref { int } with -3)
            dataStore.execute(TestMarykModel.change(
                testKeys[2].change(change3)
            )).also {
                assertStatusIs<ChangeSuccess<*>>(it.statuses.first())
            }

            val changeUpdate3 = responses[7].await()
            assertIs<ChangeUpdate<*>>(changeUpdate3).apply {
                assertEquals(testKeys[2], key)
                assertEquals(change3, changes.first())
                val indexChanges = changes.filterIsInstance<IndexChange>()
                assertEquals(1, indexChanges.size)
                val indexUpdates = indexChanges.single().changes.filterIsInstance<IndexUpdate>()
                assertEquals(2, indexUpdates.size)
                indexUpdates.forEach { indexUpdate ->
                    assertEquals(true, indexUpdate.previousIndexKey != null)
                    assertTrue(indexUpdate.previousIndexKey != indexUpdate.indexKey)
                }
                assertEquals(1, index)
            }
        }
    }
}
