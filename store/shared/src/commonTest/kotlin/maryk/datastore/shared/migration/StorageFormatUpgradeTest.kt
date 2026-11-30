package maryk.datastore.shared.migration

import kotlinx.coroutines.test.runTest
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.MigrationPhase
import maryk.core.models.migration.MigrationState
import maryk.core.models.migration.MigrationStateStatus
import maryk.core.models.RootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.migration.convertLegacyStorageQualifier
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.types.numeric.Float64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object NanQualifierModel : RootDataModel<NanQualifierModel>() {
    val values by map(1u, keyDefinition = NumberDefinition(type = Float64), valueDefinition = StringDefinition())
}

class StorageFormatUpgradeTest {
    private class Interrupted : RuntimeException()

    @Test
    fun currentStampCannotHideAnUnfinishedCheckpoint() = runTest {
        val store = Store().apply { seed() }
        store.commit(listOf(
            StorageFormatWrite(0, StorageFormatMetadataKey, StorageFormat.CURRENT.toString().encodeToByteArray()),
            StorageFormatWrite(0, StorageFormatUpgradeStateKey, byteArrayOf(1)),
        ))
        val commits = store.commits
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(commits, store.commits)
        assertEquals(0, store.scans)
    }

    @Test
    fun outOfRangeExpandCursorCannotSkipConversion() = runTest {
        val store = Store().apply { seed() }
        val state = MigrationState("storage:1->2:${store.identity}", MigrationPhase.Expand,
            MigrationStateStatus.Running, 1u, "1", "2", ByteArray(12).also { it[3] = 3 })
        store.commit(listOf(StorageFormatWrite(0, StorageFormatUpgradeStateKey, state.toPersistedBytes())))
        val commits = store.commits
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(commits, store.commits)
        assertEquals(0, store.scans)
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(0)))
        assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(1)))
    }

    @Test
    fun resumesFromAnExpansionKeyLargerThanAnInlineCheckpoint() = runTest {
        val longKey = ByteArray(4_096) { 9 }
        val payload = byteArrayOf(77)
        val store = Store().apply { seed(); data[longKey.toHexString()] = longKey to payload; failAfter = 1 }

        assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
        assertEquals(StorageFormat.LEGACY, store.readStorageFormat())
        assertContentEquals(payload, store.get(1, longKey))

        val overflowKey = "maryk.storage/expand-cursor".encodeToByteArray()
        assertContentEquals(longKey, store.get(0, overflowKey))
        val state = MigrationState.requireFromPersistedBytes(requireNotNull(store.get(0, StorageFormatUpgradeStateKey)))
        assertEquals(MigrationPhase.Expand, state.phase)
        assertTrue(requireNotNull(state.cursor).size < 100)
        store.failAfter = Int.MAX_VALUE

        for (replacement in listOf(null, longKey.copyOf().also { it[it.lastIndex] = 0 })) {
            store.commit(listOf(StorageFormatWrite(0, overflowKey, replacement)))
            val commits = store.commits
            assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
            assertEquals(commits, store.commits)
            assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(0)))
            assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(1)))
        }
        store.commit(listOf(StorageFormatWrite(0, overflowKey, longKey)))
        store.upgradeStorageFormat()

        assertEquals(StorageFormat.CURRENT, store.readStorageFormat())
        assertNull(store.get(0, overflowKey))
        assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(0)))
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(1)))
        assertContentEquals(payload, store.get(1, longKey))
    }

    @Test
    fun restoresPersistedNamespaceOrdinalsAfterSourceDefinitionsReorder() = runTest {
        val names = listOf("t:1", "t:2", "ht:1", "receipts")
        val oldOrder = listOf("t:2", "t:1", "ht:1", "receipts")
        fun checkpoint(order: List<String>) = MigrationState(
            "storage:1->2:" + order.joinToString(",") + StorageFormatNamespacePolicy,
            MigrationPhase.Contract, MigrationStateStatus.Running, 1u, "1", "2", message = "staged-count:0",
        ).toPersistedBytes()

        assertEquals(names, restoreStorageFormatNamespaceOrder(names, null, { null }) { it })
        assertEquals(oldOrder, restoreStorageFormatNamespaceOrder(names, checkpoint(oldOrder), { null }) { it })
        for (invalid in listOf(oldOrder.drop(1), oldOrder.reversed(), oldOrder.toMutableList().apply { this[0] = "t:1" })) {
            assertFailsWith<MigrationException> { restoreStorageFormatNamespaceOrder(names, checkpoint(invalid), { null }) { it } }
        }
    }

    @Test
    fun resumesWithAnInventoryLargerThanTheInlineMigrationIdentifier() = runTest {
        val order = (10_000..10_600).map { "t:$it" } + "receipts"
        val discovered = order.dropLast(1).reversed() + "receipts"
        val store = Store().apply {
            identity = order.joinToString(",") + StorageFormatNamespacePolicy
            seed()
            failAfter = 1
        }
        val inline = "storage:1->2:${store.identity}"
        assertTrue(inline.length > 4_096)
        assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
        store.failAfter = Int.MAX_VALUE

        val checkpoint = assertNotNull(store.get(0, StorageFormatUpgradeStateKey))
        val raw = assertNotNull(store.get(0, StorageFormatNamespaceInventoryKey))
        assertContentEquals(inline.encodeToByteArray(), raw)
        assertTrue(MigrationState.requireFromPersistedBytes(checkpoint).migrationId.length < 100)
        assertEquals(order, restoreStorageFormatNamespaceOrder(discovered, checkpoint, { store.get(0, it) }) { it })

        for (replacement in listOf(null, raw.copyOf().also { it[it.lastIndex] = 0 })) {
            store.commit(listOf(StorageFormatWrite(0, StorageFormatNamespaceInventoryKey, replacement)))
            val commits = store.commits
            assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
            assertEquals(commits, store.commits)
            assertEquals(StorageFormat.LEGACY, store.readStorageFormat())
        }
        store.commit(listOf(StorageFormatWrite(0, StorageFormatNamespaceInventoryKey, raw)))
        store.upgradeStorageFormat()
        assertEquals(StorageFormat.CURRENT, store.readStorageFormat())
        assertNull(store.get(0, StorageFormatNamespaceInventoryKey))
        assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(0)))
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(1)))
    }

    @Test
    fun missingStagedEntryCannotLoseASwappedSourceValue() = runTest {
        val store = Store().apply { seed(); failAfter = 1 }
        assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
        store.failAfter = Int.MAX_VALUE
        val prefix = "maryk.storage/stage/".encodeToByteArray()
        val staged = store.scan(0, prefix, 64u)
            .filter { it.key.copyOfRange(0, minOf(it.key.size, prefix.size)).contentEquals(prefix) }
        assertEquals(2, staged.size)
        store.commit(listOf(StorageFormatWrite(0, staged.last().key, null)))
        val commits = store.commits
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(commits, store.commits)
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(0)))
        assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(1)))
    }

    @Test
    fun missingStagedTailIsRejectedAfterEveryPhaseTransition() = runTest {
        val completed = Store().apply { seed() }
        completed.upgradeStorageFormat()
        val phases = mutableSetOf<MigrationPhase>()
        for (boundary in 1 until completed.commits) {
            val store = Store().apply { seed(); failAfter = boundary }
            assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
            store.failAfter = Int.MAX_VALUE
            val state = MigrationState.requireFromPersistedBytes(store.get(0, StorageFormatUpgradeStateKey)!!)
            if (state.phase == MigrationPhase.Expand || state.message == "cleanup") continue
            phases += state.phase
            val prefix = "maryk.storage/stage/".encodeToByteArray()
            val staged = store.scan(0, prefix, 64u).filter { it.key.decodeToString().startsWith("maryk.storage/stage/") }
            assertEquals(2, staged.size)
            val source = store.data.mapValues { it.value.second.toHexString() }
            val targetPrefix = "maryk.storage/target/".encodeToByteArray()
            val targets = store.scan(0, targetPrefix, 64u).filter { it.key.decodeToString().startsWith("maryk.storage/target/") }
            assertEquals(2, targets.size)
            store.commit(listOf(
                StorageFormatWrite(0, staged.last().key, null),
                StorageFormatWrite(0, targets.single { it.value.contentEquals(staged.last().value.copyOfRange(12, 13)) }.key, null),
            ))
            val commits = store.commits
            assertFailsWith<MigrationException>("Commit $boundary, phase ${state.phase}") { store.upgradeStorageFormat() }
            assertEquals(commits, store.commits)
            assertEquals(source, store.data.mapValues { it.value.second.toHexString() })
        }
        assertEquals(setOf(MigrationPhase.Backfill, MigrationPhase.Verify, MigrationPhase.Contract), phases)
    }

    @Test
    fun invalidStagedNamespaceCannotRedirectWritesIntoMetadata() = runTest {
        val store = Store().apply { seed(); failAfter = 3 }
        assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
        store.failAfter = Int.MAX_VALUE
        val prefix = "maryk.storage/stage/".encodeToByteArray()
        val staged = store.scan(0, prefix, 1u).single()
        val malformed = staged.value.copyOf().also { bytes -> repeat(4) { bytes[it] = 0 } }
        store.commit(listOf(StorageFormatWrite(0, staged.key, malformed)))
        val commits = store.commits
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(commits, store.commits)
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(0)))
        assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(1)))
    }

    @Test
    fun invalidBackfillCursorCannotLeaveOldIdentitiesBehind() = runTest {
        val store = Store().apply { seed(); data.remove("01"); failAfter = 3 }
        assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
        store.failAfter = Int.MAX_VALUE
        val state = MigrationState.requireFromPersistedBytes(store.get(0, StorageFormatUpgradeStateKey)!!)
        assertEquals(MigrationPhase.Backfill, state.phase)
        store.commit(listOf(StorageFormatWrite(0, StorageFormatUpgradeStateKey,
            state.copy(cursor = "maryk.storage/target/invalid".encodeToByteArray()).toPersistedBytes())))
        val commits = store.commits
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(commits, store.commits)
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(0)))
        assertEquals(null, store.get(1, byteArrayOf(1)))
    }

    private class MultiNamespaceStore : StorageFormatUpgradeStore {
        override val namespaceCount = 3
        override val identity = "cross-batch-models-and-history"
        val tables = List(namespaceCount + 1) { mutableMapOf<String, StorageFormatRow>() }
        val writesByNamespace = mutableMapOf<Int, Int>()
        var commits = 0
        var failAtCommit = Int.MAX_VALUE
        var failBeforeCommit = false
        var failDuringPublication = false
        var publishedSchemas = 0
        var collideInLastBatch = false

        init {
            for (namespace in 1..namespaceCount) {
                repeat(145) { index ->
                    val key = byteArrayOf(index.toByte())
                    tables[namespace][key.toHexString()] = StorageFormatRow(key, byteArrayOf(namespace.toByte(), index.toByte()))
                }
            }
            val token = StorageFormatTokenPrefix + byteArrayOf(1)
            tables[0][token.toHexString()] = StorageFormatRow(token, byteArrayOf(42))
        }

        override suspend fun get(namespace: Int, key: ByteArray) = tables[namespace][key.toHexString()]?.value
        override suspend fun scan(namespace: Int, after: ByteArray?, limit: UInt): List<StorageFormatRow> {
            val afterKey = after?.toHexString()
            // Reuse the map's encoded keys instead of encoding every comparison during
            // exhaustive crash recovery. Hex ordering preserves unsigned byte ordering.
            return tables[namespace].entries.asSequence()
                .filter { afterKey == null || it.key > afterKey }
                .sortedBy { it.key }
                .take(limit.toInt())
                .map { it.value }
                .toList()
        }

        override suspend fun convert(namespace: Int, row: StorageFormatRow): StorageFormatRow {
            val index = row.key.single().toUByte().toInt()
            if (collideInLastBatch && namespace == namespaceCount && index == 127) {
                return StorageFormatRow(byteArrayOf(67), row.value)
            }
            // Move entries across the 64-row checkpoints, preserving unrelated cells.
            return if (index < 128) StorageFormatRow(byteArrayOf(((index + 67) % 128).toByte()), row.value) else row
        }

        override suspend fun commit(writes: List<StorageFormatWrite>) {
            commits++
            if (commits == failAtCommit && failBeforeCommit) throw Interrupted()
            for (write in writes) {
                val value = write.value
                if (value == null) tables[write.namespace].remove(write.key.toHexString())
                else tables[write.namespace][write.key.toHexString()] = StorageFormatRow(write.key, value)
                writesByNamespace[write.namespace] = (writesByNamespace[write.namespace] ?: 0) + 1
            }
            if (commits == failAtCommit) throw Interrupted()
        }

        override suspend fun preparePublication() {
            // Model schema pairs can publish separately before the global format stamp.
            while (publishedSchemas < namespaceCount) {
                publishedSchemas++
                if (failDuringPublication) throw Interrupted()
            }
        }

        fun snapshot() = tables.map { table -> table.mapValues { it.value.value.toHexString() } }
    }

    @Test
    fun lateCrossBatchCollisionLeavesEverySourceNamespaceIntact() = runTest {
        val store = MultiNamespaceStore().apply { collideInLastBatch = true }
        val original = store.snapshot().drop(1)
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(original, store.snapshot().drop(1))
        assertEquals(StorageFormat.LEGACY, store.readStorageFormat())
        assertTrue((1..store.namespaceCount).none { it in store.writesByNamespace })
    }

    @Test
    fun resumesCrossBatchMovesAcrossModelsAndHistoryBeforeAndAfterEveryCommit() = runTest {
        val completed = MultiNamespaceStore()
        completed.upgradeStorageFormat()
        val expected = listOf(mapOf(StorageFormatMetadataKey.toHexString() to CurrentStorageFormatStamp.toHexString())) +
            (1..completed.namespaceCount).map { namespace ->
                (0 until 145).associate { target ->
                    val source = if (target < 128) (target + 61) % 128 else target
                    byteArrayOf(target.toByte()).toHexString() to byteArrayOf(namespace.toByte(), source.toByte()).toHexString()
                }
            }
        assertEquals(expected, completed.snapshot())
        for (before in listOf(false, true)) {
            for (boundary in 1..completed.commits) {
                val store = MultiNamespaceStore().apply {
                    failAtCommit = boundary
                    failBeforeCommit = before
                }
                assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
                if (store.readStorageFormat() == StorageFormat.CURRENT) {
                    assertEquals(expected, store.snapshot(), "Published at commit $boundary, before=$before")
                }
                store.failAtCommit = Int.MAX_VALUE
                store.upgradeStorageFormat()
                assertEquals(expected, store.snapshot(), "Commit $boundary, before=$before")
                for (namespace in 1..store.namespaceCount) {
                    // The 17 unchanged cells never participate in removal or installation.
                    assertEquals(256, store.writesByNamespace[namespace])
                }
                assertEquals(store.namespaceCount, store.publishedSchemas)
                assertTrue(store.tables[0].values.none { it.key.decodeToString().startsWith("maryk.storage/token/") })
            }
        }
    }

    @Test
    fun cleanupAdvancesPastDeletedBatchesWithoutRevisitingTheirTombstones() = runTest {
        val store = MultiNamespaceStore()
        var lastDeletedKey: ByteArray? = null
        var deletedBatches = 0
        val observed = object : StorageFormatUpgradeStore by store {
            override suspend fun scan(namespace: Int, after: ByteArray?, limit: UInt): List<StorageFormatRow> {
                val state = store.get(0, StorageFormatUpgradeStateKey)?.let(MigrationState::requireFromPersistedBytes)
                if (namespace == 0 && state?.message == "cleanup") {
                    lastDeletedKey?.let { deleted ->
                        assertTrue(requireNotNull(after).toHexString() >= deleted.toHexString(),
                            "Cleanup must not seek back through already deleted batches")
                    }
                }
                return store.scan(namespace, after, limit)
            }

            override suspend fun commit(writes: List<StorageFormatWrite>) {
                val state = store.get(0, StorageFormatUpgradeStateKey)?.let(MigrationState::requireFromPersistedBytes)
                if (state?.message == "cleanup" && writes.all { it.namespace == 0 && it.value == null }) {
                    lastDeletedKey = writes.last().key
                    deletedBatches++
                }
                store.commit(writes)
            }
        }
        observed.upgradeStorageFormat()
        assertTrue(deletedBatches > 10)
        assertEquals(StorageFormat.CURRENT, store.readStorageFormat())
        val expected = MultiNamespaceStore().also { it.upgradeStorageFormat() }
        assertEquals(expected.snapshot(), store.snapshot())
    }

    @Test
    fun resumesAfterEverySourceSchemaPublicationBeforeGlobalStamp() = runTest {
        val store = MultiNamespaceStore().apply { failDuringPublication = true }
        repeat(store.namespaceCount) { expectedPublished ->
            assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
            assertEquals(expectedPublished + 1, store.publishedSchemas)
            assertEquals(StorageFormat.LEGACY, store.readStorageFormat())
        }
        store.failDuringPublication = false
        store.upgradeStorageFormat()
        assertEquals(StorageFormat.CURRENT, store.readStorageFormat())
        val expected = MultiNamespaceStore().also { it.upgradeStorageFormat() }
        assertEquals(expected.snapshot(), store.snapshot())
    }
    private class Store(private val qualifierModel: IsValuesDataModel? = null) : StorageFormatUpgradeStore {
        override val namespaceCount = 1
        override var identity = "test-index"
        val metadata = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
        val data = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
        var failAfter = Int.MAX_VALUE
        var commits = 0
        var scans = 0
        var preparations = 0
        var collision = false
        private fun table(namespace: Int) = if (namespace == 0) metadata else data
        override suspend fun get(namespace: Int, key: ByteArray) = table(namespace)[key.toHexString()]?.second
        override suspend fun scan(namespace: Int, after: ByteArray?, limit: UInt): List<StorageFormatRow> {
            scans++
            return table(namespace).values.sortedBy { it.first.toHexString() }.filter { after == null || it.first.toHexString() > after.toHexString() }
                .take(limit.toInt()).map { StorageFormatRow(it.first, it.second) }
        }
        override suspend fun commit(writes: List<StorageFormatWrite>) {
            for (write in writes) {
                val value = write.value
                if (value == null) table(write.namespace).remove(write.key.toHexString())
                else table(write.namespace)[write.key.toHexString()] = write.key to value
            }
            if (++commits == failAfter) throw Interrupted()
        }
        override suspend fun convert(namespace: Int, row: StorageFormatRow) = qualifierModel?.let {
            StorageFormatRow(it.convertLegacyStorageQualifier(row.key).bytes, row.value)
        } ?: if (row.key[0] == 9.toByte()) row else StorageFormatRow(byteArrayOf((if (collision) 3 else row.key[0].toInt() xor 1).toByte()), row.value)
        override suspend fun preparePublication() { preparations++ }
        fun seed() {
            for (key in listOf(0, 1, 9)) data[byteArrayOf(key.toByte()).toHexString()] = byteArrayOf(key.toByte()) to byteArrayOf((key + 10).toByte())
        }
    }

    @Test
    fun olderUnreleasedBackfillCheckpointCannotBypassANewPreflightPolicy() = runTest {
        val store = Store().apply { seed() }
        val previous = MigrationState("storage:1->2:${store.identity}", MigrationPhase.Backfill,
            MigrationStateStatus.Running, 1u, "1", "2")
        store.commit(listOf(StorageFormatWrite(0, StorageFormatUpgradeStateKey, previous.toPersistedBytes())))
        store.identity += ",collection-count-proof-v1"
        val original = store.data.mapValues { it.value.second.toHexString() }
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(original, store.data.mapValues { it.value.second.toHexString() })
        assertEquals(0, store.scans)
    }

    @Test
    fun collidingLegacyNanCollectionKeysFailBeforeAnySourceRowsMove() = runTest {
        val store = Store(NanQualifierModel)
        val prefix = NanQualifierModel.values.ref().toStorageByteArray() + byteArrayOf(8)
        // Literal released bytes must stay distinct even when the JS engine canonicalizes NaN Numbers.
        val first = prefix + "7ff8000000000002".hexToByteArray()
        val second = prefix + "7ff8000000000001".hexToByteArray()
        store.data[first.toHexString()] = first to byteArrayOf(10)
        store.data[second.toHexString()] = second to byteArrayOf(11)
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertContentEquals(byteArrayOf(10), store.get(1, first))
        assertContentEquals(byteArrayOf(11), store.get(1, second))
        assertEquals(StorageFormat.LEGACY, store.readStorageFormat())
    }

    @Test
    fun resumesAfterEveryCommittedBoundaryWithoutReapplyingConvertedEntries() = runTest {
        val baseline = Store().apply { seed() }
        baseline.upgradeStorageFormat()
        for (boundary in 1..baseline.commits) {
            val store = Store().apply { seed(); failAfter = boundary }
            assertFailsWith<Interrupted> { store.upgradeStorageFormat() }
            store.failAfter = Int.MAX_VALUE
            store.upgradeStorageFormat()
            assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(0)))
            assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(1)))
            assertContentEquals(byteArrayOf(19), store.get(1, byteArrayOf(9)))
            assertEquals(StorageFormat.CURRENT, store.readStorageFormat())
            val scans = store.scans
            store.upgradeStorageFormat()
            assertEquals(scans, store.scans)
        }
    }

    @Test
    fun collisionFailsBeforeAnySourceRowsAreChanged() = runTest {
        val store = Store().apply { seed(); collision = true }
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertContentEquals(byteArrayOf(10), store.get(1, byteArrayOf(0)))
        assertContentEquals(byteArrayOf(11), store.get(1, byteArrayOf(1)))
        assertEquals(1, store.readStorageFormat())
    }

    @Test
    fun unknownFutureFormatIsRejectedWithoutScanningData() = runTest {
        val store = Store().apply { seed() }
        store.commit(listOf(StorageFormatWrite(0, StorageFormatMetadataKey, "3".encodeToByteArray())))
        assertFailsWith<MigrationException> { store.upgradeStorageFormat() }
        assertEquals(0, store.scans)
    }
}
