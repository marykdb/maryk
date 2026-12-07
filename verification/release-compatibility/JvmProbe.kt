package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanUpdates
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.FoundationDBMigrationLeaseConfiguration
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.shared.IsDataStore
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
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

fun main(args: Array<String>) = runBlocking {
    withTimeout(120_000) {
        when (args[0]) {
            "server" -> server(File(args[1]))
            "client" -> client(args[1], File(args[2]))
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
        val versionOnly = phase == "unique-set-check"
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
        "unique-set-seed" -> {
            val model = UniqueSetRecord
            val key = model.key(ByteArray(16) { 4 })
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
