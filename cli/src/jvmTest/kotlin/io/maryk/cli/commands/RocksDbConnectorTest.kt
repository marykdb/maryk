package io.maryk.cli.commands

import io.maryk.cli.BasicCliEnvironment
import io.maryk.cli.CliState
import kotlinx.coroutines.runBlocking
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.RocksDBWriteDurability
import maryk.test.models.SimpleMarykModel
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RocksDbConnectorTest {
    @Test
    fun explicitSyncAppliesToThisConnectionAndCannotBeLostOnServerReuse() = runBlocking {
        val directory = createTempDirectory("maryk-cli-wal-").toFile()
        val state = CliState()
        val context = CommandContext(CommandRegistry(state, BasicCliEnvironment), state, BasicCliEnvironment)
        val arguments = listOf("rocksdb", "--dir", directory.path)
        val notices = mutableListOf<String>()
        state.commandNoticeRenderer = { notices.addAll(it) }
        var started = 0
        val serve = ServeCommand(serverStarter = { _, _, _, _, _ -> started++ })
        try {
            RocksDBDataStore.open(
                relativePath = directory.path,
                dataModelsById = mapOf(1u to SimpleMarykModel),
                keepAllVersions = true,
            ).close()
            val connect = ConnectCommand()
            assertFalse(connect.execute(context, arguments + "--sync-wal").isError)
            val synced = assertIs<RocksDBDataStore>(state.currentConnection?.dataStore)
            assertTrue(synced.keepAllVersions)
            assertEquals(RocksDBWriteDurability.SyncWal, synced.writeDurability)
            assertFalse(serve.execute(context, arguments + "--sync-wal").isError)
            assertEquals(1, started)
            assertTrue(notices.any { it.contains("sync on commit") })
            state.clearConnection()?.close()

            assertFalse(connect.execute(context, arguments).isError)
            val ordinary = assertIs<RocksDBDataStore>(state.currentConnection?.dataStore)
            assertEquals(RocksDBWriteDurability.AsyncWal, ordinary.writeDurability)
            val failure = serve.execute(context, arguments + "--sync-wal")
            assertTrue(failure.isError)
            assertTrue(failure.lines.any { it.contains("Disconnect") })
            assertEquals(1, started)
            state.clearConnection()?.close()

            notices.clear()
            assertFalse(serve.execute(context, arguments + "--sync-wal").isError)
            assertEquals(2, started)
            assertTrue(notices.any { it.contains("sync on commit") })
        } finally {
            state.clearConnection()?.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun refusesUninitializedPathsWithoutCreatingAStore() {
        val directory = createTempDirectory("maryk-cli-connect-").toFile()
        try {
            val missing = directory.resolve("missing")
            val empty = directory.resolve("empty").also { check(it.mkdir()) }
            for (path in listOf(missing, empty)) {
                val result = DefaultRocksDbConnector.connect(path.path)
                try {
                    assertIs<ConnectCommand.RocksDbConnectionOutcome.Error>(result)
                } finally {
                    if (result is ConnectCommand.RocksDbConnectionOutcome.Success) {
                        result.connection.close()
                    }
                }
            }
            assertFalse(missing.exists())
            assertEquals(emptyList(), empty.list().orEmpty().toList())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun opensWithTheExistingHistoryAndUpdateIndexSettings() = runBlocking {
        for ((history, index) in listOf(false to false, false to true, true to false, true to true)) {
            val directory = createTempDirectory("maryk-cli-connect-").toFile()
            try {
                val store = RocksDBDataStore.open(
                    relativePath = directory.path,
                    dataModelsById = mapOf(1u to SimpleMarykModel),
                    keepAllVersions = history,
                    keepUpdateHistoryIndex = index,
                )
                try {
                    val record = SimpleMarykModel.create { value with "haha-test" }
                    assertIs<AddSuccess<*>>(store.execute(SimpleMarykModel.add(record)).statuses.single())
                } finally {
                    store.close()
                }

                val connected = assertIs<ConnectCommand.RocksDbConnectionOutcome.Success>(DefaultRocksDbConnector.connect(directory.path))
                try {
                    assertEquals(history, connected.connection.dataStore.keepAllVersions)
                    assertEquals(index, connected.connection.dataStore.keepUpdateHistoryIndex)
                } finally {
                    connected.connection.close()
                }

                if (index) {
                    RocksDBDataStore.open(
                        relativePath = directory.path,
                        dataModelsById = mapOf(1u to SimpleMarykModel),
                        keepAllVersions = history,
                        keepUpdateHistoryIndex = false,
                    ).close()

                    val reopened = assertIs<ConnectCommand.RocksDbConnectionOutcome.Success>(DefaultRocksDbConnector.connect(directory.path))
                    try {
                        assertEquals(history, reopened.connection.dataStore.keepAllVersions)
                        assertFalse(reopened.connection.dataStore.keepUpdateHistoryIndex)
                    } finally {
                        reopened.connection.close()
                    }
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
