package maryk.datastore.rocksdb

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import maryk.core.clock.HLC
import maryk.core.models.key
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.rocksdb.model.modelHlcWatermarkKey
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.executeAtomic
import maryk.datastore.test.AtomicInterruptionEncryptionProvider
import maryk.datastore.test.InterruptedAtomicRecord
import maryk.datastore.test.assertAtomicEncryptionFailureRollsBack
import maryk.datastore.test.assertInterruptedAtomicState
import maryk.datastore.test.completeInterruptedAtomicOnce
import maryk.datastore.test.interruptedAtomicKey
import maryk.datastore.test.interruptedAtomicModels
import maryk.datastore.test.interruptedAtomicRequest
import maryk.datastore.test.interruptedAtomicVersion
import maryk.datastore.test.seedInterruptedAtomicRecords
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import maryk.test.models.Log

class ProcessCrashRecoveryTest {
    @Test
    fun killedWithEarlierAtomicWritesPendingPublishesNothing() = runTest(timeout = 2.minutes) {
        runCrashCase("pending", committed = false)
    }

    @Test
    fun killedAfterCommitReplaysReceiptWithoutRepeatingAllocations() = runTest(timeout = 2.minutes) {
        runCrashCase("committed", committed = true)
    }

    @Test
    fun killedWithPartiallySpentSnapshotRangeSkipsItOnReopen() = runTest(timeout = 2.minutes) {
        val directory = Files.createTempDirectory("maryk-snapshot-crash").toFile()
        val data = File(directory, "store")
        try {
            val signal = killRocksTestProcess(SnapshotProcessChild::class.java, "reserved", data, directory)
            val boundary = signal.substringAfter('\t').toULong()
            val store = RocksDBDataStore.open(relativePath = data.absolutePath, dataModelsById = interruptedAtomicModels,
                fieldEncryptionProvider = AtomicInterruptionEncryptionProvider())
            try {
                val added = store.execute(InterruptedAtomicRecord.add(interruptedAtomicKey(3) to batchAddRecord(3)))
                val status = assertIs<AddSuccess<InterruptedAtomicRecord>>(added.statuses.single())
                assertTrue(status.version > (boundary or 255uL))
                assertTrue(store.execute(InterruptedAtomicRecord.get(status.key, toVersion = boundary)).values.isEmpty())
            } finally { store.close() }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun killedDuringSecondBatchAddKeepsCommittedPrefixAndItsClock() = runTest(timeout = 2.minutes) {
        val directory = Files.createTempDirectory("maryk-batch-add-crash").toFile()
        val data = File(directory, "store")
        try {
            val signal = killRocksTestProcess(BatchAddProcessChild::class.java, "pending-second", data, directory)
            val committed = signal.substringAfter('\t').toULong()
            val store = RocksDBDataStore.open(relativePath = data.absolutePath, dataModelsById = interruptedAtomicModels,
                fieldEncryptionProvider = AtomicInterruptionEncryptionProvider())
            try {
                assertEquals(committed, store.readBatchAddWatermark())
                val rows = store.execute(InterruptedAtomicRecord.get(interruptedAtomicKey(3), interruptedAtomicKey(4))).values
                assertEquals(listOf(interruptedAtomicKey(3)), rows.map { it.key })
                assertEquals(committed, rows.single().lastVersion)
                val retried = store.execute(InterruptedAtomicRecord.add(interruptedAtomicKey(4) to batchAddRecord(4)))
                assertTrue(assertIs<AddSuccess<InterruptedAtomicRecord>>(retried.statuses.single()).version > committed)
            } finally { store.close() }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun physicalRestoreCanOnlyOpenAfterPublicationAcrossProcessDeath() = runTest(timeout = 3.minutes) {
        for (boundary in RestoreBoundary.entries) {
            val directory = Files.createTempDirectory("maryk-native-restore-crash").toFile()
            val destination = File(directory, "restored")
            suspend fun open() = RocksDBDataStore.open(relativePath = destination.absolutePath, dataModelsById = mapOf(1u to Log))
            try {
                val signal = killRocksTestProcess(PhysicalRestoreProcessChild::class.java, boundary.name, destination, directory)
                if (boundary == RestoreBoundary.Published) {
                    val store = open()
                    try {
                        val key = signal.substringAfter('\t')
                        val row = store.execute(Log.scan()).values.single()
                        assertEquals(key, row.key.toString())
                        assertEquals("restored after process death", row.values { message })
                        store.verifyStorageChecksums()
                    } finally { store.close() }
                } else if (boundary == RestoreBoundary.DestinationChecked) {
                    val store = open()
                    try {
                        assertTrue(store.execute(Log.scan()).values.isEmpty())
                    } finally { store.close() }
                } else {
                    assertFailsWith<IllegalStateException> { open() }
                }
            } finally { directory.deleteRecursively() }
        }
    }

    @Test
    fun encryptionFailureAfterEarlierAtomicWritesRollsBack() = runTest {
        val directory = Files.createTempDirectory("maryk-encryption-rollback").toFile()
        val provider = AtomicInterruptionEncryptionProvider()
        val store = RocksDBDataStore.open(relativePath = directory.absolutePath,
            dataModelsById = interruptedAtomicModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
            fieldEncryptionProvider = provider)
        try {
            assertAtomicEncryptionFailureRollsBack(store, provider)
        } finally {
            store.close()
            directory.deleteRecursively()
        }
    }

    private suspend fun runCrashCase(mode: String, committed: Boolean) {
        val directory = Files.createTempDirectory("maryk-process-crash-$mode").toFile()
        val data = File(directory, "store")
        try {
            val signal = killRocksTestProcess(ProcessCrashRecoveryChild::class.java, mode, data, directory)
            val store = RocksDBDataStore.open(relativePath = data.absolutePath,
                dataModelsById = interruptedAtomicModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
                fieldEncryptionProvider = AtomicInterruptionEncryptionProvider())
            try {
                val expectedVersion = signal.substringAfter('\t').toULongOrNull().takeIf { committed }
                // Check the persisted clock before any read, retry or subsequent mutation
                // can teach this process the committed version.
                if (committed) assertTrue(store.captureSnapshotVersion() > assertNotNull(expectedVersion))
                assertInterruptedAtomicState(store, committed)
                completeInterruptedAtomicOnce(store, expectedVersion)
            } finally {
                store.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

}

internal fun killRocksTestProcess(childClass: Class<*>, mode: String, data: File, directory: File): String {
    val barrier = File(directory, "barrier")
    val output = File(directory, "child.log")
    val child = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").absolutePath,
        "-Xmx256m", "-cp", testRuntimeClasspath(childClass), childClass.name,
        mode, data.absolutePath, barrier.absolutePath,
    ).redirectErrorStream(true).redirectOutput(output).start()
    try {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
        while (!barrier.isFile && child.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(barrier.isFile, "Child did not reach $mode barrier: ${output.readText()}")
        assertTrue(child.isAlive, "Child must still hold the open datastore: ${output.readText()}")
        val signal = barrier.readText()
        assertTrue(signal.startsWith("$mode\t"), signal)
        child.destroyForcibly()
        assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Killed child did not exit")
        assertFalse(child.isAlive)
        return signal
    } finally {
        if (child.isAlive) {
            child.destroyForcibly()
            child.waitFor(15, TimeUnit.SECONDS)
        }
    }
}

private fun testRuntimeClasspath(childClass: Class<*>): String {
    val entries = linkedSetOf<String>()
    entries += System.getProperty("java.class.path").split(File.pathSeparator).filter(String::isNotBlank)
    var loader = Thread.currentThread().contextClassLoader
    while (loader != null) {
        if (loader is URLClassLoader) loader.getURLs().filter { it.protocol == "file" }.forEach {
            entries += File(it.toURI()).absolutePath
        }
        loader = loader.parent
    }
    entries += File(childClass.protectionDomain.codeSource.location.toURI()).absolutePath
    return entries.joinToString(File.pathSeparator)
}

internal fun publishRocksProcessBarrier(target: File, value: String) {
    val temporary = File(target.parentFile, "${target.name}.pending")
    temporary.writeText(value)
    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
}

/** Launched only in a disposable child JVM; the parent kills it without running close/finally. */
object ProcessCrashRecoveryChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        require(args.size == 3)
        val mode = args[0]
        require(mode == "pending" || mode == "committed")
        val provider = AtomicInterruptionEncryptionProvider()
        val store = RocksDBDataStore.open(relativePath = args[1], dataModelsById = interruptedAtomicModels,
            keepAllVersions = true, keepUpdateHistoryIndex = true, fieldEncryptionProvider = provider)
        // A future replicated creation prevents wall-clock time from hiding a lost
        // atomic watermark after the process restarts.
        val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
        seedInterruptedAtomicRecords(store, future)
        if (mode == "pending") {
            provider.beforeEncrypt = { context ->
                if (context?.recordKey?.contentEquals(interruptedAtomicKey(2).bytes) == true) {
                    publishRocksProcessBarrier(File(args[2]), "pending\tprepared-second-member")
                    awaitCancellation()
                }
            }
            store.executeAtomic(interruptedAtomicRequest())
            error("Pending encryption barrier was not reached")
        } else {
            val response = store.executeAtomic(interruptedAtomicRequest())
            assertEquals(AtomicStatus.Committed, response.status)
            publishRocksProcessBarrier(File(args[2]), "committed\t${interruptedAtomicVersion(response)}")
            awaitCancellation()
        }
    }

}

private fun RocksDBDataStore.readBatchAddWatermark() =
    requireNotNull(db.get(getColumnFamilies(1u).model, modelHlcWatermarkKey)).readVersionBytes()

private fun batchAddRecord(id: Int) = InterruptedAtomicRecord.create {
    group with "added"
    token with "new-token-$id"
    items with listOf("first")
    allocated with mapOf(1u to "first")
    secret with "encrypted-$id"
}

object SnapshotProcessChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (phase, path, barrier) = args
        val store = RocksDBDataStore.open(relativePath = path, dataModelsById = interruptedAtomicModels,
            fieldEncryptionProvider = AtomicInterruptionEncryptionProvider())
        seedInterruptedAtomicRecords(store, HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp)
        repeat(10) { store.captureSnapshotVersion() }
        publishRocksProcessBarrier(File(barrier), "$phase\t${store.captureSnapshotVersion()}")
        awaitCancellation()
    }
}

object BatchAddProcessChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (phase, path, barrier) = args
        val provider = AtomicInterruptionEncryptionProvider()
        val store = RocksDBDataStore.open(relativePath = path, dataModelsById = interruptedAtomicModels,
            fieldEncryptionProvider = provider)
        val future = HLC(HLC().toPhysicalUnixTime() + 86_400_000uL, 0u).timestamp
        seedInterruptedAtomicRecords(store, future)
        val second = interruptedAtomicKey(4)
        provider.beforeEncrypt = { context ->
            if (context?.recordKey?.contentEquals(second.bytes) == true) {
                publishRocksProcessBarrier(File(barrier), "$phase\t${store.readBatchAddWatermark()}")
                awaitCancellation()
            }
        }
        store.execute(InterruptedAtomicRecord.add(
            interruptedAtomicKey(3) to batchAddRecord(3),
            second to batchAddRecord(4),
        ))
        error("Second add did not reach its encryption barrier")
    }
}

object PhysicalRestoreProcessChild {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (phase, destination, signal) = args
        val root = File(signal).parentFile
        val source = RocksDBDataStore.open(relativePath = File(root, "source").absolutePath, dataModelsById = mapOf(1u to Log))
        val repository = RocksDBBackupRepository.open(File(root, "backups").apply { mkdir() }.absolutePath)
        try {
            val value = Log("restored after process death")
            source.execute(Log.add(value))
            val backup = repository.createBackup(source)
            repository.restoreBackup(backup.id, destination) { boundary ->
                if (boundary.name == phase) {
                    publishRocksProcessBarrier(File(signal), "$phase\t${Log.key(value)}")
                    runBlocking { awaitCancellation() }
                }
            }
        } finally {
            repository.close()
            source.close()
        }
    }
}
