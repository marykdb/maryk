package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.incrementingMap
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.TransactionStatus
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
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

fun main(args: Array<String>) = runBlocking {
    withTimeout(90_000) {
        val dir = File(args[1])
        when (args[0]) {
            "history-seed" -> seedHistory(dir)
            "history-transfer" -> transferHistory(dir, args[2], args.getOrNull(3) != "quiet-source")
            "remote-server" -> serve(dir, args[2], args[3].toIntOrNull())
            "remote-client" -> watchAndRetry(dir, args[2].toInt(), args[3] == "strict")
            "remote-verify" -> verifyDurableRetry(dir)
            "legacy-receipt-client" -> legacyReceipt(args[2].toInt(), args[3])
            else -> error("Unknown combined recovery phase ${args[0]}")
        }
    }
}

private object HistoryRow : RootDataModel<HistoryRow>(
    name = "CombinedHistoryRow", indexes = { listOf(HistoryRow.rank.ref()) },
) {
    val rank by string(1u)
    val label by string(2u)
}

private object ReceiptRow : RootDataModel<ReceiptRow>(
    name = "CombinedReceiptRow", indexes = { listOf(ReceiptRow.rank.ref()) },
) {
    val rank by string(1u)
    val entries by incrementingMap(2u, keyNumberDescriptor = UInt32, valueDefinition = StringDefinition())
}

private fun keyBytes(id: Int) = ByteArray(16).apply {
    this[6] = 0x40
    this[8] = 0x80.toByte()
    this[15] = id.toByte()
}

private data class FixtureEdit(val id: Int, val rank: String, val label: String, val deleted: Boolean = false)
private val historySchedule = listOf(
    FixtureEdit(1, "b", "first-v1"),
    FixtureEdit(2, "a", "second-v1"),
    FixtureEdit(3, "c", "tombstone"),
    FixtureEdit(4, "e", "fourth"),
    FixtureEdit(2, "z", "second-v2"),
    FixtureEdit(3, "c", "tombstone", deleted = true),
    FixtureEdit(5, "0", "exact-cutoff"),
)
private data class Revision(val edit: FixtureEdit, val version: ULong)

private suspend fun openHistory(dir: File) = RocksDBDataStore.open(
    relativePath = File(dir, "source").absolutePath,
    dataModelsById = mapOf(1u to HistoryRow), keepAllVersions = true,
)

private suspend fun seedHistory(dir: File) {
    val store = openHistory(dir)
    try {
        val revisions = historySchedule.mapIndexed { index, edit ->
            val key = HistoryRow.key(keyBytes(edit.id))
            when (index) {
                4 -> assertIs<ChangeSuccess<*>>(store.execute(HistoryRow.change(key.change(Change(
                    HistoryRow.rank.ref() with edit.rank, HistoryRow.label.ref() with edit.label,
                )))).statuses.single()).version
                5 -> assertIs<DeleteSuccess<*>>(store.execute(HistoryRow.delete(key, hardDelete = false))
                    .statuses.single()).version
                else -> addHistory(store, edit)
            }
        }
        assertTrue(revisions.zipWithNext().all { (first, second) -> first < second })
        File(dir, "ledger").writeText(revisions.joinToString("\n"))
        println("history seed revisions=$revisions")
    } finally {
        store.close()
    }
}

private suspend fun addHistory(store: IsDataStore, edit: FixtureEdit): ULong = assertIs<AddSuccess<*>>(
    store.execute(HistoryRow.add(HistoryRow.key(keyBytes(edit.id)) to HistoryRow.create {
        rank with edit.rank
        label with edit.label
    })).statuses.single()
).version

