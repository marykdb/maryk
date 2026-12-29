package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.clock.HLC
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationException
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.Float64
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBMigrationLeaseConfiguration
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.StateBackupArchiveWriter
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.backupState
import maryk.datastore.shared.beginTransaction
import maryk.datastore.shared.openStateBackupArchive
import maryk.datastore.shared.restoreState
import maryk.releasecompat.Original
import maryk.releasecompat.PhasedMigration
import maryk.releasecompat.PhasedUpgrade
import maryk.releasecompat.ReleaseRecord
import maryk.releasecompat.Revisions
import maryk.releasecompat.Upgraded
import maryk.releasecompat.allocateAfterUpgrade
import maryk.releasecompat.firstKey
import maryk.releasecompat.secondKey
import maryk.releasecompat.seed
import maryk.releasecompat.verify
import maryk.releasecompat.verifyCurrentState
import java.io.BufferedOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

fun main(args: Array<String>) = runBlocking {
    withTimeout(120_000) {
        when (args[0]) {
            "server" -> server(File(args[1]))
            "client" -> client(args[1], File(args[2]))
            "receipt-server" -> receiptServer(File(args[1]), args[2].toInt())
            "receipt-roundtrip" -> receiptRoundTrip(File(args[1]), args[2].toInt())
            "receipt-client" -> receiptClient(args[1], File(args[2]))
            "archive-write" -> writePortableArchive(File(args[1]))
            "archive-restore" -> restorePortableArchive(File(args[1]), reopen = false)
            "archive-reopen" -> restorePortableArchive(File(args[1]), reopen = true)
            else -> storage(args[0], args[1], File(args[2]))
        }
    }
}

private suspend fun server(control: File) {
    val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to Original), keepAllVersions = true)
    try {
        File(control, "revisions").writeText(seed(store).encode())
        val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(store) }.start(wait = false)
        try {
            File(control, "ready").writeText(engine.engine.resolvedConnectors().single().port.toString())
            awaitCancellation()
        } finally {
            engine.stop(500, 500)
        }
    } finally {
        store.close()
    }
}

private suspend fun client(port: String, control: File) {
    val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
    try {
        val model = Original
        val revisions = Revisions.decode(File(control, "revisions").readText())
        val scan = model.scanUpdates(order = model.rank.ref().ascending())
        val initial = remote.execute(scan).updates
        assertScanOpening(initial, revisions)
        val requestedOrder = listOf(secondKey, firstKey, secondKey)
        val byKey = remote.execute(model.getUpdates(*requestedOrder.toTypedArray(), maxVersions = 10u)).updates
        assertEquals(requestedOrder, assertIs<OrderedKeysUpdate<Original>>(byKey.first()).keys)
        val pointEvents = byKey.drop(1)
        val changes = pointEvents.filterIsInstance<ChangeUpdate<Original>>()
        assertEquals(listOf(revisions.allocated, revisions.updated), changes.map { it.version })
        assertTrue(changes.all { it.key == firstKey && it.index == 1 })
        val additions = pointEvents.filterIsInstance<AdditionUpdate<Original>>()
        assertEquals(1, additions.count { it.key == firstKey && it.firstVersion == revisions.added })
        for (requestedKey in requestedOrder.distinct()) {
            var image = emptyList<ValuesWithMetaData<Original>>()
            val perKey = pointEvents.mapNotNull { event ->
                when {
                    event is AdditionUpdate<Original> && event.key == requestedKey -> event.copy(insertionIndex = 0)
                    event is ChangeUpdate<Original> && event.key == requestedKey -> event.copy(index = 0)
                    else -> null
                }
            }.distinct()
            for (normalized in perKey) image = processUpdateResponse(normalized, image)

            val row = image.single()
            assertEquals(requestedKey, row.key)
            assertEquals(if (requestedKey == firstKey) "d" else "b", row.values { rank })
            assertEquals(if (requestedKey == firstKey) mapOf(1u to "retained") else emptyMap(), row.values { entries })
            assertEquals(if (requestedKey == firstKey) revisions.updated else revisions.added, row.lastVersion)
        }
        println("Mixed-version point replay validated for ${pointEvents.size} events")
        verify(remote, model, revisions, newIndex = false)
        coroutineScope {
            val events = Channel<IsUpdateResponse<Original>>(Channel.UNLIMITED)
            val collect = launch {
                remote.executeFlow(scan).collect { events.send(it) }
            }
            try {
                assertScanOpening(List(initial.size) { events.receive() }, revisions)
                val added = assertIs<AddSuccess<Original>>(remote.execute(model.add(
                    model.create { rank with "0"; label with "live"; entries with emptyMap() },
                )).statuses.single())
                val live = assertIs<AdditionUpdate<Original>>(events.receive())
                assertEquals(added.key, live.key)
                assertEquals(added.version, live.version)
                assertEquals(0, live.insertionIndex)
                assertEquals("live", live.values { label })
            } finally {
                collect.cancel()
            }
        }
    } finally {
        remote.close()
    }
}

