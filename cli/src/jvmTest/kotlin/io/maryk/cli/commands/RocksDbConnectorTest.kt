package io.maryk.cli.commands

import kotlinx.coroutines.runBlocking
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.test.models.SimpleMarykModel
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class RocksDbConnectorTest {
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