private suspend fun transferHistory(dir: File, boundary: String, writeDuringExport: Boolean) {
    val ledger = historySchedule.zip(File(dir, "ledger").readLines().map(String::toULong), ::Revision)
    val cutoff = ledger.last().version + if (boundary == "exact") 0uL else 1uL
    val versionsDuringExport = mutableListOf<ULong>()
    val chunks = mutableListOf<DataStoreBackupChunk>()
    var published = false
    val source = openHistory(dir)
    val archivedManifest = try {
        source.backup(object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) {
                assertEquals(cutoff, manifest.snapshotVersion)
            }

            override suspend fun write(chunk: DataStoreBackupChunk) {
                assertFalse(published)
                chunks += chunk
                if (writeDuringExport && chunks.size == 1) {
                    // Complete these writes while the backup is parked at its first output chunk.
                    val second = HistoryRow.key(keyBytes(2))
                    val fourth = HistoryRow.key(keyBytes(4))
                    versionsDuringExport += assertIs<ChangeSuccess<*>>(source.execute(HistoryRow.change(second.change(
                        Change(HistoryRow.rank.ref() with "0", HistoryRow.label.ref() with "outside-cutoff"),
                    ))).statuses.single()).version
                    versionsDuringExport += assertIs<DeleteSuccess<*>>(source.execute(HistoryRow.delete(fourth, hardDelete = false))
                        .statuses.single()).version
                    versionsDuringExport += addHistory(source, FixtureEdit(6, "aa", "inserted-during-export"))
                }
            }

            override suspend fun complete() { published = true }
        }, snapshotVersion = cutoff, batchSize = 1u)
    } catch (failure: Exception) {
        println("history capture rejected boundary=$boundary published=$published " +
            "chunks=${chunks.size} writes=$versionsDuringExport detail=${failure.message}")
        throw failure
    } finally {
        source.close()
    }
    assertTrue(published)
    assertEquals(if (writeDuringExport) 3 else 0, versionsDuringExport.size)
    assertTrue(versionsDuringExport.all { it > cutoff })
    val included = ledger.filter { it.version < cutoff }
    val expectedCount = included.map { it.edit.id }.distinct().size
    assertEquals(expectedCount, chunks.size)
    suspend fun restoreAndVerify(input: List<DataStoreBackupChunk>) {
        val target = InMemoryDataStore.open(dataModelsById = mapOf(9u to HistoryRow), keepAllVersions = true)
        try {
            val result = target.restore(object : DataStoreBackupReader {
                override val manifest = archivedManifest
                override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
                    input.forEach { consumer(it) }
                }
            })
            assertEquals(expectedCount.toULong(), result.records, "archived record count")
            for (at in included.map { it.version } + listOf(cutoff, null)) {
                val expected = included.filter { at == null || it.version <= at }.groupBy { it.edit.id }
                val allKeys = (1..6).map { HistoryRow.key(keyBytes(it)) }
                val rows = target.execute(HistoryRow.get(*allKeys.toTypedArray(), toVersion = at, filterSoftDeleted = false))
                    .values.associateBy { it.key }
                assertEquals(expected.keys.map { allKeys[it - 1] }.toSet(), rows.keys, "records at ${at ?: "live"}")
                for ((id, history) in expected) {
                    val last = history.last()
                    val row = rows.getValue(allKeys[id - 1])
                    assertEquals(history.first().version, row.firstVersion)
                    assertEquals(last.version, row.lastVersion)
                    assertEquals(last.edit.deleted, row.isDeleted)
                    assertEquals(last.edit.rank, row.values { rank })
                    assertEquals(last.edit.label, row.values { label })
                }
                val indexed = target.execute(HistoryRow.scan(order = HistoryRow.rank.ref().ascending(), toVersion = at))
                assertIs<FetchByIndexScan>(indexed.dataFetchType)
                val orderedKeys = expected.values.map { it.last().edit }.filterNot { it.deleted }
                    .sortedBy { it.rank }.map { allKeys[it.id - 1] }
                assertEquals(orderedKeys, indexed.values.map { it.key }, "lexical index order at ${at ?: "live"}")
            }
            for ((id, versions) in included.groupBy { it.edit.id }) {
                val key = HistoryRow.key(keyBytes(id))
                val changes = target.execute(HistoryRow.getChanges(key, maxVersions = 10u, filterSoftDeleted = false))
                    .changes.single().changes
                assertEquals(versions.map { it.version }, changes.map { it.version }, "retained revision sequence for row $id")
            }
        } finally {
            target.close()
        }
    }
    restoreAndVerify(chunks)
    // History readers provide their own completeness check. Here the independent
    // ledger catches the missing final chunk even when the reader returns normally.
    val omitted = assertFailsWith<AssertionError> { restoreAndVerify(chunks.dropLast(1)) }
    assertTrue(omitted.message.orEmpty().contains("archived record count"))
    println("PASS history format=${archivedManifest.formatVersion} exclusive-cutoff=$cutoff " +
        "post-cutoff=$versionsDuringExport archived=${included.map { it.version }} chunks=${chunks.size} omitted-chunk=detected-by-ledger")
}

private val head = ReceiptRow.key(keyBytes(1))
private val tail = ReceiptRow.key(keyBytes(2))
private val receiptModels = mapOf(1u to ReceiptRow)

private suspend fun openReceiptStore(dir: File) = RocksDBDataStore.open(
    relativePath = File(dir, "receipt-store").absolutePath,
    dataModelsById = receiptModels, keepAllVersions = true,
)

