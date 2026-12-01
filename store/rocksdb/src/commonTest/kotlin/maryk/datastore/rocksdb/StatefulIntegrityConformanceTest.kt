package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.createTestDBFolder
import maryk.deleteFolder
import maryk.datastore.test.StatefulIntegrityRecord
import maryk.datastore.test.assertStatefulIntegrity
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class StatefulIntegrityConformanceTest {
    @Test
    fun generatedSequencesRetainTheirIndependentStateAndHistory() = runTest(timeout = 2.minutes) {
        val folders = mutableMapOf<String, String>()
        try {
            assertStatefulIntegrity(
                open = { label -> RocksDBDataStore.open(
                    relativePath = folders.getOrPut(label) { createTestDBFolder("stateful-$label") },
                    dataModelsById = mapOf(1u to StatefulIntegrityRecord), keepAllVersions = true,
                ) },
                supportsReopen = true,
            )
        } finally {
            folders.values.forEach(::deleteFolder)
        }
    }
}
