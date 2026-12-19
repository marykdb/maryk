package io.maryk.app.state

import io.maryk.app.config.StoreConnector
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.data.resolveTimeTravel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZoneContext
import maryk.core.clock.HLC
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.pairs.with
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.remote.RemoteStoreServerConfig
import maryk.datastore.remote.awaitBoundPort
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.shared.IsDataStore
import maryk.sql.SqlValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object HistoricalItem : RootDataModel<HistoricalItem>(keyDefinition = { HistoricalItem.id.ref() }) {
    val id by number(1u, UInt32, final = true)
    val label by string(2u)
}

class HistoricalBrowserConsistencyTest {
    @Test
    fun localAndRemoteUseTheSameCutoffForGridAndSql() = runBlocking {
        val directory = Files.createTempDirectory("maryk-browser-history-")
        try {
            val local = directory.resolve("local")
            openSeededStore(local).close()
            checkBrowser(StoreDefinition("local", "Local history", StoreKind.ROCKS_DB, local.toString()), hasSnapshot = true)

            val backend = openSeededStore(directory.resolve("remote"))
            try {
                val tokenFile = Files.writeString(directory.resolve("token"), "historical-browser-test")
                for (hasSnapshot in listOf(true, false)) {
                    // This proxy still accepts explicit historical reads, like FoundationDB without a watermark.
                    val store = if (hasSnapshot) backend else object : IsDataStore by backend {}
                    val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false,
                        config = RemoteStoreServerConfig(bearerToken = "historical-browser-test"))
                    try {
                        val address = "http://127.0.0.1:${server.awaitBoundPort()}"
                        checkBrowser(StoreDefinition("remote", "Remote history", StoreKind.REMOTE, address,
                            bearerTokenFile = tokenFile.toString()), hasSnapshot)
                    } finally { server.stop() }
                }
            } finally { backend.close() }
        } finally { directory.toFile().deleteRecursively() }
    }

    private suspend fun CoroutineScope.checkBrowser(definition: StoreDefinition, hasSnapshot: Boolean) {
        val browser = BrowserState(StoreConnector(), this)
        try {
            browser.connect(definition)
            waitFor { browser.scanResults.size == 1 }
            assertEquals(hasSnapshot, browser.sqlConsole.supportsSnapshot)
            repeat(2) {
                browser.updateTimeTravelEnabled(true)
                waitFor { !browser.isWorking && browser.timeTravelVersion != null && browser.scanResults.size == 1 }
                assertSameValues(browser, "current")
                if (it == 0) browser.updateTimeTravelEnabled(false)
            }

            browser.updateTimeTravelDate(CUTOFF_DATE)
            browser.updateTimeTravelTime(CUTOFF_TIME)
            waitFor { !browser.isWorking && browser.scanResults.singleOrNull()?.summary?.contains("historical") == true }
            assertSameValues(browser, "historical")
            browser.sqlConsole.writeMode = true
            browser.sqlConsole.updateEditor("UPDATE HistoricalItem SET label = 'bad' WHERE id = 1")
            browser.runSql(0)
            assertFalse(browser.sqlConsole.running)
            assertTrue(browser.sqlConsole.error.orEmpty().contains("Turn off writes"))

            browser.updateTimeTravelDate("2090-01-01")
            waitFor { !browser.isWorking }
            assertNull(browser.timeTravelVersion)
            assertNotNull(browser.timeTravelInputError)
            assertTrue(browser.scanResults.isEmpty())
            browser.runSql(0)
            assertFalse(browser.sqlConsole.running)
        } finally { browser.disconnect() }
    }

    private suspend fun assertSameValues(browser: BrowserState, expected: String) {
        val version = assertNotNull(browser.timeTravelVersion)
        assertNull(browser.timeTravelInputError)
        assertEquals(version.toString(), browser.scanConfig.toVersion)
        assertTrue(browser.scanResults.single().summary.contains(expected))
        browser.sqlConsole.updateEditor("SELECT label FROM HistoricalItem WHERE id = 1")
        browser.runSql(0)
        waitFor { !browser.sqlConsole.running }
        assertNull(browser.sqlConsole.error)
        assertEquals(SqlValue.Text(expected), browser.sqlConsole.rows.single()[0])
        assertEquals(version, browser.sqlConsole.summary?.snapshotVersion)
    }

    private suspend fun openSeededStore(path: Path): RocksDBDataStore {
        val browserCutoff = resolveTimeTravel(CUTOFF_DATE, CUTOFF_TIME, TimeZoneContext.System.currentTimeZone()).choices.single().version
        val millis = HLC(browserCutoff).toPhysicalUnixTime()
        val before = HLC(millis - 1_000uL, 0u).timestamp
        val after = HLC(millis + 1_000uL, 0u).timestamp
        val record = HistoricalItem.create { id with 1u; label with "historical" }
        val key = HistoricalItem.key(record)
        val store = RocksDBDataStore.open(relativePath = path.toString(), dataModelsById = mapOf(1u to HistoricalItem))
        try {
            store.processUpdate(UpdateResponse(HistoricalItem, AdditionUpdate(key, before, before, 0, false, record)))
            store.processUpdate(UpdateResponse(HistoricalItem, ChangeUpdate(key, after, 0, listOf(Change(HistoricalItem.label.ref() with "current")))))
            return store
        } catch (failure: Exception) {
            store.close()
            throw failure
        }
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(10_000) {
        while (!condition()) delay(10)
    }

    private companion object {
        const val CUTOFF_DATE = "2020-07-14"
        const val CUTOFF_TIME = "12:00:00"
    }
}