private suspend fun serve(dir: File, phase: String, port: Int?) {
    val store = openReceiptStore(dir)
    try {
        if (phase == "first") {
            val versions = listOf(head to "a", tail to "b").map { (key, order) ->
                assertIs<AddSuccess<*>>(store.execute(ReceiptRow.add(key to ReceiptRow.create {
                    rank with order
                    entries with emptyMap()
                })).statuses.single()).version
            }
            File(dir, "seed-versions").writeText(versions.joinToString("\n"))
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = port ?: 0) {
            remoteStoreModule(store, config = RemoteStoreServerConfig(flowHeartbeatMillis = null))
        }.start(wait = false)
        try {
            val ready = File(dir, "$phase-ready")
            val pending = File(dir, "$phase-port")
            pending.writeText(server.engine.resolvedConnectors().single().port.toString())
            assertTrue(pending.renameTo(ready))
            awaitCancellation()
        } finally {
            server.stop(0, 1000)
        }
    } finally {
        store.close()
    }
}

private fun appendReceipt(value: String) = IncMapChange(ReceiptRow.entries.ref().change(addValues = listOf(value)))

private suspend fun IsDataStore.appendReceipt(key: Key<ReceiptRow>, value: String) = assertIs<ChangeSuccess<*>>(
    execute(ReceiptRow.change(key.change(appendReceipt(value)))).statuses.single()
).version

