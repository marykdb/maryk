package maryk.datastore.foundationdb

import kotlin.test.Test
import kotlin.uuid.Uuid
import maryk.datastore.test.assertReferencedOwnerBatchDeletions
import maryk.datastore.test.liveReferenceModels

class ReferencedViewRemovalTest {
    @Test
    fun referencedOwnerBatchDeletionsKeepTheirReasonsAndRevisions() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "referenced-owner-delete", Uuid.random().toString()),
            dataModelsById = liveReferenceModels,
            keepAllVersions = false,
        )
        try {
            assertReferencedOwnerBatchDeletions(store, hardDelete = true)
            assertReferencedOwnerBatchDeletions(store, hardDelete = false)
        } finally {
            store.close()
        }
    }
}
