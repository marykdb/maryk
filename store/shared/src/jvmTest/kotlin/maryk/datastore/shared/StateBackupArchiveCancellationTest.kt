package maryk.datastore.shared

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.updates.ProcessUpdateActorTest.TestDataStore
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StateBackupArchiveCancellationTest {
    @Test
    fun cancellationDuringSnapshotValidationSkipsWriterCompletion() = runBlocking {
        var completed = false
        val writer = object : DataStoreStateBackupWriter {
            override suspend fun begin(manifest: DataStoreStateBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreStateBackupChunk) = error("The source is empty")
            override suspend fun complete() { completed = true }
        }
        val capture = launch {
            val request = StateBackupRequest(SimpleMarykModel, writer, DataStoreStateBackupOptions(), currentCoroutineContext().job)
            TestDataStore.captureStateBackup(
                request,
                scan = { ValuesResponse(it.dataModel, emptyList()) },
                readAllocations = { _, _ -> error("The source is empty") },
                validateSnapshot = { currentCoroutineContext().cancel() },
            )
        }
        capture.join()

        assertTrue(capture.isCancelled)
        assertFalse(completed)
    }

    @Test
    fun cancellationDuringTheLastPrivateWritePreservesThePublishedArchive() = runBlocking {
        var writingCompletion = false
        var published = false
        val writer = StateBackupArchiveWriter(
            emptyMap(),
            writeBytes = { if (writingCompletion) currentCoroutineContext().cancel() },
            publish = { published = true },
        )
        writer.begin(DataStoreStateBackupManifest(emptyList(), emptyMap()))
        writingCompletion = true
        val capture = launch { writer.complete() }
        capture.join()

        assertTrue(capture.isCancelled)
        assertFailsWith<IllegalStateException> { writer.complete() }
        assertFalse(published)
    }
}
