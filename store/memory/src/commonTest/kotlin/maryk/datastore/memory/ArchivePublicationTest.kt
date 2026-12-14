package maryk.datastore.memory

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.DataStoreRestoreResult
import maryk.datastore.shared.backupHistoryArchive
import maryk.datastore.shared.restoreAndPublish
import maryk.datastore.shared.restoreHistoryArchive
import maryk.datastore.test.StateAllocationRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ArchivePublicationTest {
    private fun store() = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to StateAllocationRecord))

    @Test
    fun historyChecksCompletionBeforeReplayAndPreservesDeletedAllocation() = runTest {
        val source = store()
        val target = store()
        try {
            val model = StateAllocationRecord
            val reference = model.ref { entries }
            val key = assertIs<AddSuccess<StateAllocationRecord>>(source.execute(
                model.add(model.create { entries with emptyMap() })
            ).statuses.single()).key
            source.execute(model.change(key.change(
                IncMapChange(reference.change(addValues = listOf("removed"))),
                Change(reference with emptyMap<UInt, String>()),
            )))
            val frames = mutableListOf<ByteArray>()
            var published = false
            source.backupHistoryArchive({ frames.add(it) }, { published = true })
            assertTrue(published)
            val bytes = frames.fold(byteArrayOf()) { a, b -> a + b }
            suspend fun restore(input: ByteArray): DataStoreRestoreResult {
                var offset = 0
                return target.restoreHistoryArchive {
                    if (offset == input.size) byteArrayOf() else byteArrayOf(input[offset++])
                }
            }
            for (bad in listOf(
                bytes.copyOf(bytes.size - frames.last().size),
                bytes.copyOf(bytes.size - 1),
                bytes + 0.toByte(),
                bytes.copyOf().also { it[it.lastIndex - frames.last().size] = it[it.lastIndex - frames.last().size].inc() },
            )) {
                assertFailsWith<RequestException> { restore(bad) }
                assertTrue(target.execute(model.get(key)).values.isEmpty())
            }
            assertEquals(1uL, restore(bytes).records)
            target.execute(model.change(key.change(IncMapChange(reference.change(addValues = listOf("next"))))))
            assertEquals(mapOf(2u to "next"), target.execute(model.get(key)).values.single().values { entries })
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun historySchemaMismatchFailsBeforeTheFirstRecordFrame() = runTest {
        val source = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to SignedArchiveRecord))
        val target = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(7u to UnsignedArchiveRecord))
        try {
            source.execute(SignedArchiveRecord.add(SignedArchiveRecord.create { value with -4 }))
            val frames = mutableListOf<ByteArray>()
            source.backupHistoryArchive({ frames.add(it) }, {})
            val bytes = frames.fold(byteArrayOf()) { a, b -> a + b }
            var offset = 0
            assertFailsWith<RequestException> {
                target.restoreHistoryArchive { size ->
                    bytes.copyOfRange(offset, offset + size).also { offset += size }
                }
            }
            assertEquals(frames.take(3).sumOf { it.size }, offset)
            assertTrue(target.execute(UnsignedArchiveRecord.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun cancellationDuringValidationDiscardsThePrivateTarget() = runTest {
        val events = mutableListOf<String>()
        val job = launch {
            restoreAndPublish(
                createIsolated = { store() },
                restore = { DataStoreRestoreResult(1, 0uL) },
                validate = { _, _ -> currentCoroutineContext().cancel() },
                discard = { it.close(); events.add("discard") },
                publish = { it.close(); events.add("publish") },
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("discard"), events)
    }

    @Test
    fun discardOnlyBeforePublicationStarts() = runTest {
        for (failAt in listOf("restore", "validate", "publish", "never")) {
            val events = mutableListOf<String>()
            fun phase(name: String) {
                events.add(name)
                if (name == failAt) error(name)
            }
            val target = store()
            try {
                val result = runCatching {
                    restoreAndPublish(
                        createIsolated = { target },
                        restore = { phase("restore"); DataStoreRestoreResult(1, 1uL) },
                        validate = { _, restored -> assertEquals(1uL, restored.records); phase("validate") },
                        discard = { phase("discard") },
                        publish = { phase("publish") },
                    )
                }
                assertEquals(failAt == "never", result.isSuccess)
                assertEquals(when (failAt) {
                    "restore" -> listOf("restore", "discard")
                    "validate" -> listOf("restore", "validate", "discard")
                    else -> listOf("restore", "validate", "publish")
                }, events)
            } finally {
                target.close()
            }
        }
    }
}
