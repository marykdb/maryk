package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.properties.types.Bytes
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.rocksdb.RocksDBBackupRepository
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicInterruptionEncryptionProvider
import maryk.datastore.test.InterruptedAtomicRecord
import maryk.datastore.test.assertInterruptedAtomicState
import maryk.datastore.test.interruptedAtomicKey
import maryk.datastore.test.interruptedAtomicModels
import maryk.datastore.test.interruptedAtomicRequest
import maryk.datastore.test.seedInterruptedAtomicRecords
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

object ReceiptRecoveryBoundaryProbe {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        withTimeout(90_000) {
            val (phase, path, mode) = args
            val dir = File(path)
            when (phase) {
                "origin" -> serve(dir, mode, original = true, port = 0)
                "replacement" -> serve(dir, mode, original = false, port = args[3].toInt())
                "recovered" -> serve(dir, mode, original = false, port = args[3].toInt(), recovered = true)
                "client" -> resolve(dir, mode, args[3].toInt())
                "capture-after" -> open(dir.resolve("source")).useStore { capture(dir, it) }
                "restore-portable" -> restorePortable(dir)
                "verify" -> verify(dir, mode)
                else -> error("Unknown receipt boundary phase $phase")
            }
        }
    }

    private fun replacementPath(dir: File, mode: String) = dir.resolve(when (mode) {
        "different-store", "different-store-matching-receipt", "different-store-then-origin" -> "different"
        "older-backup", "older-backup-matching-receipt", "older-backup-then-origin",
        "backup-with-receipt", "portable-restore" -> "restored"
        "before-commit", "before-receipt" -> "source"
        else -> error("Unknown receipt boundary $mode")
    })

    private suspend fun open(path: File, provider: AtomicInterruptionEncryptionProvider = AtomicInterruptionEncryptionProvider()) =
        RocksDBDataStore.open(
            relativePath = path.absolutePath, dataModelsById = interruptedAtomicModels,
            keepAllVersions = true, fieldEncryptionProvider = provider,
        )

    private suspend fun <T> RocksDBDataStore.useStore(block: suspend (RocksDBDataStore) -> T): T =
        try { block(this) } finally { close() }

    private suspend fun capture(dir: File, source: RocksDBDataStore) {
        val path = dir.resolve("backups").also { check(it.isDirectory || it.mkdir()) }
        val repository = RocksDBBackupRepository.open(path.absolutePath)
        try {
            val backup = repository.createBackup(source)
            publish(dir.resolve("backup-id"), backup.id.toString())
        } finally {
            repository.close()
        }
    }

    private suspend fun restorePortable(dir: File) {
        val chunks = mutableListOf<DataStoreBackupChunk>()
        var published = false
        val archivedManifest = open(dir.resolve("source")).useStore { source ->
            source.backup(object : DataStoreBackupWriter {
                override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreBackupChunk) { chunks += chunk }
                override suspend fun complete() { published = true }
            }, batchSize = 1u)
        }
        assertTrue(published)
        open(replacementPath(dir, "portable-restore")).useStore { target ->
            val replay = target.restore(object : DataStoreBackupReader {
                override val manifest = archivedManifest
                override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
                    for (chunk in chunks) consumer(chunk)
                }
            })
            assertEquals(2uL, replay.records)
        }
        println("PASS portable restore imported retained rows at cutoff ${archivedManifest.snapshotVersion}")
    }

    private suspend fun serve(dir: File, mode: String, original: Boolean, port: Int, recovered: Boolean = false) {
        val path = if (original || recovered) dir.resolve("source") else replacementPath(dir, mode)
        if (!original && !recovered && (mode.startsWith("older-backup") || mode == "backup-with-receipt")) {
            val repository = RocksDBBackupRepository.open(dir.resolve("backups").absolutePath)
            try {
                val id = dir.resolve("backup-id").readText().toInt()
                val restored = repository.restoreBackup(id, path.absolutePath)
                assertTrue(restored.keepAllVersions)
                println("Restored physical backup id=$id mode=$mode")
            } finally {
                repository.close()
            }
        }
        val provider = AtomicInterruptionEncryptionProvider()
        open(path, provider).useStore { store ->
            if (original && !mode.startsWith("different-store")) {
                seedInterruptedAtomicRecords(store)
                if (mode.startsWith("older-backup")) capture(dir, store)
            }
            if (original && mode in setOf("before-commit", "before-receipt")) {
                provider.beforeEncrypt = { context ->
                    val barrier = when {
                        mode == "before-commit" && context?.recordKey?.contentEquals(interruptedAtomicKey(2).bytes) == true ->
                            "First member staged; second member blocked in field encryption"
                        mode == "before-receipt" && context?.modelId == 0u ->
                            "All transaction members staged; blocked while encrypting the receipt"
                        else -> null
                    }
                    if (barrier != null && dir.resolve("commit-armed").isFile) {
                        publish(dir.resolve("pre-commit"), barrier)
                        awaitCancellation()
                    }
                }
            }
            val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
                remoteStoreModule(store)
            }.start(wait = false)
            try {
                val phase = when {
                    original -> "origin"
                    recovered -> "recovered"
                    else -> "replacement"
                }
                publish(dir.resolve("$phase-ready"), server.engine.resolvedConnectors().single().port.toString())
                awaitCancellation()
            } finally {
                server.stop(0, 1000)
            }
        }
    }

    private suspend fun resolve(dir: File, mode: String, port: Int) {
        LoopbackRemoteFaultProxy(port).use { proxy ->
            val config = RemoteStoreConfig(proxy.baseUrl)
            val client = RemoteDataStore.connect(config)
            try {
                var openingRevision: Bytes? = null
                var submitted: TransactionRequest? = null
                val recording = object : IsDataStore by client, TransactionalDataStore by client {
                    override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                        if (request.commit && submitted == null) submitted = request
                        val response = client.executeTransaction(request)
                        if (!request.commit && request.requests.isEmpty()) openingRevision = response.revision
                        return response
                    }
                }
                val tx = recording.beginTransaction("receipt-recovery-boundary")
                if (mode.startsWith("different-store")) {
                    tx.execute(InterruptedAtomicRecord.add(interruptedAtomicKey(1) to InterruptedAtomicRecord.create {
                        group with "origin-only"
                        token with "first"
                        items with emptyList()
                        allocated with emptyMap()
                        secret with "origin-only"
                    }))
                } else {
                    tx.executeBatch(interruptedAtomicRequest().requests)
                }
                val wire = if (mode in setOf("before-commit", "before-receipt")) null else proxy.observeNextExecute(dropResponse = true)
                publish(dir.resolve("commit-armed"), "commit submitted")
                assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
                val dropped = wire?.let { withTimeout(12_000) { it.await() } }
                if (dropped != null) {
                    assertTrue(dropped.isNotEmpty())
                    publish(dir.resolve("commit-response-dropped"), "${dropped.size} bytes")
                }
                withTimeout(20_000) {
                    while (!dir.resolve("replacement-ready").isFile) delay(20)
                }
                val current = RemoteDataStore.connect(config)
                try {
                    val revision = current.executeTransaction(TransactionRequest("read-opening-revision")).revision
                    if (mode !in setOf("backup-with-receipt", "portable-restore")) {
                        assertEquals(assertNotNull(openingRevision), revision)
                    }
                    if (mode.endsWith("-matching-receipt")) {
                        val foreign = current.executeTransaction(assertNotNull(submitted))
                        assertEquals(TransactionStatus.Committed, foreign.status)
                        publish(dir.resolve("foreign-version"), assertNotNull(foreign.version).toString())
                    }
                } finally {
                    current.close()
                }
                if (mode == "backup-with-receipt") {
                    val lostLookup = proxy.observeNextExecute(dropResponse = true, path = RemoteStoreProtocol.transactionReceiptPath)
                    assertEquals(TransactionStatus.OutcomeUnknown, tx.resolveCommit().status)
                    assertContentEquals(assertNotNull(dropped), withTimeout(12_000) { lostLookup.await() })
                    println("PASS $mode first lookup response lost; retry remains eligible")
                }
                val differentStore = mode.startsWith("different-store") || mode == "portable-restore"
                val reply = if (differentStore) null else proxy.observeNextSuccessfulExecute(RemoteStoreProtocol.transactionReceiptPath)
                val outcome = tx.resolveCommit()
                val bytes = reply?.let { withTimeout(12_000) { it.await() } }
                if (mode == "backup-with-receipt") {
                    assertEquals(TransactionStatus.Committed, outcome.status, outcome.message)
                    assertContentEquals(assertNotNull(dropped), assertNotNull(bytes))
                    assertEquals(outcome, tx.resolveCommit())
                    println("PASS $mode returned original ${assertNotNull(bytes).size} receipt bytes")
                } else {
                    println("$mode lookup status=${outcome.status} equalToOriginal=${bytes?.let { dropped?.contentEquals(it) }}")
                    assertEquals(TransactionStatus.OutcomeUnknown, outcome.status, outcome.message)
                    val expected = if (differentStore) "HTTP 409 Conflict" else "No matching committed transaction receipt"
                    assertTrue(outcome.message.orEmpty().contains(expected), outcome.message)
                    assertEquals(TransactionStatus.OutcomeUnknown, tx.resolveCommit().status)
                    println("PASS $mode returned OutcomeUnknown")
                }
                if (mode in setOf("different-store-then-origin", "older-backup-then-origin")) {
                    publish(dir.resolve("first-refused"), "Retained transaction could not confirm the commit at the temporary endpoint")
                    withTimeout(20_000) {
                        while (!dir.resolve("recovered-ready").isFile) delay(20)
                    }
                    val originalWire = proxy.observeNextSuccessfulExecute(RemoteStoreProtocol.transactionReceiptPath)
                    val recovered = tx.resolveCommit()
                    assertEquals(TransactionStatus.Committed, recovered.status, recovered.message)
                    assertContentEquals(assertNotNull(dropped), withTimeout(12_000) { originalWire.await() })
                    println("PASS $mode recovered the original receipt with the same retained transaction")
                }
                // SIGKILL closes the proxy's in-flight upstream socket before the commit reply.
                if (mode !in setOf("before-commit", "before-receipt")) proxy.verifyForwarding()
            } finally {
                client.close()
            }
        }
    }

    private suspend fun verify(dir: File, mode: String) {
        val replacementIdentity = open(replacementPath(dir, mode)).useStore { store ->
            when (mode) {
                "different-store", "different-store-then-origin" ->
                    assertTrue(store.execute(InterruptedAtomicRecord.scan(allowTableScan = true)).values.isEmpty())
                "different-store-matching-receipt" -> {
                    val key = interruptedAtomicKey(1)
                    val foreignVersion = dir.resolve("foreign-version").readText().toULong()
                    val revisions = store.execute(InterruptedAtomicRecord.getChanges(key)).changes.single().changes
                    assertEquals(1, revisions.size)
                    assertEquals(foreignVersion, revisions.single().version)
                }
                "backup-with-receipt", "older-backup-matching-receipt", "portable-restore" -> verifyCommitted(store)
                else -> assertInterruptedAtomicState(store, committed = false)
            }
            assertNotNull(store.transactionReceiptStoreId)
        }
        if (mode.startsWith("older-backup") || mode == "backup-with-receipt") {
            open(dir.resolve("source")).useStore { store ->
                assertEquals(replacementIdentity, store.transactionReceiptStoreId)
                verifyCommitted(store)
            }
        } else if (mode == "portable-restore") {
            open(dir.resolve("source")).useStore { store ->
                assertNotEquals(replacementIdentity, store.transactionReceiptStoreId)
                verifyCommitted(store)
            }
        } else if (mode.startsWith("different-store")) {
            open(dir.resolve("source")).useStore { store ->
                assertNotEquals(replacementIdentity, store.transactionReceiptStoreId)
                val key = interruptedAtomicKey(1)
                val row = store.execute(InterruptedAtomicRecord.get(key)).values.single()
                assertEquals("origin-only", row.values { group })
                assertEquals(1, store.execute(InterruptedAtomicRecord.getChanges(key)).changes.single().changes.size)
            }
        }
        println("PASS $mode persistent rows, revisions and allocations verified after reopen")
    }

    private suspend fun verifyCommitted(store: RocksDBDataStore) {
        val first = store.execute(InterruptedAtomicRecord.get(interruptedAtomicKey(1))).values.single()
        val second = store.execute(InterruptedAtomicRecord.get(interruptedAtomicKey(2))).values.single()
        assertEquals(mapOf(1u to "first", 2u to "second"), first.values { allocated })
        assertEquals("after-b", second.values { secret })
        for (row in listOf(first, second)) {
            val versions = store.execute(InterruptedAtomicRecord.getChanges(row.key, maxVersions = 10u))
                .changes.single().changes.map { it.version }
            assertTrue(row.firstVersion < row.lastVersion)
            assertEquals(listOf(row.firstVersion, row.lastVersion), versions)
        }
    }

    private fun publish(file: File, text: String) {
        val temp = file.resolveSibling("${file.name}.pending")
        temp.writeText(text)
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE)
    }
}
