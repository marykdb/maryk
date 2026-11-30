package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.StorageException
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.models.migration.MigrationException
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.set
import maryk.core.properties.types.numeric.Float64
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.shared.IsDataStore
import maryk.releasecompat.Original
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
        val byKey = remote.execute(model.getUpdates(*requestedOrder.toTypedArray())).updates
        assertEquals(requestedOrder, assertIs<OrderedKeysUpdate<Original>>(byKey.first()).keys)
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

private suspend fun storage(engine: String, phase: String, work: File) {
    val uniqueSetCase = phase.startsWith("unique-set-")
    suspend fun open(model: IsRootDataModel, pending: (suspend () -> Unit)? = null): IsDataStore {
        val models = mapOf(1u to model)
        val versionOnly = phase == "unique-set-check"
        return when (engine) {
            "rocksdb" -> RocksDBDataStore.open(
                relativePath = File(work, if (uniqueSetCase) "unique-set-store" else "rocks-store").absolutePath,
                dataModelsById = models,
                onlyCheckModelVersion = versionOnly,
                versionUpdateHandler = pending?.let { action -> { _, _, _ -> action() } },
            )
            "foundationdb" -> FoundationDBDataStore.open(
                fdbClusterFilePath = File(work, "fdb.cluster").absolutePath,
                directoryPath = listOf(if (uniqueSetCase) "release-unique-set" else "release-compatibility"),
                dataModelsById = models,
                onlyCheckModelVersion = versionOnly,
                versionUpdateHandler = pending?.let { action -> { _, _, _ -> action() } },
            )
            else -> error("Unknown engine: $engine")
        }
    }

    val manifest = File(work, "$engine-revisions")
    val allocation = File(work, "$engine-allocation")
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
        "require-store-clock-layout" -> {
            val failure = assertFailsWith<StorageException> { open(Original).close() }
            assertTrue(failure.message.orEmpty().contains("FoundationDB clock layout is unsupported"), failure.message)
        }
        "seed" -> {
            val store = open(Original)
            try {
                manifest.writeText(seed(store).encode())
            } finally {
                store.close()
            }
            val reopened = open(Original)
            try {
                verify(reopened, Original, Revisions.decode(manifest.readText()), newIndex = false)
            } finally {
                reopened.close()
            }
        }
        "interrupt" -> error("Opening unexpectedly returned: ${open(Upgraded) {
            File(work, "$engine-interrupt-ready").writeText("before schema publication")
            awaitCancellation()
        }}")
        "resume" -> {
            val store = open(Upgraded)
            try {
                val revisions = Revisions.decode(manifest.readText())
                verify(store, Upgraded, revisions, newIndex = true)
                val next = allocateAfterUpgrade(store)
                verify(store, Upgraded, revisions, newIndex = true, nextAllocation = next)
                allocation.writeText(next.toString())
            } finally {
                store.close()
            }
        }
        "reopen" -> {
            val store = open(Upgraded) { error("Reopening repeated schema publication") }
            try {
                verify(store, Upgraded, Revisions.decode(manifest.readText()), newIndex = true, nextAllocation = allocation.readText().toULong())
            } finally {
                store.close()
            }
        }
        else -> error("Unknown phase: $phase")
    }
}
