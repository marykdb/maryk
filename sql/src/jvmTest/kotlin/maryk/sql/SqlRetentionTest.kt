package maryk.sql

import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore

private const val pageSize = 8
private const val rowCount = 256
private const val recentRows = 3 * pageSize

/** Sample during execution, while a blocking operator still owns its state. */
private class TrackingStore(private val store: IsDataStore, private val retainPages: Boolean) : IsDataStore by store {
    private val payloads = mutableListOf<WeakReference<String>>()
    private val retained = mutableListOf<Any>()
    val oldInputSamples = mutableListOf<Int>()

    @Suppress("UNCHECKED_CAST")
    override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
        val response = store.execute(request)
        if (request !is ScanRequest<*>) return response
        // A fast store can return several pages without suspending. Resume once
        // per page so the query's continuation cannot keep an older result live.
        yield()
        val page = response as ValuesResponse<SqlTestModel>
        // Sample before returning the final page. The source store must never own
        // the tracked objects, even when it shares its stored strings with readers.
        if (payloads.size == 64 || payloads.size == rowCount - pageSize) {
            collectGarbage()
            // Active coroutine frames can keep recent pages live across a fetch.
            // Measure earlier input so the bound does not depend on JVM local liveness.
            oldInputSamples += payloads.subList(0, payloads.size - recentRows).count { it.get() != null }
        }
        val fresh = page.copy(values = page.values.map { row ->
            val text = String(requireNotNull(row.values { category }).toCharArray())
            payloads += WeakReference(text)
            row.copy(values = SqlTestModel.create {
                id with row.values { id }
                category with text
            })
        })
        if (retainPages) retained += fresh
        return fresh as RP
    }

    private fun collectGarbage() {
        val sentinel = WeakReference(Any())
        repeat(5) {
            System.gc()
            if (sentinel.get() == null) return
            Thread.sleep(10)
        }
        error("Cannot sample SQL retention because the JVM did not collect the control reference")
    }
}

class SqlRetentionTest {
    // Keep the query on one thread with real timeouts. On Dispatchers.Default a later
    // page can be sampled while an earlier worker still holds a page on its stack.
    @Test fun boundedPipelinesReleaseOldInputWithoutRelyingOnSqlCounters() = runBlocking {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to SqlTestModel))
        try {
            val rows = (1..rowCount).joinToString { "($it, 'g${it % 4}')" }
            MarykSql.create(store).execute("INSERT INTO SqlTestModel (id, category) VALUES $rows")
            suspend fun run(statement: String, retainPages: Boolean = false): List<Int> {
                val tracker = TrackingStore(store, retainPages)
                val sql = MarykSql.create(tracker, options = SqlOptions(allowTableScan = true, pageSize = pageSize))
                val execution = sql.prepare(statement).execute()
                execution.rows.collect { }
                assertEquals(rowCount.toLong(), execution.awaitCompletion().fetchedRows, statement)
                assertEquals(2, tracker.oldInputSamples.size, statement)
                return tracker.oldInputSamples
            }
            fun checkBound(statement: String, samples: List<Int>) {
                // Blocking operators need at most four categories and a three-row prefix.
                assertTrue(samples.all { it <= 4 + 3 }, "$statement retained $samples older input strings")
            }
            val control = "SELECT category FROM SqlTestModel"
            val leaked = run(control, retainPages = true)
            assertEquals(listOf(64 - recentRows, rowCount - pageSize - recentRows), leaked)
            assertFailsWith<AssertionError> { checkBound(control, leaked) }

            for (source in listOf("SqlTestModel", "(SELECT id, category FROM SqlTestModel) d")) {
                for (statement in listOf(
                    "SELECT category FROM $source",
                    "SELECT 'g1' IN (SELECT category FROM $source)",
                    "SELECT 'missing' NOT IN (SELECT category FROM $source)",
                    "SELECT DISTINCT category FROM $source",
                    "SELECT category, COUNT(*) FROM $source GROUP BY category",
                    "SELECT COUNT(DISTINCT category) FROM $source",
                    "SELECT category FROM $source ORDER BY category, id DESC LIMIT 3",
                    "SELECT DISTINCT category FROM $source ORDER BY category LIMIT 3",
                )) checkBound(statement, run(statement))
            }
        } finally {
            store.close()
        }
    }
}
