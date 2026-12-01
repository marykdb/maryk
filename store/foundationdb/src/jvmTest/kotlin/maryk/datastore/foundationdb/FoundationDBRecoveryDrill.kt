package maryk.datastore.foundationdb

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.foundationdb.model.modelUpdateHistoryLifetimePrefix
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.assertRecoveredHistoryRejectsErasure
import maryk.datastore.test.seedHistoryForRecovery
import maryk.foundationdb.Range
import maryk.test.models.Log
import maryk.test.models.Severity
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

private data class RecoveryCase(
    val history: Boolean,
    val added: AddSuccess<UniqueModel>,
    val softDeletedKey: Key<UniqueModel>,
    val request: AtomicRequest,
    val receipt: AtomicResponse,
    val generated: AddSuccess<UniqueModel>,
)

private suspend fun openRecoveryJournal(cluster: File, consumer: String) = FoundationDBDataStore.open(
    fdbClusterFilePath = cluster.path,
    directoryPath = listOf("maryk", "recovery-journal"),
    dataModelsById = mapOf(1u to LaggedSnapshotRecord),
    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
        enableClusterUpdateLog = true,
        clusterUpdateLogConsumerId = consumer,
        clusterUpdateLogShardCount = 1,
    ),
)

private suspend fun FoundationDBDataStore.appendRecoveryItem(key: Key<LaggedSnapshotRecord>, value: String): ULong {
    val model = LaggedSnapshotRecord
    val append = ListChange(model.ref { items }.change(addValuesToEnd = listOf(value)))
    return assertIs<ChangeSuccess<LaggedSnapshotRecord>>(execute(model.change(key.change(append))).statuses.single()).version
}

private suspend fun verifyRecoveryAppends(
    reader: FoundationDBDataStore,
    writer: FoundationDBDataStore,
    key: Key<LaggedSnapshotRecord>,
    before: List<String>,
    vararg appends: String,
): ByteArray = withTimeout(20_000) {
    coroutineScope {
        val model = LaggedSnapshotRecord
        val request = model.get(key)
        val events = Channel<IsUpdateResponse<LaggedSnapshotRecord>>(8)
        val listener = launch { reader.executeFlow(request).collect(events::send) }
        try {
            var image = assertIs<InitialValuesUpdate<LaggedSnapshotRecord>>(events.receive()).values
            assertEquals(before, image.single().values { items })
            val log = requireNotNull(reader.clusterUpdateLog)
            val versions = appends.map { writer.appendRecoveryItem(key, it) }
            for (version in versions) {
                val change = assertIs<ChangeUpdate<LaggedSnapshotRecord>>(events.receive())
                assertEquals(version, change.version)
                image = processUpdateResponse(change, image)
            }
            assertEquals(before + appends.toList(), image.single().values { items })
            assertEquals(reader.execute(request).values, image)

            // The listener can receive a change before its consumer cursor is durable.
            var durableCursor: ByteArray? = null
            while (durableCursor == null) {
                durableCursor = reader.runTransaction { tr ->
                    log.readCursorKey(tr, 0, 1u)?.takeIf { log.tailOnce(tr, 0, 1u, it, limit = 1).lastKey == null }
                }
                if (durableCursor == null) delay(10)
            }
            durableCursor
        } finally {
            listener.cancelAndJoin()
            events.cancel()
        }
    }
}

