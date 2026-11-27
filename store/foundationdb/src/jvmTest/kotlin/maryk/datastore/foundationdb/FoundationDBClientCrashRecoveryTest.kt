package maryk.datastore.foundationdb

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup
import maryk.test.models.SimpleMarykModel
import maryk.core.clock.HLC
import maryk.core.properties.types.Bytes
import maryk.datastore.foundationdb.clusterlog.ClusterLogDeletion
import maryk.foundationdb.MutationType
import maryk.test.models.Log
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.shared.executeAtomic
import maryk.datastore.test.AtomicInterruptionEncryptionProvider
import maryk.datastore.test.assertInterruptedAtomicState
import maryk.datastore.test.completeInterruptedAtomicOnce
import maryk.datastore.test.interruptedAtomicKey
import maryk.datastore.test.interruptedAtomicModels
import maryk.datastore.test.interruptedAtomicRequest
import maryk.datastore.test.interruptedAtomicVersion
import maryk.datastore.test.seedInterruptedAtomicRecords
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private suspend fun openCrashStore(cluster: String, name: String, provider: AtomicInterruptionEncryptionProvider) =
    FoundationDBDataStore.open(
        fdbClusterFilePath = cluster, directoryPath = listOf("maryk", "client-crash", name),
        dataModelsById = interruptedAtomicModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        fieldEncryptionProvider = provider,
    )

private suspend fun <T> withCursorStore(
    cluster: String, name: String, consumer: String, block: suspend (FoundationDBDataStore) -> T,
): T {
    val store = FoundationDBDataStore.open(
        fdbClusterFilePath = cluster, directoryPath = listOf("maryk", "cursor-crash", name),
        dataModelsById = mapOf(1u to Log),
        clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
            enableClusterUpdateLog = true, clusterUpdateLogConsumerId = consumer, clusterUpdateLogShardCount = 1,
        ),
    )
    try { return block(store) } finally { store.close() }
}

private suspend fun openRestoreStore(cluster: String, name: String, role: String) =
    FoundationDBDataStore.open(
        fdbClusterFilePath = cluster,
        directoryPath = listOf("maryk", "portable-restore-crash", name, role),
        dataModelsById = mapOf(1u to SimpleMarykModel),
        keepAllVersions = true, keepUpdateHistoryIndex = true,
    )

class FoundationDBClientCrashRecoveryTest {
    @Test
    fun killedClientLeavesPendingAtomicWriteAbsent() = runTest(timeout = 2.minutes) {
        runCrashCase(committed = false)
    }

    @Test
    fun killedClientAfterCommitLeavesOriginalReceipt() = runTest(timeout = 2.minutes) {
        runCrashCase(committed = true)
    }

    @Test
    fun killedClientBeforeAndAfterLegacyCursorActivationRecoversDurablePosition() = runTest(timeout = 2.minutes) {
        val name = Uuid.random().toString()
        val cluster = File("fdb.cluster").absolutePath
        val key = Bytes(ByteArray(Log.Meta.keyByteSize))
        val clock = HLC().timestamp
        val (legacy, activation) = withCursorStore(cluster, name, "reader") { store ->
            withCursorStore(cluster, name, "writer") { writer ->
                val source = requireNotNull(writer.clusterUpdateLog)
                for (revision in listOf(clock + 10uL, clock + 20uL)) {
                    val update = ClusterLogDeletion(key, revision, hardDelete = true)
                    writer.runTransaction { tr ->
                        tr.mutate(MutationType.SET_VERSIONSTAMPED_KEY, source.buildLegacyLogKey(1u, update),
                            source.encodeValue(1u, update, Log))
                    }
                }
                for (revision in listOf(clock + 40uL, clock + 5uL)) {
                    writer.runTransaction { tr -> source.append(tr, 1u, ClusterLogDeletion(key, revision, hardDelete = true)) }
                }
            }
            val log = requireNotNull(store.clusterUpdateLog)
            val drained = store.runTransaction { tr -> log.tailOnce(tr, 0, 1u, null, 10) }
            assertEquals(listOf(clock + 10uL, clock + 20uL), drained.decoded.map { it.update.version })
            val legacy = assertNotNull(drained.lastKey)
            store.runTransaction { tr -> log.writeCursorKey(tr, 0, 1u, legacy) }
            val proposal = store.runTransaction { tr -> log.tailOnce(tr, 0, 1u, legacy, 10) }
            assertTrue(proposal.decoded.isEmpty())
            legacy to assertNotNull(proposal.lastKey)
        }

        assertEquals("cursor-before", killClient(cluster, name, "cursor-before"))
        withCursorStore(cluster, name, "reader") { store ->
            val log = requireNotNull(store.clusterUpdateLog)
            assertContentEquals(legacy, store.runTransaction { tr -> log.readCursorKey(tr, 0, 1u) })
        }
        assertEquals("cursor-after", killClient(cluster, name, "cursor-after"))
        withCursorStore(cluster, name, "reader") { store ->
            val log = requireNotNull(store.clusterUpdateLog)
            val saved = store.runTransaction { tr -> log.readCursorKey(tr, 0, 1u) }
            assertContentEquals(activation, saved)
            val caughtUp = store.runTransaction { tr -> log.tailOnce(tr, 0, 1u, saved, 10) }
            assertEquals(listOf(clock + 40uL, clock + 5uL), caughtUp.decoded.map { it.update.version })
            store.runTransaction { tr -> log.writeCursorKey(tr, 0, 1u, assertNotNull(caughtUp.lastKey)) }
        }
        withCursorStore(cluster, name, "reader") { store ->
            val log = requireNotNull(store.clusterUpdateLog)
            assertTrue(store.runTransaction { tr ->
                log.tailOnce(tr, 0, 1u, assertNotNull(log.readCursorKey(tr, 0, 1u)), 10).decoded.isEmpty()
            })
        }
    }

