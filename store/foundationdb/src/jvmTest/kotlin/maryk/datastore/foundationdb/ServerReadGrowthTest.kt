package maryk.datastore.foundationdb

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import maryk.core.query.requests.add
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.test.ReadGrowthRecord
import maryk.datastore.test.allocationModels
import maryk.datastore.test.residentKiB

class ServerReadGrowthTest {
    @Test fun boundedServerReads() = runBlocking {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "server-growth", Uuid.random().toString()),
            dataModelsById = allocationModels, keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val model = ReadGrowthRecord
            val payload = "x".repeat(8192)
            val groups = List(8) { batch ->
                val rows = Array(16) { i ->
                    model.create { name with payload; position with (batch * 16 + i).toString() }
                }
                store.execute(model.add(*rows)).statuses.map { assertIs<AddSuccess<ReadGrowthRecord>>(it).key }
            }
            val pid = File(requireNotNull(System.getenv("MARYK_TEST_FDB_PID_FILE"))).readText().trim().toLong()
            val request = model.scan(allowTableScan = true, limit = 128u)
            val samples = List(5) {
                repeat(16) {
                    val rows = store.execute(request).values
                    assertEquals(128, rows.size)
                    assertTrue(rows.all { it.values { name } == payload })
                }
                residentKiB(pid, "fdbserver")
            }
            println("FoundationDB server RSS (KiB) after each 16 MiB read round: $samples")
            // Ignore cache warm-up and allow small background fluctuations. A full
            // copy retained for each read would add 48 MiB over the last three rounds.
            assertTrue(samples.last() - samples[1] < 32 * 1024, "Server RSS grew across identical reads: $samples KiB")
            val batches = mutableListOf<Int>()
            store.onHistoryBatch = { batches += it }
            val first = model.scanUpdateHistory(limit = 1u)
            val page = store.execute(first)
            assertEquals(1, page.updates.size)
            assertEquals(1, store.execute(first.copy(cursor = requireNotNull(page.nextCursor))).updates.size)
            assertEquals(listOf(2, 2), batches)
            batches.clear()
            val oldKey = groups.first().first()
            val point = store.execute(model.getUpdateHistory(oldKey, limit = 1u))
            assertEquals(1, point.updates.size)
            assertEquals(2, batches.first())
            assertTrue(batches.size > 1)
            batches.clear()
            val newest = store.execute(model.scanUpdates(limit = 1u))
            val order = assertIs<OrderedKeysUpdate<ReadGrowthRecord>>(newest.updates.first())
            assertEquals(listOf(groups.last().maxOrNull()), order.keys)
            assertEquals(2, batches.first())
        } finally {
            store.onHistoryBatch = null
            store.close()
        }
    }

}
