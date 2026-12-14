package maryk.datastore.rocksdb

import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.models.IsRootDataModel
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.remote.RemoteDataStore
import maryk.datastore.remote.RemoteStoreConfig
import maryk.datastore.remote.RemoteStoreServer
import maryk.datastore.remote.awaitBoundPort
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.NestedSearchDocument
import maryk.datastore.test.assertAggregatesOnlyActiveSimpleType
import maryk.datastore.test.assertChecksUseActiveSimpleType
import maryk.datastore.test.assertNestedNamedSearch
import maryk.datastore.test.runTransactionDataStoreTests
import maryk.sql.conformance.assertSqlConformance
import maryk.sql.conformance.sqlConformanceModels

class RemoteRocksDBConformanceTest {
    @Test
    fun sqlContractOverHttp() = withRemoteStore(sqlConformanceModels, ::assertSqlConformance)

    @Test
    fun transactionContractOverHttp() = withRemoteStore(dataModelsForTests, ::runTransactionDataStoreTests)

    @Test
    fun nestedNamedSearchPreservesMembershipOverHttp() =
        withRemoteStore(mapOf(1u to NestedSearchDocument), ::assertNestedNamedSearch)

    @Test
    fun aggregatesOnlyActiveSimpleTypeOverHttp() =
        withRemoteStore(dataModelsForTests, ::assertAggregatesOnlyActiveSimpleType)

    @Test
    fun checksUseActiveSimpleTypeOverHttp() =
        withRemoteStore(dataModelsForTests, ::assertChecksUseActiveSimpleType)

    private fun withRemoteStore(
        models: Map<UInt, IsRootDataModel>,
        block: suspend (RemoteDataStore) -> Unit,
    ) = runBlocking {
        val folder = createTestDBFolder("remote-conformance")
        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = models,
                keepAllVersions = true,
                keepUpdateHistoryIndex = true,
            )
            try {
                val server = RemoteStoreServer(store).start("127.0.0.1", 0, wait = false)
                try {
                    val port = server.awaitBoundPort()
                    val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
                    try {
                        withTimeout(3.minutes) { block(remote) }
                    } finally {
                        remote.close()
                    }
                } finally {
                    server.stop(0, 1_000)
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(folder)
        }
    }
}