/** An earlier reader must report an unknown outcome for a compact receipt.
 * The final candidate replay verifies that neither add was applied twice. */
private suspend fun receiptRoundTrip(control: File, step: Int) {
    val store = RocksDBDataStore.open(
        relativePath = control.resolve("database").also { it.mkdirs() }.absolutePath,
        dataModelsById = mapOf(1u to Original),
        keepAllVersions = true,
    )
    try {
        for ((i, key) in listOf(firstKey, secondKey).take(step).withIndex()) {
            val row = Original.create {
                rank with "$i"
                label with "receipt $i"
                entries with emptyMap()
            }
            val request = TransactionRequest(
                "roundtrip-$i", listOf(Original.add(key to row)), commit = true, initialStateChecks = true,
            )
            val result = store.executeTransaction(request)
            if (step == 3 && i == 1) {
                // The released reader still understands its own full receipt above.
                assertEquals(TransactionStatus.OutcomeUnknown, result.status)
                assertTrue(result.message.orEmpty().contains("Unsupported transaction receipt format 4"))
                continue
            }
            assertEquals(TransactionStatus.Committed, result.status, result.message)
            val added = assertIs<AddSuccess<*>>(assertIs<AddResponse<*>>(result.responses.single()).statuses.single())
            assertEquals(key, added.key)
            val version = assertNotNull(result.version)
            val committed = control.resolve("version-$i")
            if (i + 1 == step) {
                check(committed.createNewFile())
                committed.writeText(version.toString())
            }
            assertEquals(committed.readText(), version.toString())
            val stored = store.execute(Original.get(key)).values.single()
            assertEquals(added.version, stored.firstVersion)
            assertEquals(stored.firstVersion, stored.lastVersion)
            assertEquals(row, stored.values)
        }
    } finally {
        store.close()
    }
}

private suspend fun receiptServer(control: File, port: Int) {
    val store = RocksDBDataStore.open(
        relativePath = File(control, "receipt-store").absolutePath,
        dataModelsById = mapOf(1u to Original),
        keepAllVersions = true,
    )
    try {
        if (port == 0) {
            val result = store.execute(Original.add(firstKey to Original.create {
                rank with "a"
                label with "receipt"
                entries with emptyMap()
            }))
            assertIs<AddSuccess<Original>>(result.statuses.single())
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            remoteStoreModule(store)
        }.start(wait = false)
        try {
            val ready = if (port == 0) "ready" else "upgraded"
            File(control, ready).writeText(server.engine.resolvedConnectors().single().port.toString())
            awaitCancellation()
        } finally {
            server.stop(500, 500)
        }
    } finally {
        store.close()
    }
}

private suspend fun receiptClient(port: String, control: File) {
    val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
    try {
        var original: TransactionResponse? = null
        val unreliable = object : IsDataStore by remote, TransactionalDataStore by remote {
            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                val response = remote.executeTransaction(request)
                if (request.commit && original == null) {
                    assertEquals(TransactionStatus.Committed, response.status)
                    original = response
                    error("Lost acknowledgement after commit")
                }
                return response
            }
        }
        val before = remote.execute(Original.get(firstKey)).values.single()
        val tx = unreliable.beginTransaction()
        tx.execute(Original.change(firstKey.change(IncMapChange(Original.entries.ref().change(addValues = listOf("once"))))))
        assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
        val receipt = assertNotNull(original, "Released server must commit before it is stopped")
        File(control, "commit-confirmed").writeText("committed")
        while (!File(control, "upgraded").isFile) delay(25)
        assertEquals(receipt, tx.resolveCommit())
        assertEquals(receipt, tx.resolveCommit())
        val result = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(receipt.responses.single()).statuses.single())
        val rows = remote.execute(Original.scan(allowTableScan = true)).values
        assertEquals(firstKey, rows.single().key)
        assertEquals(mapOf(1u to "once"), rows.single().values { entries })
        assertEquals(result.version, rows.single().lastVersion)
        val changes = remote.execute(Original.getChanges(firstKey, maxVersions = 10u)).changes.single().changes
        assertEquals(listOf(before.firstVersion, result.version), changes.map { it.version })
    } finally {
        remote.close()
    }
}

