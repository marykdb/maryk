package maryk.datastore.foundationdb

import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.migration.MigrationException
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.flexBytes
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.datastore.foundationdb.processors.helpers.FIELD_CHUNK_BYTES
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.fieldChunks
import maryk.datastore.foundationdb.processors.helpers.unwrapFdb
import maryk.datastore.shared.backup
import maryk.datastore.shared.encodedRequestSize
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.encryption.AesGcmHmacSha256EncryptionProvider
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.decodeStorageFormat
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup
import maryk.foundationdb.Range
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private object ChunkRecord : RootDataModel<ChunkRecord>(minimumKeyScanByteRange = 0u) {
    val title by string(1u)
    val data by flexBytes(2u, required = false)
    val fields by map(3u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition(), required = false)
}

class FieldChunksTest {
    private suspend fun open(
        name: String, history: Boolean = true, limit: Long = 16_777_216L,
        width: Int = FIELD_CHUNK_BYTES,
    ) =
        FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "field-chunks", name),
            dataModelsById = mapOf(1u to ChunkRecord),
            keepAllVersions = history,
            keepUpdateHistoryIndex = history,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = limit).apply {
                fieldChunkBytes = width
            },
        )

    private fun FoundationDBDataStore.parts(key: ByteArray) = tc.run {
        it.getRange(Range.startsWith(getTableDirs(1u).fieldChunks(key))).asList().awaitResult()
    }

    @Test
    fun layoutChangesOnlyWithTheFirstCommittedLargeField() = runBoundedIntegrationTest {
        val name = Uuid.random().toString()
        val model = ChunkRecord
        val large = model.add(model.create { title with "large"; data with Bytes(ByteArray(120_000)) })
        val store = open(name)
        try {
            assertIs<AddSuccess<*>>(store.execute(model.add(model.create { title with "inline" })).statuses.single())
            assertEquals(FoundationDBStorageLayout.Inline, store.storageLayout())
            store.afterOrdinaryMutationPrepared.value = { throw StorageException("Abort before commit") }
            val aborted = assertIs<ServerFail<*>>(store.execute(large).statuses.single())
            assertEquals("Abort before commit", aborted.cause?.message)
            store.afterOrdinaryMutationPrepared.value = null
            assertEquals(FoundationDBStorageLayout.Inline, store.storageLayout())
            assertEquals("inline", store.execute(model.scan(allowTableScan = true)).values.single().values { title })
            assertIs<AddSuccess<*>>(store.execute(large).statuses.single())
            assertEquals(FoundationDBStorageLayout.ChunkedFields, store.storageLayout())
            val marker = store.tc.run { it.get(store.storageFormatPrefix + StorageFormatMetadataKey).awaitResult() }
            assertFailsWith<MigrationException> { decodeStorageFormat(marker, null) }
            assertFailsWith<MigrationException> { decodeFoundationDBStorageFormat(marker, byteArrayOf(1)) }
            assertFailsWith<MigrationException> { decodeFoundationDBStorageFormat("4".encodeToByteArray(), null) }
        } finally { store.close() }
        val reopened = open(name)
        try {
            assertEquals(FoundationDBStorageLayout.ChunkedFields, reopened.storageLayout())
        } finally { reopened.close() }
    }

    @Test
    fun unfinishedUpgradeCannotBeOverwrittenByAnActiveWriter() = runBoundedIntegrationTest {
        val store = open(Uuid.random().toString())
        val checkpoint = store.storageFormatPrefix + StorageFormatUpgradeStateKey
        try {
            val request = ChunkRecord.add(ChunkRecord.create {
                title with "blocked"
                data with Bytes(ByteArray(120_000))
            })
            store.tc.run { it.set(checkpoint, byteArrayOf(1)) }
            val failed = assertIs<ServerFail<*>>(store.execute(request).statuses.single())
            val cause = assertIs<StorageException>(failed.cause)
            // Coroutine stack-trace recovery may wrap a copy of the exception on the JVM.
            assertTrue(generateSequence<Throwable>(cause) { it.cause }.take(8).any { it is MigrationException })
            store.tc.run { it.clear(checkpoint) }
            assertEquals(FoundationDBStorageLayout.Inline, store.storageLayout())
            assertIs<AddSuccess<*>>(store.execute(request).statuses.single())
            assertEquals(FoundationDBStorageLayout.ChunkedFields, store.storageLayout())
        } finally { store.close() }
    }

    @Test
    fun mixedWidthsStayReadableAcrossReopenAndHistory() = runBoundedIntegrationTest {
        val name = Uuid.random().toString()
        val first = Bytes(Random(5).nextBytes(250_000))
        val next = Bytes(Random(6).nextBytes(250_000))
        var store = open(name, width = 65_536)
        try {
            val added = assertIs<AddSuccess<ChunkRecord>>(store.execute(ChunkRecord.add(ChunkRecord.create {
                title with "mixed"
                data with first
            })).statuses.single())
            store.close()
            store = open(name)
            assertEquals(98_304, store.executionConfiguration.fieldChunkBytes)
            assertIs<ChangeSuccess<*>>(store.execute(ChunkRecord.change(added.key.change(
                Change(ChunkRecord.data.ref() with next)
            ))).statuses.single())
            store.close()
            store = open(name, width = 10_000)
            assertEquals(4 + 3, store.parts(added.key.bytes).size)
            assertEquals(next, store.execute(ChunkRecord.get(added.key)).values.single().values { data })
            assertEquals(first, store.execute(ChunkRecord.get(added.key, toVersion = added.version)).values.single().values { data })
        } finally { store.close() }
    }

    @Test
    fun largeFieldTrafficIsLinearAndProjectionsSkipIt() = runBoundedIntegrationTest {
        val store = open(Uuid.random().toString())
        val metrics = store.workMetrics
        try {
            val model = ChunkRecord
            store.execute(model.add(model.create { title with "disabled" }))
            assertEquals(FoundationDBWorkSnapshot(), metrics.snapshot())
            metrics.enabled = true
            for (size in listOf(120_000, 250_000, 786_432, 1_100_000)) {
                val value = Bytes(Random(size).nextBytes(size))
                val added = assertIs<AddSuccess<ChunkRecord>>(store.execute(model.add(model.create {
                    title with "projection"
                    data with value
                })).statuses.single())
                val parts = store.parts(added.key.bytes)
                val traffic = FoundationDBChunkTraffic(
                    fields = 1, rows = size.toLong() / FIELD_CHUNK_BYTES + 1,
                    payloadBytes = size + 1L, keyBytes = parts.sumOf { it.key.size.toLong() },
                )
                val write = metrics.reset()
                assertEquals(traffic, write.chunkWrites)
                assertEquals(traffic.rows, parts.size.toLong())
                assertEquals(1L, write.measuredAttempts)
                assertEquals(0L, write.failedMeasurements)
                assertEquals(FoundationDBTransactionKind.Request, write.lastAttempt?.kind)
                assertNull(write.lastAttempt?.journalBytes)
                assertTrue(write.maxEstimatedNativeBytes in size.toLong()..size + 32_768L)
                assertEquals(if (size > 1_000_000) 1L else 0L, write.attemptsAboveOneMB)
                for (cutoff in listOf(null, added.version)) {
                    val projected = store.execute(model.get(added.key, select = model.graph { listOf(title) }, toVersion = cutoff))
                    assertEquals("projection", projected.values.single().values { title })
                    assertEquals(FoundationDBChunkTraffic(), metrics.snapshot().chunkReads)
                    assertEquals(value, store.execute(model.get(added.key, toVersion = cutoff)).values.single().values { data })
                    assertEquals(traffic, metrics.reset().chunkReads)
                }
            }
        } finally { store.close() }
    }

    @Test
    fun explicitJournalAndNativeWorkAreDistinctAndReplayDoesNotWrite() = runBoundedIntegrationTest {
        val store = open(Uuid.random().toString())
        try {
            val request = AtomicRequest("journal", ChunkRecord.add(ChunkRecord.create {
                title with "journal"
                data with Bytes(ByteArray(120_000))
            }))
            store.workMetrics.enabled = true
            val journalBytes = store.encodedRequestSize(request).transactionBytes
            assertEquals(AtomicStatus.Committed, store.executeAtomic(request).status)
            val snapshot = store.workMetrics.reset()
            assertEquals(1L, snapshot.measuredAttempts)
            assertEquals(FoundationDBTransactionKind.Atomic, snapshot.lastAttempt?.kind)
            assertEquals(journalBytes, snapshot.lastAttempt?.journalBytes)
            assertTrue(snapshot.maxEstimatedNativeBytes > 120_000)
            assertEquals(AtomicStatus.Committed, store.executeAtomic(request).status)
            assertEquals(FoundationDBWorkSnapshot(), store.workMetrics.snapshot())
        } finally { store.close() }
    }

    @Test
    fun physicalBoundariesAndCurrentOnlyReplacement() = runBoundedIntegrationTest {
        val store = open(Uuid.random().toString(), history = false)
        val model = ChunkRecord
        try {
            val added = assertIs<AddSuccess<ChunkRecord>>(store.execute(model.add(model.create {
                title with "small"
            })).statuses.single())
            val key = added.key
            fun format() = store.tc.run { it.get(store.storageFormatPrefix + StorageFormatMetadataKey).awaitResult() }?.decodeToString()
            assertEquals("2", format())
            for (size in listOf(0, 65_535, 65_536, 65_537, 75_000, 99_990, 99_991, 99_992,
                120_000, 2 * FIELD_CHUNK_BYTES - 2, 2 * FIELD_CHUNK_BYTES - 1, 2 * FIELD_CHUNK_BYTES,
                786_432, 250_000, 500_000, 7)) {
                val value = Bytes(Random(size).nextBytes(size))
                assertIs<ChangeSuccess<ChunkRecord>>(store.execute(model.change(key.change(
                    Change(model.data.ref() with value),
                ))).statuses.single())
                assertEquals(value, store.execute(model.get(key)).values.single().values { data })
                val chunks = store.parts(key.bytes)
                assertEquals(if (size <= 99_991) 0 else size / FIELD_CHUNK_BYTES + 1, chunks.size, "size=$size")
                assertTrue(chunks.all { it.value.size <= FIELD_CHUNK_BYTES })
                if (size == 99_991) assertEquals("2", format())
                if (size == 99_992) assertEquals("3", format())
            }
        } finally { store.close() }
    }

    @Test
    fun encryptionOverheadCanCrossThePhysicalBoundary() = runBoundedIntegrationTest {
        val provider = AesGcmHmacSha256EncryptionProvider(
            ByteArray(32) { it.toByte() }, ByteArray(32) { (it + 32).toByte() },
        )
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "encrypted-chunks", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SensitiveUniqueRecord), fieldEncryptionProvider = provider,
        )
        try {
            val secret = "s".repeat(99_990)
            val added = assertIs<AddSuccess<SensitiveUniqueRecord>>(store.execute(SensitiveUniqueRecord.add(
                SensitiveUniqueRecord(Bytes(ByteArray(16) { 5 }), secret),
            )).statuses.single())
            val parts = store.parts(added.key.bytes)
            assertEquals(2, parts.size)
            assertTrue(parts.none { part -> part.value.all { it == 's'.code.toByte() } })
            for (version in listOf(null, added.version)) {
                val row = store.execute(SensitiveUniqueRecord.get(added.key, toVersion = version)).values.single()
                assertEquals(secret, row.values { this.secret })
            }
            assertIs<DeleteSuccess<SensitiveUniqueRecord>>(
                store.execute(SensitiveUniqueRecord.delete(added.key, hardDelete = true)).statuses.single()
            )
            assertTrue(store.parts(added.key.bytes).isEmpty())
            assertIs<AddSuccess<SensitiveUniqueRecord>>(store.execute(SensitiveUniqueRecord.add(
                SensitiveUniqueRecord(Bytes(ByteArray(16) { 6 }), secret),
            )).statuses.single())
            Unit
        } finally { store.close() }
    }

    @Test
    fun retainedValuesSurviveHistoryChangesReopenAndRestore() = runBoundedIntegrationTest {
        val name = Uuid.random().toString()
        val model = ChunkRecord
        val first = "💊".repeat(30_000)
        val second = "ü".repeat(70_000)
        val bytes = Bytes(Random(21).nextBytes(125_000))
        var store = open(name)
        try {
            val added = assertIs<AddSuccess<ChunkRecord>>(store.execute(model.add(model.create {
                title with first
                data with bytes
                fields with mapOf("a" to second, "b" to first)
            })).statuses.single())
            val key = added.key
            // Four independently encoded values, shared by current and historical cells.
            val expected = listOf(120_000, 125_000, 140_000, 120_000).sumOf { it / FIELD_CHUNK_BYTES + 1 }
            assertEquals(expected, store.parts(key.bytes).size)
            assertIs<ChangeSuccess<ChunkRecord>>(store.execute(model.change(key.change(Change(
                model.title.ref() with second, model.data.ref() with null, model.fields.ref() with mapOf("new" to "small"),
            )))).statuses.single())
            store.close()
            store = open(name)
            val then = store.execute(model.get(key, toVersion = added.version)).values.single()
            assertEquals(first, then.values { title })
            assertEquals(bytes, then.values { data })
            assertEquals(second, then.values { fields }?.get("a"))
            val now = store.execute(model.scan(where = Equals(model.title.ref() with second), allowTableScan = true)).values.single()
            assertNull(now.values { data })
            assertEquals(mapOf("new" to "small"), now.values { fields })
            assertEquals(2, store.execute(model.getChanges(key, maxVersions = 10u)).changes.single().changes.size)
            val backup = AtomicRestoreBackup()
            store.backup(backup, snapshotVersion = now.lastVersion + 1uL)
            val target = open(Uuid.random().toString())
            try {
                assertEquals(1uL, target.restore(backup, requireEmpty = false).records)
                assertEquals(second, target.execute(model.get(key)).values.single().values { title })
                assertEquals(bytes, target.execute(model.get(key, toVersion = added.version)).values.single().values { data })
            } finally { target.close() }
            assertIs<DeleteSuccess<ChunkRecord>>(store.execute(model.delete(key)).statuses.single())
            assertTrue(store.parts(key.bytes).isNotEmpty())
            assertIs<DeleteSuccess<ChunkRecord>>(store.execute(model.delete(key, hardDelete = true)).statuses.single())
            assertTrue(store.parts(key.bytes).isEmpty())
        } finally { store.close() }
    }

    @Test
    fun projectionSkipsDamagedPartsAndWholeReadsFailClosed() = runBoundedIntegrationTest {
        val name = Uuid.random().toString()
        val model = ChunkRecord
        var store = open(name)
        try {
            val added = assertIs<AddSuccess<ChunkRecord>>(store.execute(model.add(model.create {
                title with "anchor"
                data with Bytes(ByteArray(120_000) { -1 })
            })).statuses.single())
            val key = added.key
            store.close()
            store = open(name, limit = 8_192)
            store.workMetrics.enabled = true
            assertFailsWith<FoundationDBReadLimitExceededException> { store.execute(model.get(key)) }
            assertEquals(0L, store.workMetrics.snapshot().chunkReads.rows)
            store.close()
            store = open(name)
            val part = store.parts(key.bytes).first()
            for (replacement in listOf(ByteArray(part.value.size), ByteArray(9), null)) {
                store.tc.run { if (replacement == null) it.clear(part.key) else it.set(part.key, replacement) }
                for (cutoff in listOf(null, added.version)) {
                    val projected = store.execute(model.get(key, select = model.graph { listOf(title) }, toVersion = cutoff))
                    assertEquals("anchor", projected.values.single().values { title })
                    val failure = assertFailsWith<Exception> { store.execute(model.get(key, toVersion = cutoff)) }
                    assertIs<StorageException>(failure.unwrapFdb())
                }
            }
        } finally { store.close() }
    }
}