private suspend fun watchAndRetry(dir: File, originPort: Int, requireRebuild: Boolean) = coroutineScope {
    val seeds = File(dir, "seed-versions").readLines().map(String::toULong)
    LoopbackRemoteFaultProxy(originPort).use { proxy ->
        val remote = RemoteDataStore.connect(RemoteStoreConfig(
            baseUrl = proxy.baseUrl,
            flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 3u, initialDelayMillis = 0),
        ))
        try {
            val events = Channel<IsUpdateResponse<ReceiptRow>>(Channel.UNLIMITED)
            val listener = launch {
                remote.executeFlow(ReceiptRow.scanUpdates(order = ReceiptRow.rank.ref().ascending(), maxVersions = 1u))
                    .collect { events.send(it) }
            }
            var cache = emptyList<ValuesWithMetaData<ReceiptRow>>()
            suspend fun next() = withTimeout(12_000) { events.receive() }.also {
                cache = processUpdateResponse(it, cache)
            }
            val reconnect = proxy.holdFlowConnection(2)
            try {
                assertEquals(listOf(head, tail), assertIs<OrderedKeysUpdate<ReceiptRow>>(next()).keys)
                assertReceiptRow(next(), head, 0, "a", emptyMap(), seeds[0])
                assertReceiptRow(next(), tail, 1, "b", emptyMap(), seeds[1])

                var submitted: TransactionRequest? = null
                val recording = object : IsDataStore by remote, TransactionalDataStore by remote {
                    override suspend fun executeTransaction(request: TransactionRequest) =
                        remote.executeTransaction(request.also { if (it.commit && submitted == null) submitted = it })
                }
                val tx = recording.beginTransaction("combined-recovery-fixed-01")
                tx.execute(ReceiptRow.change(head.change(Change(ReceiptRow.rank.ref() with "z"), appendReceipt("once"))))
                val cut = proxy.truncateNextFlowFrame()
                val lost = proxy.observeNextExecute(dropResponse = true)
                assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
                val original = withTimeout(12_000) { lost.await() }
                assertTrue(original.isNotEmpty())
                assertTrue(withTimeout(12_000) { cut.await() } > 1)
                withTimeout(12_000) { reconnect.await() }
                File(dir, "drop-confirmed").writeText("responseBytes=${original.size}; stream cut; reconnect parked")
                withTimeout(15_000) {
                    while (!File(dir, "restart-ready").isFile) delay(20)
                }

                val restarted = File(dir, "restart-ready").readText().isNotBlank()
                val retryPath = if (requireRebuild && restarted) "/v1/transaction-receipt" else RemoteStoreProtocol.executePath
                val retryWire = proxy.observeNextSuccessfulExecute(retryPath)
                val sameSession = tx.resolveCommit()
                assertEquals(TransactionStatus.Committed, sameSession.status, sameSession.message)
                val replied = withTimeout(12_000) { retryWire.await() }
                assertContentEquals(original, replied)
                println("PASS original transaction recovered the same ${replied.size} receipt bytes")

                if (requireRebuild && restarted) {
                    val rawRetry = remote.executeTransaction(assertNotNull(submitted))
                    assertEquals(TransactionStatus.OutcomeUnknown, rawRetry.status)
                    assertTrue(rawRetry.message.orEmpty().contains("HTTP 409 Conflict"))
                    val staleWrite = assertFailsWith<Exception> { remote.appendReceipt(head, "unbound-write") }
                    assertTrue(staleWrite.message.orEmpty().contains("HTTP 409 Conflict"))
                    println("PASS ordinary write and raw transaction still require the original schema binding")
                }

                val retryClient = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = proxy.baseUrl))
                val commit = try {
                    val freshWire = proxy.observeNextExecute(dropResponse = false)
                    val receipt = retryClient.executeTransaction(assertNotNull(submitted))
                    assertEquals(TransactionStatus.Committed, receipt.status, receipt.message)
                    assertContentEquals(original, withTimeout(12_000) { freshWire.await() })
                    assertEquals(receipt, sameSession)
                    assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(receipt.responses.single())
                        .statuses.single()).version
                } finally {
                    retryClient.close()
                }
                println("PASS fresh-client replay of the retained request matched ${original.size} bytes")
                val writer = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = proxy.baseUrl))
                try {
                    val committedRow = writer.execute(ReceiptRow.get(head)).values.single()
                    assertEquals(commit, committedRow.lastVersion)
                    assertTrue(commit > seeds.max())
                    assertEquals(mapOf(1u to "once"), committedRow.values { entries })
                    val queued = writer.appendReceipt(tail, "while-parked")
                    assertTrue(queued > commit)

                    proxy.allowFlowConnection(2)
                    val opening = assertIs<OrderedKeysUpdate<ReceiptRow>>(next())
                    assertEquals(listOf(tail, head), opening.keys)
                    assertEquals(queued, opening.version)
                    val second = next()
                    val rebuild = second is InitialValuesUpdate<ReceiptRow> && second.values.isEmpty()
                    if (rebuild) {
                        assertEquals(opening.version, second.version)
                        assertReceiptRow(next(), tail, 0, "b", mapOf(1u to "while-parked"), seeds[1])
                        assertReceiptRow(next(), head, 1, "z", mapOf(1u to "once"), seeds[0])
                    } else {
                        println("reconnect emitted ${second::class.simpleName} before a cache reset")
                    }

                    val live = writer.appendReceipt(head, "live-fence")
                    val fence = writer.appendReceipt(tail, "last-fence")
                    val throughFence = buildList {
                        if (!rebuild) add(second)
                        do {
                            val frame = next()
                            add(frame)
                            check(size <= 10) { "Too many stream events before the sentinel: ${map { it::class.simpleName }}" }
                        } while (frame !is ChangeUpdate<ReceiptRow> || frame.version != fence)
                    }
                    val observed = throughFence.map { frame ->
                        if (frame is ChangeUpdate<ReceiptRow>) "${frame.version}@${frame.index}"
                        else frame::class.simpleName
                    }
                    val keyOrder = cache.map { if (it.key == head) "head" else "tail" }
                    val orderedExactlyOnce = rebuild && observed == listOf("$live@1", "$fence@0") &&
                        keyOrder == listOf("tail", "head") &&
                        cache[0].values { entries } == mapOf(1u to "while-parked", 2u to "last-fence") &&
                        cache[1].values { entries } == mapOf(1u to "once", 2u to "live-fence")
                    println("remote stream rebuild=$rebuild orderedExactlyOnce=$orderedExactlyOnce " +
                        "committed=$commit parked=$queued live=$live fence=$fence beforeFence=$observed cache=$keyOrder connections=${proxy.flowConnectionCount}")
                    if (requireRebuild) {
                        assertTrue(orderedExactlyOnce, "Expected reset, two rebuilt rows and only the two live events through the fence")
                        assertReceiptAppend(throughFence[0], head, 1, live, "live-fence")
                        assertReceiptAppend(throughFence[1], tail, 0, fence, "last-fence")
                    } else if (!orderedExactlyOnce) {
                        println("WARNING released client did not rebuild the ordered cache correctly. " +
                            "Check the cache separately from the durable receipt and row history.")
                    }
                    assertTrue(proxy.flowConnectionCount in 2..3)
                    val afterOpening = tx.resolveCommit()
                    println("remote same-client retry after stream recovery status=${afterOpening.status}")
                    assertEquals(sameSession.status, afterOpening.status)
                    proxy.verifyForwarding()
                    File(dir, "receipt-ledger").writeText((seeds + listOf(commit, queued, live, fence)).joinToString("\n"))
                    File(dir, "same-client-result").writeText("committed")
                    println("Completed stream and durability fixture connections=${proxy.flowConnectionCount}")
                } finally {
                    writer.close()
                }
            } finally {
                proxy.allowFlowConnection(2)
                listener.cancelAndJoin()
                events.cancel()
            }
        } finally {
            remote.close()
        }
    }
}