internal suspend fun writePortableArchive(
    control: File,
    createWriter: (Map<UInt, IsRootDataModel>, BufferedOutputStream) -> StateBackupArchiveWriter = { models, output ->
        StateBackupArchiveWriter(models, writeBytes = { output.write(it) }, publish = { output.flush() })
    },
) {
    val models = mapOf(1u to Original)
    val source = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
    try {
        val revisions = seed(source)
        File(control, "state.archive").outputStream().buffered().use { output ->
            source.backupState(createWriter(models, output), DataStoreStateBackupOptions(batchSize = 1u))
        }
        File(control, "revisions").writeText(revisions.encode())
    } finally {
        source.close()
    }
}

private suspend fun restorePortableArchive(control: File, reopen: Boolean) {
    val models = mapOf(9u to Original)
    val target = RocksDBDataStore.open(
        relativePath = File(control, "archive-store").absolutePath,
        dataModelsById = models,
        keepAllVersions = false,
    )
    try {
        if (!reopen) {
            File(control, "state.archive").inputStream().buffered().use { input ->
                assertEquals(3uL, target.restoreState(openStateBackupArchive(models) { input.readNBytes(it) }).records)
            }
        }
        val revisions = Revisions.decode(File(control, "revisions").readText())
        verifyCurrentState(target, Original, revisions)
        if (reopen) {
            val allocated = allocateAfterUpgrade(target, Original)
            assertTrue(allocated > revisions.deleted, "First destination write must follow the restored revisions")
            verifyCurrentState(target, Original, revisions, allocated)
        }
    } finally {
        target.close()
    }
}

private fun assertScanOpening(updates: List<IsUpdateResponse<Original>>, revisions: Revisions) {
    val ordered = assertIs<OrderedKeysUpdate<Original>>(updates.first())
    assertEquals(listOf(secondKey, firstKey), ordered.keys)
    assertEquals(2, ordered.sortingKeys?.size)
    val additions = updates.filterIsInstance<AdditionUpdate<Original>>()
    assertTrue(additions.any {
        it.key == secondKey && it.insertionIndex == 0 && it.values { rank } == "b"
    }, "Missing second record in opening: $updates")
    val changes = updates.filterIsInstance<ChangeUpdate<Original>>()
    assertTrue(changes.any {
        it.key == firstKey && it.version == revisions.updated && it.index == 1
    }, "Missing first record's latest revision in opening: $updates")
}

private object UniqueSetDetails : DataModel<UniqueSetDetails>() {
    val members by set(1u, valueDefinition = NumberDefinition(type = Float64, unique = true))
}

private object UniqueSetRecord : RootDataModel<UniqueSetRecord>() {
    val details by embed(1u, dataModel = { UniqueSetDetails })
}

private object FutureClockRecord : RootDataModel<FutureClockRecord>() {
    val label by string(1u)
}