    @Test
    fun killedClientBetweenPortableHistoryBatchesCanResumeExactlyOnce() = runTest(timeout = 2.minutes) {
        val cluster = File("fdb.cluster").absolutePath
        val name = Uuid.random().toString()
        val model = SimpleMarykModel
        val query = model.scan(allowTableScan = true)
        val source = openRestoreStore(cluster, name, "source")
        try {
            val inserted = listOf("ha first group", "ha second group", "ha third group").map { label ->
                assertIs<AddSuccess<SimpleMarykModel>>(
                    source.execute(model.add(model.create { value with label })).statuses.single(),
                )
            }
            assertEquals("restore-prefix", killClient(cluster, name, "restore-prefix"))
            val target = openRestoreStore(cluster, name, "target")
            try {
                assertEquals(listOf(inserted.first().key), target.execute(query).values.map { it.key })
                val archive = AtomicRestoreBackup()
                source.backup(archive, snapshotVersion = source.execute(SimpleMarykModel.scan(allowTableScan = true))
                    .values.maxOf { it.lastVersion } + 1uL, batchSize = 1u)
                target.restore(archive, requireEmpty = false)
                assertEquals(source.execute(query).values, target.execute(query).values)
                val history = model.getChanges(*inserted.map { it.key }.toTypedArray(), maxVersions = 20u)
                assertEquals(source.execute(history).changes, target.execute(history).changes)
            } finally {
                target.close()
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun killedClientDuringStorageConversionResumesDataAndIndexes() = runTest(timeout = 2.minutes) {
        StorageFormatUpgradeTest().verifyReleasedValuesAndIndexes { directory ->
            val cluster = File("fdb.cluster").absolutePath
            assertEquals("conversion", killClient(cluster, directory.last(), "conversion"))
            withContext(Dispatchers.Default) { delay(4_000) }
        }
    }

    private suspend fun runCrashCase(committed: Boolean) {
        val name = Uuid.random().toString()
        val cluster = File("fdb.cluster").absolutePath
        val signal = killClient(cluster, name, committed.toString())
        val version = if (committed) signal.toULong() else {
            assertEquals("pending", signal)
            null
        }
        val store = openCrashStore(cluster, name, AtomicInterruptionEncryptionProvider())
        try {
            assertInterruptedAtomicState(store, committed)
            completeInterruptedAtomicOnce(store, version)
        } finally { store.close() }
    }

    private fun killClient(cluster: String, name: String, mode: String): String {
        val directory = Files.createTempDirectory("maryk-fdb-client-crash").toFile()
        val barrier = File(directory, "barrier")
        val output = File(directory, "child.log")
        val entry = FoundationDBClientCrashChild::class.java
        val classpath = linkedSetOf<String>()
        classpath += System.getProperty("java.class.path").split(File.pathSeparator).filter(String::isNotBlank)
        var loader = Thread.currentThread().contextClassLoader
        while (loader != null) {
            if (loader is URLClassLoader) loader.getURLs().filter { it.protocol == "file" }.forEach {
                classpath += File(it.toURI()).absolutePath
            }
            loader = loader.parent
        }
        classpath += File(entry.protectionDomain.codeSource.location.toURI()).absolutePath
        val child = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").absolutePath, "-Xmx256m",
            "-cp", classpath.joinToString(File.pathSeparator), entry.name,
            cluster, name, mode, barrier.absolutePath,
        ).redirectErrorStream(true).redirectOutput(output).start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
            while (!barrier.isFile && child.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(barrier.isFile && child.isAlive, "Child did not reach the commit barrier: ${output.readText()}")
            val signal = barrier.readText()
            child.destroyForcibly()
            assertTrue(child.waitFor(15, TimeUnit.SECONDS))
            return signal
        } finally {
            if (child.isAlive) {
                child.destroyForcibly()
                child.waitFor(15, TimeUnit.SECONDS)
            }
            directory.deleteRecursively()
        }
    }
}

object FoundationDBClientCrashChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        require(args.size == 4)
        val (cluster, name, mode, barrierPath) = args
        suspend fun stopAtBarrier(signal: String): Nothing {
            val barrier = File(barrierPath)
            val temporary = File(barrier.parentFile, "barrier.pending")
            temporary.writeText(signal)
            Files.move(temporary.toPath(), barrier.toPath(), StandardCopyOption.ATOMIC_MOVE)
            awaitCancellation()
        }
        if (mode.startsWith("cursor-")) {
            withCursorStore(cluster, name, "reader") { store ->
                val log = requireNotNull(store.clusterUpdateLog)
                store.runTransaction { tr ->
                    val before = assertNotNull(log.readCursorKey(tr, 0, 1u))
                    val activation = log.tailOnce(tr, 0, 1u, before, 10)
                    assertTrue(activation.decoded.isEmpty())
                    log.writeCursorKey(tr, 0, 1u, assertNotNull(activation.lastKey))
                    if (mode == "cursor-before") runBlocking { stopAtBarrier(mode) }
                }
                stopAtBarrier(mode)
            }
        }
        if (mode == "conversion") {
            afterFoundationDbStorageFormatCheckpointForTests.value = {
                runBlocking { stopAtBarrier(mode) }
            }
            FoundationDBDataStore.open(
                fdbClusterFilePath = cluster, directoryPath = listOf("maryk", name),
                dataModelsById = mapOf(2u to SimpleMarykModel), keepAllVersions = true, keepUpdateHistoryIndex = true,
                migrationLeaseConfiguration = FoundationDBMigrationLeaseConfiguration(
                    migrationLeaseTimeoutMs = 3_000, migrationLeaseHeartbeatMs = 500,
                ),
            ).close()
            error("Conversion never reached a durable source-removal checkpoint")
        }
        if (mode == "restore-prefix") {
            val source = openRestoreStore(cluster, name, "source")
            val target = openRestoreStore(cluster, name, "target")
            val archive = AtomicRestoreBackup()
            source.backup(archive, snapshotVersion = source.execute(SimpleMarykModel.scan(allowTableScan = true))
                    .values.maxOf { it.lastVersion } + 1uL, batchSize = 1u)
            val interrupted = object : IsDataStore by target, VersionedRestoreDataStore by target {
                override suspend fun restoreVersion(request: RestoreVersionRequest) {
                    target.restoreVersion(request)
                    stopAtBarrier(mode)
                }
            }
            interrupted.restore(archive)
            error("Restore never reached the first committed batch")
        }
        val provider = AtomicInterruptionEncryptionProvider()
        val store = openCrashStore(cluster, name, provider)
        val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
        seedInterruptedAtomicRecords(store, future)
        if (!mode.toBooleanStrict()) {
            provider.beforeEncrypt = { context ->
                if (context?.recordKey?.contentEquals(interruptedAtomicKey(2).bytes) == true) stopAtBarrier("pending")
            }
        }
        val response = store.executeAtomic(interruptedAtomicRequest())
        check(mode == "true") { "The pending-write barrier was not reached" }
        assertEquals(AtomicStatus.Committed, response.status)
        stopAtBarrier(interruptedAtomicVersion(response).toString())
    }
}
