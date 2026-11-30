package maryk.datastore.foundationdb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.datastore.test.dataModelsForTests
import maryk.test.models.Log
import maryk.test.models.Severity.INFO
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

class ClusterUpdateLogObservabilityTest {
    @Test
    fun clusterUpdateLogCloseCompletesAfterListenerStartup() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "observability", "close", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "close-${Uuid.random()}",
            )
        )

        try {
            val initialReceived = CompletableDeferred<Unit>()
            val collector = launch {
                store.executeFlow(Log.scanUpdates(fromVersion = 0uL)).collect {
                    initialReceived.complete(Unit)
                }
            }
            try {
                withTimeout(10_000.milliseconds) { initialReceived.await() }

                waitForStat("listener registration before close") {
                    val stats = store.getClusterUpdateLogStats()
                    stats != null && (stats.activeListenerCountsByModelId[4u] ?: 0) > 0
                }
            } finally {
                withTimeout(10_000.milliseconds) {
                    store.close()
                }
                collector.cancelAndJoin()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun clusterUpdateLogStatsAreNullWhenDisabled() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "observability", "disabled", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = false,
            )
        )
        try {
            assertNull(store.getClusterUpdateLogStats())
        } finally {
            store.close()
        }
    }

    @Test
    fun clusterUpdateLogStatsTrackTailingAndListeners() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "observability", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "single-${Uuid.random()}",
            )
        )

        try {
            val modelId = 4u // Log model id in dataModelsForTests

            val before = store.getClusterUpdateLogStats()
            assertNotNull(before)
            assertEquals(0, before.activeListenerCountsByModelId[modelId] ?: 0)

            store.execute(
                Log.add(
                    Log(message = "no-listener", severity = INFO, timestamp = LocalDateTime(2026, 1, 1, 10, 0, 0))
                )
            ).statuses.forEach { assertIs<AddSuccess<Log>>(it) }

            delay(300.milliseconds)

            val withoutListeners = store.getClusterUpdateLogStats()
            assertNotNull(withoutListeners)
            assertEquals(0, withoutListeners.activeListenerCountsByModelId[modelId] ?: 0)
            assertTrue(withoutListeners.tailTransactions >= before.tailTransactions)
            assertTrue(withoutListeners.decodedUpdates >= before.decodedUpdates)
            assertTrue(withoutListeners.tailErrors >= 0)
            assertTrue(withoutListeners.gcErrors >= 0)

            val initialReceived = CompletableDeferred<Unit>()
            val collector = launch {
                store.executeFlow(Log.scanUpdates(fromVersion = 0uL)).collect {
                    initialReceived.complete(Unit)
                }
            }
            withTimeout(10_000.milliseconds) { initialReceived.await() }

            try {
                waitForStat("listener registration") {
                    val stats = store.getClusterUpdateLogStats()
                    stats != null && (stats.activeListenerCountsByModelId[modelId] ?: 0) > 0
                }

                store.execute(
                    Log.add(
                        Log(message = "with-listener", severity = INFO, timestamp = LocalDateTime(2026, 1, 1, 10, 0, 1))
                    )
                ).statuses.forEach { assertIs<AddSuccess<Log>>(it) }
                delay(300.milliseconds)

                val withListeners = store.getClusterUpdateLogStats()
                assertNotNull(withListeners)
                assertTrue(withListeners.tailTransactions >= withoutListeners.tailTransactions)
                assertTrue(withListeners.decodedUpdates >= withoutListeners.decodedUpdates)
                assertTrue(withListeners.currentBackoffMs >= 0)
                assertTrue((withListeners.activeListenerCountsByModelId[modelId] ?: 0) > 0)

                store.closeAllListeners()
                delay(50.milliseconds)

                val afterClose = store.getClusterUpdateLogStats()
                assertNotNull(afterClose)
                assertEquals(0, afterClose.activeListenerCountsByModelId[modelId] ?: 0)
            } finally {
                collector.cancelAndJoin()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun clusterUpdateLogStatsTrackMultipleListenersPerModel() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "observability", "multi-listener", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "multi-${Uuid.random()}",
            )
        )
        try {
            val logInitial1 = CompletableDeferred<Unit>()
            val logInitial2 = CompletableDeferred<Unit>()
            val modelInitial = CompletableDeferred<Unit>()
            val logCollector1 = launch {
                store.executeFlow(Log.scanUpdates(fromVersion = 0uL)).collect { logInitial1.complete(Unit) }
            }
            val logCollector2 = launch {
                store.executeFlow(Log.scan()).collect { logInitial2.complete(Unit) }
            }
            val modelCollector = launch {
                store.executeFlow(TestMarykModel.scan()).collect { modelInitial.complete(Unit) }
            }
            withTimeout(10_000.milliseconds) { logInitial1.await() }
            withTimeout(10_000.milliseconds) { logInitial2.await() }
            withTimeout(10_000.milliseconds) { modelInitial.await() }

            try {
                waitForStat("multi listener registration") {
                    val stats = store.getClusterUpdateLogStats()
                    stats != null &&
                        (stats.activeListenerCountsByModelId[4u] ?: 0) == 2 &&
                        (stats.activeListenerCountsByModelId[1u] ?: 0) == 1
                }

                store.closeAllListeners()
                delay(50.milliseconds)

                val afterClose = store.getClusterUpdateLogStats()
                assertNotNull(afterClose)
                assertEquals(0, afterClose.activeListenerCountsByModelId[4u] ?: 0)
                assertEquals(0, afterClose.activeListenerCountsByModelId[1u] ?: 0)
            } finally {
                logCollector1.cancelAndJoin()
                logCollector2.cancelAndJoin()
                modelCollector.cancelAndJoin()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun closedCollectorCannotDisableClusterUpdatesForItsReplacement() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "observability", "listener-replacement", Uuid.random().toString())
        suspend fun openStore(consumerId: String) = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = mapOf(4u to Log),
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = consumerId,
            ),
        )

        val writer = openStore("writer")
        try {
            val reader = openStore("reader")
            try {
                fun listenerCount() = reader.getClusterUpdateLogStats()!!.activeListenerCountsByModelId.getValue(4u)

                val oldOpening = CompletableDeferred<Unit>()
                val releaseOldCollector = CompletableDeferred<Unit>()
                val oldCollector = launch {
                    reader.executeFlow(Log.scan()).collect {
                        assertIs<InitialValuesUpdate<Log>>(it)
                        oldOpening.complete(Unit)
                        releaseOldCollector.await()
                    }
                }
                try {
                    withTimeout(10_000.milliseconds) { oldOpening.await() }
                    assertEquals(1, listenerCount())

                    withTimeout(10_000.milliseconds) { reader.closeAllListeners() }
                    assertEquals(0, listenerCount())

                    val replacementOpening = CompletableDeferred<Unit>()
                    val replacementUpdate = CompletableDeferred<AdditionUpdate<Log>>()
                    val replacement = launch {
                        reader.executeFlow(Log.scan()).collect {
                            when (it) {
                                is InitialValuesUpdate -> replacementOpening.complete(Unit)
                                is AdditionUpdate -> replacementUpdate.complete(it)
                                else -> error("Unexpected replacement listener update: $it")
                            }
                        }
                    }
                    try {
                        withTimeout(10_000.milliseconds) { replacementOpening.await() }
                        assertEquals(1, listenerCount())

                        releaseOldCollector.complete(Unit)
                        withTimeout(10_000.milliseconds) { oldCollector.join() }

                        val status = assertIs<AddSuccess<Log>>(
                            writer.execute(Log.add(
                                Log(message = "peer write", severity = INFO, timestamp = LocalDateTime(2026, 1, 1, 10, 0)),
                            )).statuses.single()
                        )
                        val delivered = withTimeoutOrNull(5_000.milliseconds) { replacementUpdate.await() }
                        assertEquals(status.key, delivered?.key, "Replacement listener count: ${listenerCount()}")
                        assertEquals(status.version, delivered?.version)
                        assertEquals(1, listenerCount())
                    } finally {
                        replacement.cancelAndJoin()
                    }
                    assertEquals(0, listenerCount())
                } finally {
                    releaseOldCollector.complete(Unit)
                    oldCollector.cancelAndJoin()
                }
            } finally {
                reader.close()
            }
        } finally {
            writer.close()
        }
    }

    @Test
    fun clusterHlcSyncAdvancesWithoutActiveListeners() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-sync", Uuid.random().toString())
        val writer = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "writer-${Uuid.random()}",
            )
        )
        val reader = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "reader-${Uuid.random()}",
            )
        )

        try {
            val readerBefore = reader.getClusterUpdateLogStats()
            assertNotNull(readerBefore)
            assertEquals(0, readerBefore.activeListenerCountsByModelId.values.sum())

            val writeStatus = writer.execute(
                Log.add(
                    Log(message = "hlc-sync", severity = INFO, timestamp = LocalDateTime(2026, 1, 1, 10, 1, 0))
                )
            ).statuses.single()
            val writeVersion = assertIs<AddSuccess<Log>>(writeStatus).version

            waitForStat("cluster HLC sync without listeners") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null &&
                    stats.observedClusterHlc >= writeVersion &&
                    stats.hlcSyncTransactions > readerBefore.hlcSyncTransactions
            }

            val readerAfter = reader.getClusterUpdateLogStats()
            assertNotNull(readerAfter)
            assertTrue(readerAfter.hlcSyncErrors >= 0)
            assertTrue(readerAfter.lastHlcSyncAtUnixMs > 0)
            assertEquals(0, readerAfter.activeListenerCountsByModelId.values.sum())
        } finally {
            reader.close()
            writer.close()
        }
    }
}

private suspend fun waitForStat(name: String, check: () -> Boolean) {
    repeat(60) {
        if (check()) return
        delay(100.milliseconds)
    }
    throw AssertionError("Timed out while waiting for $name")
}
