package maryk.datastore.remote

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Decimal
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ScanBatchStore
import maryk.sql.MarykSql
import maryk.sql.SqlOptions
import maryk.sql.SqlValue
import maryk.sql.conformance.SqlConformanceItem
import maryk.sql.conformance.SqlConformanceStructured
import maryk.sql.conformance.assertSqlConformance
import maryk.sql.conformance.sqlConformanceModels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SqlConformanceTest {
    @Test
    fun uniqueTextProbesPreserveOrderAndLogicalBudgetAcrossBatches() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = sqlConformanceModels)
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        try {
            val model = SqlConformanceStructured
            val rows = (1..80).map { i -> model.create { id with i.toULong(); code with "code$i" } }
            store.execute(model.add(*rows.toTypedArray())).statuses.forEach { assertIs<AddSuccess<*>>(it) }
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:${server.awaitBoundPort()}"))
            try {
                val batchSizes = mutableListOf<Int>()
                val counting = object : IsDataStore by remote, ScanBatchStore {
                    override suspend fun <DM : IsRootDataModel> executeScans(
                        requests: List<ScanRequest<DM>>
                    ): List<ValuesResponse<DM>> {
                        batchSizes += requests.size
                        return remote.executeScans(requests)
                    }
                }
                val sql = MarykSql.create(counting)
                val terms = (1..90).joinToString(",") { "'code$it'" }
                val run = sql.prepare(
                    "SELECT code FROM SqlConformanceStructured WHERE code IN ($terms, 'code5', NULL) ORDER BY __key DESC"
                ).execute()
                val codes = mutableListOf<SqlValue>()
                run.rows.collect { codes += it[0] }
                assertEquals<List<SqlValue>>((80 downTo 1).map { SqlValue.Text("code$it") }, codes)
                assertEquals(91, run.awaitCompletion().storeRequests)
                assertEquals(listOf(64, 26), batchSizes.toList())
            } finally { remote.close() }
        } finally {
            server.stop(0, 1_000)
            store.close()
        }
    }

    @Test
    fun largeSqlScanResumesShortHttpPagesInKeyOrder() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = sqlConformanceModels)
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        try {
            val payload = "x".repeat(100_000)
            for (batch in (1..183).chunked(16)) {
                val records = batch.map { index ->
                    SqlConformanceItem.create {
                        id with index.toULong()
                        amount with Decimal.fromUnscaled(index.toLong(), 2u)
                        note with if (index <= 180) payload else "tail"
                    }
                }
                store.execute(SqlConformanceItem.add(*records.toTypedArray())).statuses.forEach { assertIs<AddSuccess<*>>(it) }
            }
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:${server.awaitBoundPort()}"))
            try {
                val sql = MarykSql.create(remote, options = SqlOptions(allowTableScan = true))
                val run = sql.prepare("SELECT id, note FROM SqlConformanceItem ORDER BY __key DESC").execute()
                var expected = 183
                run.rows.collect { row ->
                    assertEquals(SqlValue.UInt64(expected.toULong()), row[0])
                    assertEquals(SqlValue.Text(if (expected <= 180) payload else "tail"), row[1])
                    expected--
                }
                assertEquals(0, expected)
                assertTrue(run.awaitCompletion().storeRequests > 1)
                // A fixed-width decimal must not force a new HTTP request for every row.
                val narrow = sql.prepare("SELECT amount FROM SqlConformanceItem").execute()
                narrow.rows.collect { assertIs<SqlValue.Exact>(it[0]) }
                assertEquals(1, narrow.awaitCompletion().storeRequests)
            } finally { remote.close() }
        } finally {
            server.stop(0, 1_000)
            store.close()
        }
    }

    @Test
    fun sqlReadContractOverHttp() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = sqlConformanceModels, keepAllVersions = true)
        val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
        val port = server.awaitBoundPort()
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try { assertSqlConformance(remote) } finally { remote.close() }
        } finally {
            server.stop(0, 1_000)
            store.close()
        }
    }
}