/** Explicit operator drill, outside jvmTest: never connects to the configured application/test cluster. */
fun main() = runBlocking {
    val workspace = Files.createTempDirectory("maryk-fdb-recovery-").toRealPath().toFile()
    val children = mutableListOf<Process>()
    var commandNumber = 0
    fun tool(name: String): String = System.getenv("FDB_RECOVERY_BIN_DIR")
        ?.let { File(it, name).absolutePath } ?: name

    fun command(name: String, vararg arguments: String): String {
        val output = File(workspace, "command-${commandNumber++}.log")
        val process = ProcessBuilder(listOf(tool(name)) + arguments)
            .directory(workspace).redirectErrorStream(true).redirectOutput(output).start()
        children.add(process)
        check(process.waitFor(180, TimeUnit.SECONDS)) { "$name timed out; see $output" }
        check(process.exitValue() == 0) { "$name failed: ${output.readText().takeLast(4000)}" }
        return output.readText()
    }

    fun daemon(name: String, vararg arguments: String) {
        val output = File(workspace, "$name-${children.size}.log")
        children.add(ProcessBuilder(listOf(tool(name)) + arguments)
            .directory(workspace).redirectErrorStream(true).redirectOutput(output).start())
    }

    fun cluster(name: String): File {
        val directory = File(workspace, name).apply { mkdirs() }
        val port = ServerSocket(0).use { it.localPort }
        val clusterFile = File(directory, "fdb.cluster").apply {
            writeText("$name:$name@127.0.0.1:$port\n")
        }
        daemon("fdbserver", "-C", clusterFile.path, "-p", "127.0.0.1:$port",
            "-d", File(directory, "data").path, "-L", directory.path,
            "--locality-machineid", name, "--locality-zoneid", name,
            "--memory", "512MiB", "--storage-memory", "256MiB", "--cache-memory", "64MiB",
            "--knob_min_available_space_ratio=0.001", "--knob_disable_posix_kernel_aio=1")
        command("fdbcli", "-C", clusterFile.path, "--timeout", "30", "--exec",
            "configure new single ssd logs=1 commit_proxies=1 grv_proxies=1")
        command("fdbcli", "-C", clusterFile.path, "--timeout", "30", "--exec", "status minimal")
        daemon("backup_agent", "-C", clusterFile.path, "--logdir", directory.path)
        return clusterFile
    }

    suspend fun open(cluster: File, history: Boolean) = FoundationDBDataStore.open(
        fdbClusterFilePath = cluster.path,
        directoryPath = listOf("maryk", if (history) "history" else "current"),
        dataModelsById = mapOf(1u to UniqueModel, 2u to Log),
        keepAllVersions = history,
        keepUpdateHistoryIndex = history,
    )

    try {
        println("Recovery drill artifacts: $workspace")
        val versions = listOf("fdbserver", "fdbcli", "fdbbackup", "fdbrestore", "backup_agent")
            .associateWith { command(it, "--version").lineSequence().first() }
        val releasePattern = Regex("v\\d+\\.\\d+\\.\\d+")
        val releases = versions.values.map { releasePattern.find(it)?.value }
        check(releases.none { it == null } && releases.toSet().size == 1) {
            "Use matching FoundationDB tools: $versions"
        }
        println(versions.values.first())
        val source = cluster("source")
        val target = cluster("target")
        // Compare every user key, including DirectoryLayer metadata and allocator state, before Maryk reopens.
        fun userRows(clusterFile: File): List<Pair<List<Byte>, List<Byte>>> {
            val database = openFoundationDatabase(clusterFile.path)
            return try {
                database.run { transaction ->
                    transaction.getRange(Range(byteArrayOf(), byteArrayOf(0xff.toByte())))
                        .asList().awaitResult().map { it.key.toList() to it.value.toList() }
                }
            } finally {
                database.close()
            }
        }
        val checks = listOf(false, true).map { history ->
            val store = open(source, history)
            try {
                assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("Recovery index fixture"))).statuses.single())
                val added = assertIs<AddSuccess<UniqueModel>>(store.execute(UniqueModel.add(
                    UniqueModel.create { email with "before@example.org" }
                )).statuses.single())
                val request = AtomicRequest(
                    "physical-recovery-$history",
                    UniqueModel.change(added.key.change(Change(UniqueModel.email.ref() with "after@example.org"))),
                    UniqueModel.add(UniqueModel.create { email with "receipt@example.org" }),
                )
                val receipt = store.executeAtomic(request)
                assertEquals(AtomicStatus.Committed, receipt.status)
                val generated = assertIs<AddSuccess<UniqueModel>>(
                    assertIs<AddResponse<UniqueModel>>(receipt.responses[1]).statuses.single()
                )
                val deleted = assertIs<AddSuccess<UniqueModel>>(store.execute(UniqueModel.add(
                    UniqueModel.create { email with "deleted@example.org" }
                )).statuses.single())
                assertIs<DeleteSuccess<UniqueModel>>(store.execute(UniqueModel.delete(deleted.key)).statuses.single())
                val purged = assertIs<AddSuccess<UniqueModel>>(store.execute(UniqueModel.add(
                    UniqueModel.create { email with "purged@example.org" }
                )).statuses.single())
                assertIs<DeleteSuccess<UniqueModel>>(store.execute(
                    UniqueModel.delete(purged.key, hardDelete = true)
                ).statuses.single())
                RecoveryCase(history, added, deleted.key, request, receipt, generated)
            } finally {
                store.close()
            }
        }
        val legacy = open(source, true)
        val legacyKey = try {
            val key = seedHistoryForRecovery(legacy)
            val modelPrefix = legacy.getTableDirs(2u).modelPrefix
            legacy.runTransaction(2u) { it.clear(packKey(modelPrefix, modelUpdateHistoryLifetimePrefix, key.bytes)) }
            key
        } finally {
            legacy.close()
        }
        val journalWriter = openRecoveryJournal(source, "writer")
        val (journalKey, savedCursor) = try {
            val model = LaggedSnapshotRecord
            val added = assertIs<AddSuccess<LaggedSnapshotRecord>>(journalWriter.execute(model.add(model.create {
                enabled with "yes"
                rank with "stable"
                items with listOf("initial")
            })).statuses.single())
            val reader = openRecoveryJournal(source, "reader")
            val cursor = try {
                verifyRecoveryAppends(reader, journalWriter, added.key, listOf("initial"), "before backup")
            } finally {
                reader.close()
            }
            journalWriter.appendRecoveryItem(added.key, "covered by opening snapshot")
            added.key to cursor
        } finally {
            journalWriter.close()
        }
        val expected = userRows(source)
        check(expected.isNotEmpty())
        val backupBase = File(workspace, "backups").apply { mkdirs() }.toPath().toUri().toString()
        command("fdbbackup", "start", "-C", source.path, "-d", backupBase, "-w")
        val container = File(workspace, "backups").listFiles()!!.single { it.isDirectory }.toPath().toUri().toString()
        val description = command("fdbbackup", "describe", "-d", container)
        File(workspace, "backup-description.txt").writeText(description)
        // Make the live source diverge after backup; recovery must retain the backed-up state.
        val live = open(source, false)
        try {
            assertIs<DeleteSuccess<UniqueModel>>(live.execute(
                UniqueModel.delete(checks.first().added.key, hardDelete = true)
            ).statuses.single())
        } finally {
            live.close()
        }
        check(userRows(source) != expected)
        command("fdbrestore", "start", "--dest-cluster-file", target.path, "-r", container, "-w")
        assertEquals(expected, userRows(target), "Restored user keyspace differs, including directory metadata")
        val restoredReader = openRecoveryJournal(target, "reader")
        try {
            val log = requireNotNull(restoredReader.clusterUpdateLog)
            val recoveredCursor = restoredReader.runTransaction { log.readCursorKey(it, 0, 1u) }
            check(recoveredCursor != null && savedCursor.contentEquals(recoveredCursor)) {
                "The durable consumer cursor changed during backup and recovery"
            }
            val restoredWriter = openRecoveryJournal(target, "writer")
            try {
                verifyRecoveryAppends(
                    restoredReader, restoredWriter, journalKey,
                    listOf("initial", "before backup", "covered by opening snapshot"),
                    "after recovery", "barrier",
                )
            } finally {
                restoredWriter.close()
            }
        } finally {
            restoredReader.close()
        }
        for ((history, added, deletedKey, request, receipt, generated) in checks) {
            val restored = open(target, history)
            try {
                val current = restored.execute(UniqueModel.get(added.key)).values.single()
                assertEquals("after@example.org", current.values { email })
                assertEquals(added.version, current.firstVersion)
                assertEquals("Recovery index fixture", restored.execute(Log.scan(
                    where = Equals(Log.severity.ref() with Severity.INFO)
                )).values.single().values { message })
                assertEquals(0, restored.execute(UniqueModel.get(deletedKey)).values.size)
                assertEquals(1, restored.execute(UniqueModel.get(deletedKey, filterSoftDeleted = false)).values.size)
                assertEquals(receipt, restored.executeAtomic(request), "Retry after recovery must return the original receipt")
                val recoveredAddition = restored.execute(UniqueModel.scan(
                    where = Equals(UniqueModel.email.ref() with "receipt@example.org")
                )).values.single()
                assertEquals(generated.key, recoveredAddition.key)
                assertEquals(generated.version, recoveredAddition.firstVersion)
                assertEquals(generated.version, recoveredAddition.lastVersion)
                if (history) {
                    assertEquals("before@example.org", restored.execute(UniqueModel.get(
                        added.key, toVersion = added.version
                    )).values.single().values { email })
                    assertEquals(2, restored.execute(UniqueModel.getChanges(added.key)).changes.single().changes.size)
                }
                assertIs<ValidationFail<UniqueModel>>(restored.execute(UniqueModel.add(
                    UniqueModel.create { email with "after@example.org" }
                )).statuses.single())
                val changed = assertIs<ChangeSuccess<UniqueModel>>(restored.execute(UniqueModel.change(
                    added.key.change(Change(UniqueModel.email.ref() with "recovered@example.org"))
                )).statuses.single())
                check(changed.version > current.lastVersion)
            } finally {
                restored.close()
            }
        }
        val restoredLegacy = open(target, true)
        try {
            val modelPrefix = restoredLegacy.getTableDirs(2u).modelPrefix
            assertNull(restoredLegacy.runTransaction(2u) {
                it.get(packKey(modelPrefix, modelUpdateHistoryLifetimePrefix, legacyKey.bytes)).awaitResult()
            })
            assertRecoveredHistoryRejectsErasure(restoredLegacy, restoredLegacy, legacyKey)
        } finally {
            restoredLegacy.close()
        }
        println("PASS: exact keyspace, current/history reads, uniqueness, generated-key receipts, live journal resume and history cursor erasure detection.")
    } finally {
        children.asReversed().forEach { process ->
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
            }
        }
        println("Disposable processes stopped. Artifacts retained at $workspace")
    }
}