private suspend fun legacyReceipt(port: Int, release: String) {
    LoopbackRemoteFaultProxy(port).use { proxy ->
        val remote = RemoteDataStore.connect(RemoteStoreConfig(proxy.baseUrl))
        try {
            val tx = remote.beginTransaction("released-server-lost-reply")
            tx.execute(ReceiptRow.change(head.change(appendReceipt("once"))))
            val drop = proxy.observeNextExecute(dropResponse = true)
            assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
            val original = withTimeout(12_000) { drop.await() }
            assertTrue(original.isNotEmpty())

            val retry = proxy.observeNextExecute(dropResponse = false)
            val resolved = tx.resolveCommit()
            when (release) {
                "0.14.0" -> {
                    assertEquals(TransactionStatus.OutcomeUnknown, resolved.status)
                    assertFalse(retry.isCompleted, "An unbound client must not resubmit a journal")
                }
                "0.15.0" -> {
                    assertEquals(TransactionStatus.Committed, resolved.status)
                    assertContentEquals(original, withTimeout(12_000) { retry.await() })
                }
                else -> error("Unknown receipt contract for Maryk $release")
            }
            assertEquals(mapOf(1u to "once"), remote.execute(ReceiptRow.get(head)).values.single().values { entries })
            assertEquals(2, remote.execute(ReceiptRow.getChanges(head, maxVersions = 10u)).changes.single().changes.size)
            proxy.verifyForwarding()
            println("PASS candidate client on $release resolved the lost reply as ${resolved.status} without a duplicate write")
        } finally {
            remote.close()
        }
    }
}

private fun assertReceiptRow(
    frame: IsUpdateResponse<ReceiptRow>, key: Key<ReceiptRow>, index: Int, rank: String,
    entries: Map<UInt, String>, firstVersion: ULong,
) {
    val row = assertIs<AdditionUpdate<ReceiptRow>>(frame)
    assertEquals(key, row.key)
    assertEquals(index, row.insertionIndex)
    assertEquals(firstVersion, row.firstVersion)
    assertEquals(rank, row.values { this.rank })
    assertEquals(entries, row.values { this.entries })
    assertFalse(row.isDeleted)
}

private fun assertReceiptAppend(
    frame: IsUpdateResponse<ReceiptRow>, key: Key<ReceiptRow>, index: Int, version: ULong, value: String,
) {
    val change = assertIs<ChangeUpdate<ReceiptRow>>(frame)
    assertEquals(key, change.key)
    assertEquals(index, change.index)
    assertEquals(version, change.version)
    val allocation = assertIs<IncMapAddition>(change.changes.single()).additions.single()
    assertEquals("entries", allocation.reference.completeName)
    assertEquals<Any?>(listOf(2u), allocation.addedKeys)
    assertEquals<Any?>(listOf(value), allocation.addedValues)
}

private suspend fun verifyDurableRetry(dir: File) {
    val versions = File(dir, "receipt-ledger").readLines().map(String::toULong)
    assertEquals(6, versions.size)
    assertTrue(versions.zipWithNext().all { (first, second) -> first < second })
    val store = openReceiptStore(dir)
    try {
        val expected = listOf(
            Triple(head, listOf(versions[0], versions[2], versions[4]), mapOf(1u to "once", 2u to "live-fence")),
            Triple(tail, listOf(versions[1], versions[3], versions[5]), mapOf(1u to "while-parked", 2u to "last-fence")),
        )
        for ((key, history, allocations) in expected) {
            val row: ValuesWithMetaData<ReceiptRow> = store.execute(ReceiptRow.get(key)).values.single()
            assertEquals(allocations, row.values { entries })
            assertEquals(history.first(), row.firstVersion)
            assertEquals(history.last(), row.lastVersion)
            val changes = store.execute(ReceiptRow.getChanges(key, maxVersions = 10u)).changes.single().changes
            assertEquals(history, changes.map { it.version })
        }
        val indexed = store.execute(ReceiptRow.scan(order = ReceiptRow.rank.ref().ascending()))
        assertIs<FetchByIndexScan>(indexed.dataFetchType)
        assertEquals(listOf(tail, head), indexed.values.map { it.key })
        println("PASS durable receipt history=$versions allocations=[1,2] per row; order=tail,head")
    } finally {
        store.close()
    }
}