private suspend fun storage(engine: String, phase: String, work: File) {
    val phased = phase.takeIf { it.startsWith("phased-") }?.let {
        PhasedMigration(it) { barrier ->
            File(work, "$engine-$phase-ready").writeText(barrier)
            awaitCancellation()
        }
    }
    val leaseMs = System.getProperty("maryk.releaseProbe.migrationLeaseMs", "30000").toLong()
    val uniqueSetCase = phase.startsWith("unique-set-")
    suspend fun open(model: IsRootDataModel, pending: (suspend () -> Unit)? = null): IsDataStore {
        val models = if (engine == "foundationdb" && phase == "seed")
            mapOf(1u to model, 2u to FutureClockRecord) else mapOf(1u to model)
        val versionOnly = phase == "unique-set-check" || phase == "unique-set-reopen"
        return when (engine) {
            "rocksdb" -> RocksDBDataStore.open(
                relativePath = File(work, if (uniqueSetCase) "unique-set-store" else "rocks-store").absolutePath,
                dataModelsById = models,
                migrationConfiguration = phased?.configuration() ?: MigrationConfiguration(),
                onlyCheckModelVersion = versionOnly,
                versionUpdateHandler = pending?.let { action -> { _, _, _ -> action() } },
            )
            "foundationdb" -> FoundationDBDataStore.open(
                fdbClusterFilePath = File(work, "fdb.cluster").absolutePath,
                directoryPath = listOf(work.name, if (uniqueSetCase) "release-unique-set" else "release-compatibility"),
                migrationLeaseConfiguration = FoundationDBMigrationLeaseConfiguration(
                    migrationLeaseTimeoutMs = leaseMs, migrationLeaseHeartbeatMs = leaseMs / 4,
                ),
                dataModelsById = models,
                migrationConfiguration = phased?.configuration() ?: MigrationConfiguration(),
                onlyCheckModelVersion = versionOnly,
                versionUpdateHandler = pending?.let { action -> { _, _, _ -> action() } },
            )
            else -> error("Unknown engine: $engine")
        }
    }

    val manifest = File(work, "$engine-revisions")
    val allocation = File(work, "$engine-allocation")
    val clock = File(work, "$engine-legacy-clock")
    suspend fun verifySource() {
        val store = open(Original)
        try {
            verify(store, Original, Revisions.decode(manifest.readText()), newIndex = false)
        } finally {
            store.close()
        }
    }

    suspend fun <DM : ReleaseRecord<DM>> verifyUpgrade(model: DM, resume: Boolean) {
        val store = if (resume) open(model) else open(model) { error("Reopening repeated schema publication") }
        try {
            val revisions = Revisions.decode(manifest.readText())
            val next = if (resume) {
                verify(store, model, revisions, newIndex = true)
                allocateAfterUpgrade(store, model).also { next ->
                    if (engine == "foundationdb") {
                        val historic = clock.readText().trim().toULong()
                        assertTrue(next > historic, "First post-upgrade write $next did not exceed legacy clock $historic")
                    }
                    allocation.writeText(next.toString())
                }
            } else allocation.readText().toULong()
            verify(store, model, revisions, newIndex = true, nextAllocation = next)
        } finally {
            store.close()
        }
    }

    if (phased != null) {
        when (phased.action) {
            "resume" -> verifyUpgrade(PhasedUpgrade, resume = true)
            "reopen" -> verifyUpgrade(PhasedUpgrade, resume = false)
            else -> {
                open(PhasedUpgrade).close()
                error("Opening returned before the $phase barrier")
            }
        }
        return
    }

    when (phase) {
        "unique-set-seed", "unique-set-reopen" -> {
            val model = UniqueSetRecord
            val key = model.key(ByteArray(16) { 4 })
            if (phase == "unique-set-seed") {
                val payload = Double.fromBits(0x7ff8000000000001L)
                val store = open(model)
                try {
                    val values = model.create {
                        details with UniqueSetDetails.create { members with setOf(payload, 1.0) }
                    }
                    assertIs<AddSuccess<UniqueSetRecord>>(store.execute(model.add(key to values)).statuses.single())
                } finally {
                    store.close()
                }
            }
            val reopened = open(model)
            try {
                val members = reopened.execute(model.get(key)).values.single().values { details }!! { members }!!
                assertEquals(2, members.size)
                assertTrue(members.any(Double::isNaN))
                assertTrue(1.0 in members)
            } finally {
                reopened.close()
            }
        }
        "unique-set-check" -> {
            val failure = assertFailsWith<MigrationException> { open(UniqueSetRecord).close() }
            assertTrue(
                failure.message.orEmpty().contains("Unique set member storage identity changed"),
                failure.message,
            )
        }
        "seed" -> {
            val store = open(Original)
            try {
                manifest.writeText(seed(store).encode())
                if (engine == "foundationdb") {
                    val future = HLC(HLC().toPhysicalUnixTime() + 120_000uL, 3u).timestamp
                    val key = FutureClockRecord.key(ByteArray(16) { 0x55 })
                    store.processUpdate(UpdateResponse(FutureClockRecord, AdditionUpdate(
                        key, future, future, 0, false, FutureClockRecord.create { label with "legacy-clock" },
                    )))
                    assertEquals(future, store.execute(FutureClockRecord.get(key)).values.single().lastVersion)
                    clock.writeText(future.toString())
                }
            } finally {
                store.close()
            }
            verifySource()
        }
        "prepare-phased" -> verifySource()
        "interrupt" -> error("Opening unexpectedly returned: ${open(Upgraded) {
            File(work, "$engine-interrupt-ready").writeText("before schema publication")
            awaitCancellation()
        }}")
        "resume" -> verifyUpgrade(Upgraded, resume = true)
        "reopen" -> verifyUpgrade(Upgraded, resume = false)
        else -> error("Unknown phase: $phase")
    }
}
