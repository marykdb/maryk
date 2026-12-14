package io.maryk.app.config

import kotlinx.coroutines.runBlocking
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.UUIDv7Key
import maryk.core.properties.definitions.multiType
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.model.inspectStoredRocksDbCatalog
import maryk.test.models.SimpleMarykTypeEnum
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreConnectorTest {
    @Test
    fun openingAMissingOrEmptyDirectoryDoesNotCreateADatabase() {
        val folder = Files.createTempDirectory("app-no-store")
        try {
            val missing = folder.resolve("moved.db")
            for (path in listOf(missing, folder)) {
                val target = StoreDefinition("people", "People", StoreKind.ROCKS_DB, path.toString())
                val result = StoreConnector().connect(target)
                if (result is ConnectResult.Success) result.connection.close()
                assertTrue(assertIs<ConnectResult.Error>(result).message.contains("No Maryk models"))
                assertFalse(Files.exists(missing))
                Files.list(folder).use { assertEquals(0L, it.count()) }
            }
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun opensCurrentOnlyRocksDbAndKeepsItsUpdateHistoryIndex() = runBlocking {
        val folder = Files.createTempDirectory("app-current-only-rocksdb")
        val path = folder.toString()
        try {
            RocksDBDataStore.open(
                keepAllVersions = false,
                keepUpdateHistoryIndex = true,
                relativePath = path,
                dataModelsById = mapOf(1u to BrowserCurrentOnlyModel),
            ).also { store ->
                try {
                    store.execute(BrowserCurrentOnlyModel.add(BrowserCurrentOnlyModel.create { label with "current value" }))
                } finally {
                    store.close()
                }
            }
            val stored = inspectStoredRocksDbCatalog(path)
            assertTrue(stored.modelsWithFullHistory.isEmpty())
            assertEquals(setOf(1u), stored.modelsWithUpdateHistoryIndex)
            val result = StoreConnector().connect(StoreDefinition("latest", "Current only", StoreKind.ROCKS_DB, path))
            val connection = assertIs<ConnectResult.Success>(result).connection
            try {
                val dataStore = assertIs<RocksDBDataStore>(connection.dataStore)
                assertFalse(dataStore.keepAllVersions)
                assertTrue(dataStore.keepUpdateHistoryIndex)
                val model = dataStore.dataModelsById.getValue(1u)
                assertEquals("current value", dataStore.execute(model.scan(allowTableScan = true)).values.single().values.original(1u))
            } finally {
                connection.close()
            }
            assertTrue(inspectStoredRocksDbCatalog(path).modelsWithFullHistory.isEmpty())
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test
    fun remoteEndpointsKeepProxyPathsAndDoNotSuggestTheLoopbackAsAnSshHost() {
        val direct = remoteStoreEndpoint("HTTPS://db.example.test:8443/path%20prefix", useSsh = false)
        assertTrue(direct.secure)
        assertEquals("db.example.test", direct.suggestedSshHost)
        assertNull(remoteStoreEndpoint("http://[::1]:8210", useSsh = true).suggestedSshHost)
        assertNull(remoteStoreEndpoint("http://127.0.0.1:8210", useSsh = true).suggestedSshHost)
        assertEquals("2001:db8::1", remoteStoreEndpoint("http://[2001:db8::1]:8210", useSsh = true).host)
    }

    @Test
    fun invalidRemoteSettingsAreReportedBeforeReadingTheTokenOrConnecting() {
        for (invalid in listOf(
            "db.example.test",
            "ftp://db.example.test",
            "http://db.example.test:",
            "http://db.example.test:70000",
            "http://db.example.test?query=1",
            "http://db.example.test#fragment",
            "http://user:example-password@db.example.test",
        )) {
            assertFailsWith<IllegalArgumentException>(invalid) { remoteStoreEndpoint(invalid, useSsh = false) }
        }
        val store = StoreDefinition(
            id = "test",
            name = "Proxy and SSH",
            type = StoreKind.REMOTE,
            directory = "https://db.example.test",
            sshHost = "bastion.example.test",
            bearerTokenFile = "/no/such/token",
        )
        val error = assertIs<ConnectResult.Error>(StoreConnector().connect(store))
        assertTrue(error.message.contains("Use an HTTP destination for the SSH tunnel"))
    }

    @Test
    fun opensRocksDbUsingItsRecoveredMultiTypeKeyModel() = runBlocking {
        val dbFolder = Files.createTempDirectory("app-store-connector-custom-key")
        val dbPath = dbFolder.toString()
        try {
            RocksDBDataStore.open(
                relativePath = dbPath,
                dataModelsById = mapOf(1u to BrowserRecoveredUuidV7Model),
            ).close()

            val result = StoreConnector().connect(
                StoreDefinition(
                    id = "test",
                    name = "Custom key store",
                    type = StoreKind.ROCKS_DB,
                    directory = dbPath,
                )
            )

            assertIs<ConnectResult.Success>(result).connection.close()
        } finally {
            dbFolder.toFile().deleteRecursively()
        }
    }
}

private object BrowserRecoveredUuidV7Model : RootDataModel<BrowserRecoveredUuidV7Model>(
    keyDefinition = { Multiple(BrowserRecoveredUuidV7Model.data.typeRef(), UUIDv7Key) },
) {
    val data by multiType(index = 1u, typeEnum = SimpleMarykTypeEnum)
}

private object BrowserCurrentOnlyModel : RootDataModel<BrowserCurrentOnlyModel>() {
    val label by string(1u)
}
