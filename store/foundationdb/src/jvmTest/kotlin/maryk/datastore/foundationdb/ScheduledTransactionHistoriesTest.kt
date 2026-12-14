package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertAllTransactionHistories
import maryk.datastore.test.assertTransactionHistories
import maryk.test.models.Person
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class ScheduledTransactionHistoriesTest {
    @Test
    fun generatedHistoriesAcrossConnections() = runTest(timeout = 3.minutes) {
        val selection = System.getenv("MARYK_TRANSACTION_HISTORY_SEEDS") ?: return@runTest
        val seedCount = if (selection == "all") null else selection.toInt().also { require(it in 1..100) }
        val directory = listOf("maryk", "transaction-histories-${Random.nextLong()}")
        suspend fun open() = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = directory,
            dataModelsById = mapOf(1u to Person, 2u to SimpleMarykModel),
        )
        val first = open()
        try {
            val second = open()
            try {
                if (seedCount == null) assertAllTransactionHistories(first, second)
                else assertTransactionHistories(first, second, seedCount)
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }
}
