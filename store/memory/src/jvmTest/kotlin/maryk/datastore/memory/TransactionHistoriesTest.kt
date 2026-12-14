package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.assertAllTransactionHistories
import maryk.test.models.Person
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test

class TransactionHistoriesTest {
    @Test
    fun allThreeActorStartAndCommitOrders() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to Person, 2u to SimpleMarykModel))
        try {
            assertAllTransactionHistories(store, store)
        } finally {
            store.close()
        }
    }
}
