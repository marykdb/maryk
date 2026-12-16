package maryk.datastore.foundationdb

import maryk.datastore.foundationdb.clusterlog.ClusterLogAddition
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.requests.get
import maryk.core.models.key
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.add
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.foundationdb.clusterlog.ClusterLogDeletion
import maryk.datastore.foundationdb.clusterlog.ClusterLogRetentionGapException
import maryk.datastore.foundationdb.clusterlog.ClusterUpdateLog
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.assertReplayMovesHistoryWindow
import maryk.foundationdb.MutationType
import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.tuple.Tuple
import maryk.lib.bytes.combineToByteArray
import maryk.test.models.Log
import maryk.test.models.Severity.INFO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

class ClusterUpdateLogReliabilityTest {
    @Test
    fun rollingRetentionKeepsTwoDaysAndDetectsAnIdleConsumer() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "rolling-retention", Uuid.random().toString()),
            dataModelsById = mapOf(1u to Log),
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true, clusterUpdateLogConsumerId = "rolling", clusterUpdateLogShardCount = 1,
                clusterUpdateLogRetention = 2.days,
            ),
        )
        try {
            val log = requireNotNull(store.clusterUpdateLog)
            val start = HLC().toPhysicalUnixTime()
            val idle = assertNotNull(store.runTransaction { log.tailOnce(it, 0, 1u, null, 1) }.lastKey)
            var active = idle
            val versions = mutableListOf<ULong>()
            repeat(14) { day ->
                val now = start + day.days.inWholeMilliseconds.toULong()
                val values = Log("day-$day", timestamp = LocalDateTime(2026, 1, day + 1, 0, 0))
                val version = HLC(now, 0u).timestamp
                versions += version
                val entry = ClusterLogAddition(Bytes(Log.key(values).bytes), version, values)
                store.runTransaction { log.append(it, 1u, entry) }
                val page = store.runTransaction { log.tailOnce(it, 0, 1u, active, 10, useNativeSnapshotBoundary = true) }
                assertEquals(version, page.decoded.single().update.version)
                active = assertNotNull(page.lastKey)
                val afterGrace = now + ClusterUpdateLog.skewMarginDefault().inWholeMilliseconds.toULong() + 1uL
                val cutoff = ClusterUpdateLog.cutoffTimestamp(2.days, afterGrace)
                store.runTransaction { log.clearBefore(it, 0, 1u, cutoff) }
                if (day >= 2) {
                    val gap = assertFailsWith<ClusterLogRetentionGapException> {
                        store.runTransaction { log.tailOnce(it, 0, 1u, idle, 20) }
                    }
                    val retained = store.runTransaction { log.tailOnce(it, 0, 1u, gap.resumeCursor, 20, useNativeSnapshotBoundary = true) }
                    assertEquals(versions.takeLast(2), retained.decoded.map { it.update.version })
                }
            }
        } finally { store.close() }
    }

    @Test
    fun largeTailPagesRespectPayloadBytesAndResumeWithoutSkipping() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "large-tail", Uuid.random().toString()),
            dataModelsById = mapOf(1u to Log),
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true, clusterUpdateLogConsumerId = "large-tail", clusterUpdateLogShardCount = 1,
            ),
        )
        try {
            val log = requireNotNull(store.clusterUpdateLog)
            var cursor = store.runTransaction { log.tailOnce(it, 0, 1u, null, 256) }.lastKey
            val expected = listOf(70_000, 850_000, 850_000, 850_000, 850_000, 80_000)
            val start = HLC().timestamp
            expected.forEachIndexed { index, size ->
                val values = Log("x".repeat(size), timestamp = LocalDateTime(2026, 1, 1, 0, index))
                val entry = ClusterLogAddition(Bytes(Log.key(values).bytes), start + index.toULong(), values)
                store.runTransaction { log.append(it, 1u, entry) }
            }
            val versions = mutableListOf<ULong>()
            var dataPages = 0
            while (versions.size < expected.size) {
                val page = store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 256, useNativeSnapshotBoundary = true) }
                dataPages++
                assertTrue(page.decoded.isNotEmpty())
                val bytes = expected.subList(versions.size, versions.size + page.decoded.size).sum()
                assertTrue(bytes <= 3_000_000, "One batch retained at least $bytes payload bytes")
                versions += page.decoded.map { it.update.version }
                cursor = assertNotNull(page.lastKey)
            }
            assertEquals(2, dataPages)
            assertEquals(expected.indices.map { start + it.toULong() }, versions)
            assertTrue(store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 256) }.decoded.isEmpty())
        } finally { store.close() }
    }

    @Test
    fun replayOfAnOldRevisionGetsItsOwnDeliveryWindow() = runBoundedIntegrationTest {
        val path = listOf("maryk", "test", "cluster-log", "late-replay", Uuid.random().toString())
        suspend fun open(consumer: String) = FoundationDBDataStore.open(
            directoryPath = path,
            dataModelsById = mapOf(1u to Log),
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = consumer,
                clusterUpdateLogShardCount = 1,
            ),
        )
        val writer = open("late-writer")
        val reader = open("late-reader")
        try {
            val log = requireNotNull(reader.clusterUpdateLog)
            val cutoff = ClusterUpdateLog.cutoffTimestamp(ClusterUpdateLog.retentionDefault())
            val start = log.initialCursorAtOrAfter(0, 1u, cutoff)
            val cursor = assertNotNull(reader.runTransaction { log.tailOnce(it, 0, 1u, start, 10) }.lastKey)
            val values = Log("late archive replay", timestamp = LocalDateTime(2026, 1, 1, 0, 0))
            val key = Log.key(values)
            val version = 20uL
            val result = writer.processUpdate(UpdateResponse(Log, AdditionUpdate(key, version, version, 0, false, values)))
            assertIs<AddSuccess<Log>>(assertIs<AddResponse<Log>>(result.result).statuses.single())
            assertEquals(version, reader.execute(Log.get(key)).values.single().firstVersion)

            suspend fun checkDelivery() {
                val tail = reader.runTransaction { log.tailOnce(it, 0, 1u, cursor, 10) }
                val delivered = assertIs<ClusterLogAddition>(tail.decoded.single().update)
                assertEquals(version, delivered.version)
                assertEquals(values, delivered.values)
            }

            checkDelivery()
            writer.runTransaction { log.clearBefore(it, 0, 1u, cutoff) }
            checkDelivery()
            val consumed = assertNotNull(reader.runTransaction { log.tailOnce(it, 0, 1u, cursor, 10) }.lastKey)
            assertTrue(writer.runTransaction { log.clearBefore(it, 0, 1u, ULong.MAX_VALUE, limit = 1) })
            val gap = assertFailsWith<ClusterLogRetentionGapException> {
                reader.runTransaction { log.tailOnce(it, 0, 1u, cursor, 10) }
            }
            assertTrue(reader.runTransaction { log.tailOnce(it, 0, 1u, consumed, 10) }.decoded.isEmpty())
            assertTrue(reader.runTransaction { log.tailOnce(it, 0, 1u, gap.resumeCursor, 10) }.decoded.isEmpty())
        } finally {
            reader.close()
            writer.close()
        }
    }

    @Test
    fun legacyRangePruningReportsTheSameGapBeforeV2Activation() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "cluster-log", "legacy-prune", Uuid.random().toString()),
            dataModelsById = mapOf(1u to Log),
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "legacy-reader",
                clusterUpdateLogShardCount = 1,
            ),
        )
        try {
            val log = requireNotNull(store.clusterUpdateLog)
            val revision = HLC().timestamp
            val update = ClusterLogDeletion(Bytes(ByteArray(Log.Meta.keyByteSize)), revision, hardDelete = true)
            val cursor = log.initialCursorAtOrAfter(0, 1u, revision)
            store.runTransaction { tr ->
                tr.mutate(MutationType.SET_VERSIONSTAMPED_KEY,
                    log.buildLegacyLogKey(1u, update), log.encodeValue(1u, update, Log))
            }
            store.runTransaction { tr -> log.clearBefore(tr, 0, 1u, revision + 1uL) }
            val gap = assertFailsWith<ClusterLogRetentionGapException> {
                store.runTransaction { tr -> log.tailOnce(tr, 0, 1u, cursor, 10) }
            }
            val activated = store.runTransaction { tr -> log.tailOnce(tr, 0, 1u, gap.resumeCursor, 10) }
            assertNotNull(activated.lastKey, "An empty legacy range must still activate the V2 region")
            assertTrue(activated.decoded.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun replicatedWatermarkMovesTheNewestRecordOnAnotherConnection() = runBoundedIntegrationTest {
        val path = listOf("maryk", "test", "cluster-log", "replay-watermark", Uuid.random().toString())
        suspend fun open(consumer: String) = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = path,
            dataModelsById = mapOf(1u to Log),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = consumer,
            ),
        )
        val writer = open("writer")
        try {
            val first = assertIs<AddSuccess<Log>>(writer.execute(Log.add(
                Log("earlier", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 0)),
            )).statuses.single())
            val second = assertIs<AddSuccess<Log>>(writer.execute(Log.add(
                Log("later", timestamp = LocalDateTime(2026, 1, 1, 0, 0, 1)),
            )).statuses.single())
            val reader = open("reader")
            try {
                assertReplayMovesHistoryWindow(reader, Log, first.key, second.key, second.version + 2uL, writer)
            } finally {
                reader.close()
            }
        } finally {
            writer.close()
        }
    }

    @Test
    fun legacyHighShardBacklogWithoutPersistedConfigurationIsRejected() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "cluster-log", "legacy-high-shard", Uuid.random().toString())
        FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "seed-${Uuid.random()}",
                clusterUpdateLogShardCount = 64,
            ),
        ).close()

        val maintenance = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
        )
        val rootDirectory = maintenance.runTransaction { transaction ->
            DirectoryLayer.getDefault().createOrOpen(transaction, root).awaitResult()
        }
        val logDirectory = maintenance.runTransaction { transaction ->
            rootDirectory.createOrOpen(transaction, listOf("__updates__", "v1", "log")).awaitResult()
        }
        val configDirectory = maintenance.runTransaction { transaction ->
            rootDirectory.createOrOpen(transaction, listOf("__updates__", "v1", "config")).awaitResult()
        }
        maintenance.runTransaction { transaction ->
            transaction.clear(packKey(configDirectory.pack(), byteArrayOf(0)))
            transaction.set(
                combineToByteArray(logDirectory.pack(), Tuple.from(63L).pack(), byteArrayOf(1)),
                byteArrayOf(1),
            )
        }
        maintenance.close()

        val error = assertFailsWith<StorageException> {
            FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = root,
                dataModelsById = dataModelsForTests,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = "lower-${Uuid.random()}",
                    clusterUpdateLogShardCount = 32,
                ),
            )
        }
        assertTrue(error.message.orEmpty().contains("Legacy cluster update log contains backlog"))
    }

    @Test
    fun reopeningClusterLogWithDifferentShardCountIsRejected() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "cluster-log", "shard-count", Uuid.random().toString())
        FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "first-${Uuid.random()}",
                clusterUpdateLogShardCount = 64,
            ),
        ).close()

        val error = assertFailsWith<StorageException> {
            FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = root,
                dataModelsById = dataModelsForTests,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = "second-${Uuid.random()}",
                    clusterUpdateLogShardCount = 32,
                ),
            )
        }
        assertTrue(error.message.orEmpty().contains("shard count"))
    }

    @Test
    fun clusterLogCursorUsesCommitOrderWhenHlcDecreases() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "cluster-log", "commit-order", Uuid.random().toString())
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
        val readerId = "reader-${Uuid.random()}"
        suspend fun openReader() = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = readerId,
            )
        )

        var reader = openReader()

        try {
            val modelId = 4u
            val key = Bytes(ByteArray(16) { 7 })
            val writerLog = writer.clusterUpdateLog ?: error("Cluster log must be enabled")
            // Keep the fixture inside retention until this test explicitly prunes it.
            val baseVersion = HLC().timestamp
            val legacyVersions = listOf(10uL, 20uL, 30uL).map { baseVersion + it }
            val commitOrderedVersions = listOf(40uL, 5uL, 6uL).map { baseVersion + it }
            val cutoff = baseVersion + 15uL
            writer.runTransaction { tr ->
                for (version in legacyVersions) {
                    val legacyUpdate = ClusterLogDeletion(key, version = version, hardDelete = false)
                    tr.mutate(
                        MutationType.SET_VERSIONSTAMPED_KEY,
                        writerLog.buildLegacyLogKey(modelId, legacyUpdate),
                        writerLog.encodeValue(modelId, legacyUpdate, Log),
                    )
                }
            }
            for (version in commitOrderedVersions) {
                writer.runTransaction { tr ->
                    writerLog.append(tr, modelId, ClusterLogDeletion(key, version = version, hardDelete = false))
                }
            }

            var readerLog = requireNotNull(reader.clusterUpdateLog)
            var populatedShard = -1
            var first: ClusterUpdateLog.TailResult? = null
            for (shard in 0 until 64) {
                val tail = reader.runTransaction { tr ->
                    readerLog.tailOnce(tr, shard, modelId, cursorKey = null, limit = 1)
                }
                if (tail.decoded.isNotEmpty()) {
                    populatedShard = shard
                    first = tail
                    break
                }
            }

            val firstTail = assertNotNull(first)
            assertEquals(legacyVersions.take(1), firstTail.decoded.map { it.update.version })
            reader.runTransaction { tr ->
                readerLog.writeCursorKey(tr, populatedShard, modelId, assertNotNull(firstTail.lastKey))
            }
            val resumedMidDrain = reader.runTransaction { tr ->
                readerLog.readCursorKey(tr, populatedShard, modelId)
            }
            val secondTail = reader.runTransaction { tr ->
                readerLog.tailOnce(
                    tr,
                    populatedShard,
                    modelId,
                    cursorKey = assertNotNull(resumedMidDrain),
                    limit = 1,
                )
            }
            assertEquals(listOf(legacyVersions[1]), secondTail.decoded.map { it.update.version })
            val thirdTail = reader.runTransaction { tr ->
                readerLog.tailOnce(
                    tr,
                    populatedShard,
                    modelId,
                    cursorKey = assertNotNull(secondTail.lastKey),
                    limit = 1,
                )
            }
            assertEquals(legacyVersions.takeLast(1), thirdTail.decoded.map { it.update.version })

            val legacyCursor = assertNotNull(thirdTail.lastKey)
            reader.runTransaction { tr -> readerLog.writeCursorKey(tr, populatedShard, modelId, legacyCursor) }
            val uncommittedActivation = reader.runTransaction { tr ->
                readerLog.tailOnce(tr, populatedShard, modelId, legacyCursor, limit = 1)
            }
            assertTrue(uncommittedActivation.decoded.isEmpty())
            reader.close()
            reader = openReader()
            readerLog = requireNotNull(reader.clusterUpdateLog)
            val beforeActivation = reader.runTransaction { tr -> readerLog.readCursorKey(tr, populatedShard, modelId) }
            assertContentEquals(legacyCursor, beforeActivation)

            val activation = reader.runTransaction { tr ->
                readerLog.tailOnce(
                    tr,
                    populatedShard,
                    modelId,
                    cursorKey = assertNotNull(beforeActivation),
                    limit = 1,
                )
            }
            assertTrue(activation.decoded.isEmpty())
            reader.runTransaction { tr ->
                readerLog.writeCursorKey(tr, populatedShard, modelId, assertNotNull(activation.lastKey))
            }
            assertContentEquals(uncommittedActivation.lastKey, activation.lastKey)
            reader.close()
            reader = openReader()
            readerLog = requireNotNull(reader.clusterUpdateLog)
            val resumedV2Cursor = reader.runTransaction { tr ->
                readerLog.readCursorKey(tr, populatedShard, modelId)
            }
            val v2Tail = reader.runTransaction { tr ->
                readerLog.tailOnce(
                    tr,
                    populatedShard,
                    modelId,
                    cursorKey = assertNotNull(resumedV2Cursor),
                    limit = 10,
                )
            }
            assertEquals(commitOrderedVersions, v2Tail.decoded.map { it.update.version })
            assertTrue(v2Tail.decoded.zipWithNext().all { (firstUpdate, secondUpdate) ->
                assertNotNull(firstUpdate.commitVersion) < assertNotNull(secondUpdate.commitVersion)
            })
            val noDuplicate = reader.runTransaction { tr ->
                readerLog.tailOnce(
                    tr,
                    populatedShard,
                    modelId,
                    cursorKey = assertNotNull(v2Tail.lastKey),
                    limit = 10,
                )
            }
            assertTrue(noDuplicate.decoded.isEmpty())

            var cutoffCursor = readerLog.initialCursorAtOrAfter(populatedShard, modelId, cutoff)
            val retainedLegacy = reader.runTransaction { tr ->
                readerLog.tailOnce(
                    tr,
                    populatedShard,
                    modelId,
                    cursorKey = cutoffCursor,
                    limit = 10,
                )
            }
            assertEquals(legacyVersions.drop(1), retainedLegacy.decoded.map { it.update.version })
            cutoffCursor = assertNotNull(retainedLegacy.lastKey)
            val cutoffActivation = reader.runTransaction { tr ->
                readerLog.tailOnce(tr, populatedShard, modelId, cutoffCursor, limit = 10)
            }
            cutoffCursor = assertNotNull(cutoffActivation.lastKey)
            val retainedV2 = reader.runTransaction { tr ->
                readerLog.tailOnce(tr, populatedShard, modelId, cutoffCursor, limit = 10)
            }
            assertEquals(commitOrderedVersions.take(1), retainedV2.decoded.map { it.update.version })

            var gcTransactions = 0
            var hasMore: Boolean
            do {
                hasMore = reader.runTransaction { tr ->
                    readerLog.clearBefore(
                        tr,
                        populatedShard,
                        modelId,
                        cutoff = cutoff,
                        limit = 10,
                        maxAffectedKeyBytes = 1,
                    )
                }
                gcTransactions++
            } while (hasMore)
            assertEquals(2, gcTransactions)
            val legacyGap = assertFailsWith<ClusterLogRetentionGapException> {
                reader.runTransaction { tr ->
                    readerLog.tailOnce(tr, populatedShard, modelId, cursorKey = null, limit = 10)
                }
            }
            val afterGcLegacy = reader.runTransaction { tr ->
                readerLog.tailOnce(tr, populatedShard, modelId, legacyGap.resumeCursor, limit = 10)
            }
            assertEquals(legacyVersions.drop(1), afterGcLegacy.decoded.map { it.update.version })
            val afterGcActivation = reader.runTransaction { tr ->
                readerLog.tailOnce(tr, populatedShard, modelId, assertNotNull(afterGcLegacy.lastKey), limit = 10)
            }
            val v2Gap = assertFailsWith<ClusterLogRetentionGapException> {
                reader.runTransaction { tr ->
                    readerLog.tailOnce(tr, populatedShard, modelId, assertNotNull(afterGcActivation.lastKey), limit = 10)
                }
            }
            val afterGcV2 = reader.runTransaction { tr ->
                readerLog.tailOnce(tr, populatedShard, modelId, v2Gap.resumeCursor, limit = 10)
            }
            assertTrue(afterGcV2.decoded.isEmpty())
        } finally {
            reader.close()
            writer.close()
        }
    }

    @Test
    fun clusterHlcSyncMaintainsCrossNodeMonotonicWrites() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-reliability", "monotonic", Uuid.random().toString())
        val nodeA = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "node-a-${Uuid.random()}",
            )
        )
        val nodeB = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "node-b-${Uuid.random()}",
            )
        )

        try {
            var lastA = 0uL
            var lastB = 0uL
            var sequence = 0
            repeat(10) { index ->
                val versionA = nodeA.addLog("a-$index", sequence++)
                assertTrue(versionA > lastA, "Node A must be monotonic")
                lastA = versionA

                waitForReliabilityStat("nodeB observes nodeA version $versionA") {
                    val stats = nodeB.getClusterUpdateLogStats()
                    stats != null && stats.observedClusterHlc >= versionA
                }

                val versionB = nodeB.addLog("b-$index", sequence++)
                assertTrue(versionB > lastB, "Node B must be monotonic")
                assertTrue(versionB >= versionA, "Node B write must not regress below observed cluster floor")
                lastB = versionB

                waitForReliabilityStat("nodeA observes nodeB version $versionB") {
                    val stats = nodeA.getClusterUpdateLogStats()
                    stats != null && stats.observedClusterHlc >= versionB
                }
            }

            val finalA = nodeA.getClusterUpdateLogStats()
            val finalB = nodeB.getClusterUpdateLogStats()
            assertNotNull(finalA)
            assertNotNull(finalB)
            assertTrue(finalA.hlcSyncTransactions > 0)
            assertTrue(finalB.hlcSyncTransactions > 0)
        } finally {
            nodeB.close()
            nodeA.close()
        }
    }

    @Test
    fun clusterHlcSyncSurvivesRestartWithStableConsumerId() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-reliability", "restart", Uuid.random().toString())
        val stableConsumerId = "restarted-${Uuid.random()}"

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

        var restarted = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = stableConsumerId,
            )
        )

        try {
            var sequence = 0
            val first = writer.addLog("before-restart", sequence++)
            waitForReliabilityStat("restarted node observes first version") {
                val stats = restarted.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= first
            }

            restarted.close()

            var maxWritten = first
            repeat(5) { i ->
                val v = writer.addLog("offline-$i", sequence++)
                if (v > maxWritten) maxWritten = v
            }

            restarted = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = root,
                dataModelsById = dataModelsForTests,
                keepAllVersions = false,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = stableConsumerId,
                )
            )

            waitForReliabilityStat("restarted node catches up to max written $maxWritten") {
                val stats = restarted.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= maxWritten
            }

            val writeAfterRestart = restarted.addLog("after-restart", sequence++)
            assertTrue(writeAfterRestart >= maxWritten, "Restarted node write must not regress below cluster floor")
        } finally {
            restarted.close()
            writer.close()
        }
    }

    @Test
    fun retentionBoundaryCursorResetStillKeepsHlcSafe() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-reliability", "retention-reset", Uuid.random().toString())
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
            var sequence = 0
            var lastWritten = 0uL
            repeat(4) { i ->
                val version = writer.addLog("retention-$i", sequence++)
                if (version > lastWritten) lastWritten = version
            }

            waitForReliabilityStat("reader catches initial writes") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= lastWritten
            }

            val log = reader.clusterUpdateLog ?: error("Cluster log must be enabled")
            val modelId = 4u
            val shardCount = 64 // default used by tests/open
            val syntheticCutoff = HLC().timestamp + 1_000_000uL
            reader.runTransaction { tr ->
                for (shard in 0 until shardCount) {
                    val cutoffCursor = log.minimalKeyAtOrAfter(shard, modelId, syntheticCutoff)
                    log.writeCursorKey(tr, shard, modelId, cutoffCursor)
                }
            }

            val afterCutoffWrite = writer.addLog("after-cutoff", sequence++)
            waitForReliabilityStat("reader catches post-cutoff write") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= afterCutoffWrite
            }

            val readerWrite = reader.addLog("reader-write-after-cutoff", sequence++)
            assertTrue(readerWrite >= afterCutoffWrite, "Reader write must stay at/above observed cluster floor")
        } finally {
            reader.close()
            writer.close()
        }
    }

    @Test
    fun malformedLogEntryDoesNotStallTailer() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-reliability", "malformed", Uuid.random().toString())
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

        var collector: Job? = null
        try {
            // Activate model listener so tail loop reads this model/shards.
            val initialReceived = CompletableDeferred<Unit>()
            collector = launch {
                reader.executeFlow(Log.scanUpdates(fromVersion = 0uL)).collect {
                    initialReceived.complete(Unit)
                }
            }
            withTimeout(10_000.milliseconds) { initialReceived.await() }

            waitForReliabilityStat("reader listener registered") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && (stats.activeListenerCountsByModelId[4u] ?: 0) > 0
            }

            val log = reader.clusterUpdateLog ?: error("Cluster log must be enabled")
            val malformedKey = log.minimalKeyAtOrAfter(0, 4u, 0uL) + byteArrayOf(1)
            reader.runTransaction { tr ->
                tr.set(malformedKey, byteArrayOf(0x01, 0x02)) // intentionally invalid encoded payload
            }

            // Produce real update to ensure tail keeps progressing after decode fault.
            val valid = writer.addLog("valid-after-malformed", 1)
            waitForReliabilityStat("reader observes valid write after malformed entry") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= valid && stats.decodedUpdates > 0
            }
        } finally {
            reader.closeAllListeners()
            collector?.cancelAndJoin()
            reader.close()
            writer.close()
        }
    }

    @Test
    fun highContentionParallelWritersStayMonotonicPerNode() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-reliability", "contention", Uuid.random().toString())
        val nodes = List(4) { idx ->
            FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = root,
                dataModelsById = dataModelsForTests,
                keepAllVersions = false,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = "node-$idx-${Uuid.random()}",
                )
            )
        }

        try {
            val results = nodes.mapIndexed { nodeIndex, node ->
                async {
                    val versions = mutableListOf<ULong>()
                    repeat(25) { i ->
                        versions += node.addLog("node-$nodeIndex-$i", (nodeIndex * 1000) + i)
                    }
                    versions
                }
            }.awaitAll()

            for (versions in results) {
                assertEquals(25, versions.size)
                for (i in 1 until versions.size) {
                    assertTrue(versions[i] > versions[i - 1], "Per-node writes must be strictly monotonic")
                }
            }
        } finally {
            nodes.forEach { it.close() }
        }
    }

    @Test
    fun cursorRewindCanCauseDuplicateDeliveryAtLeastOnce() = runBoundedIntegrationTest {
        val root = listOf("maryk", "test", "hlc-reliability", "duplicates", Uuid.random().toString())
        val readerConsumerId = "reader-${Uuid.random()}"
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
        var reader = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = root,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = readerConsumerId,
            )
        )

        try {
            val firstInitial = CompletableDeferred<Unit>()
            val firstCollector = launch {
                reader.executeFlow(Log.scanUpdates(fromVersion = 0uL)).collect {
                    firstInitial.complete(Unit)
                }
            }
            withTimeout(10_000.milliseconds) { firstInitial.await() }
            waitForReliabilityStat("reader listener active") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && (stats.activeListenerCountsByModelId[4u] ?: 0) > 0
            }

            val first = writer.addLog("dup-first", 1)
            waitForReliabilityStat("reader processes first update") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= first && stats.decodedUpdates > 0
            }
            reader.close()
            firstCollector.cancelAndJoin()

            // Simulate restart/rollback of consumer progress to force replay in retention window.
            reader = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = root,
                dataModelsById = dataModelsForTests,
                keepAllVersions = false,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = readerConsumerId,
                )
            )
            val log = reader.clusterUpdateLog ?: error("Cluster log must be enabled")
            val modelId = 4u
            val shardCount = 64 // default
            reader.runTransaction { tr ->
                for (shard in 0 until shardCount) {
                    log.writeCursorKey(tr, shard, modelId, log.minimalKeyAtOrAfter(shard, modelId, 0uL))
                }
            }
            reader.close()

            reader = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = root,
                dataModelsById = dataModelsForTests,
                keepAllVersions = false,
                clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                    enableClusterUpdateLog = true,
                    clusterUpdateLogConsumerId = readerConsumerId,
                )
            )
            val restartedInitial = CompletableDeferred<Unit>()
            val restartedCollector = launch {
                reader.executeFlow(Log.scanUpdates(fromVersion = 0uL)).collect {
                    restartedInitial.complete(Unit)
                }
            }
            withTimeout(10_000.milliseconds) { restartedInitial.await() }

            val second = writer.addLog("dup-second", 2)
            waitForReliabilityStat("decoded updates reflect replay + new update") {
                val stats = reader.getClusterUpdateLogStats()
                stats != null && stats.observedClusterHlc >= second && stats.decodedUpdates >= 2
            }
            restartedCollector.cancelAndJoin()
        } finally {
            reader.close()
            writer.close()
        }
    }
}

private suspend fun FoundationDBDataStore.addLog(message: String, sequence: Int): ULong {
    val second = sequence % 60
    val nanos = (sequence % 1_000_000) * 1_000
    val status = execute(
        Log.add(
            Log(message = message, severity = INFO, timestamp = LocalDateTime(2026, 1, 1, 12, 0, second, nanos))
        )
    ).statuses.single()
    return assertIs<AddSuccess<Log>>(status).version
}

private suspend fun waitForReliabilityStat(name: String, check: () -> Boolean) {
    repeat(80) {
        if (check()) return
        delay(100.milliseconds)
    }
    throw AssertionError("Timed out while waiting for $name")
}
