package maryk.datastore.foundationdb

import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.query.pairs.with
import maryk.core.query.requests.get
import maryk.datastore.foundationdb.clusterlog.ClusterLogAddition
import maryk.datastore.foundationdb.clusterlog.ClusterLogDeletion
import maryk.datastore.foundationdb.clusterlog.ClusterLogIntegrityException
import maryk.datastore.foundationdb.clusterlog.ClusterUpdateLog
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.foundationdb.tuple.Tuple
import maryk.foundationdb.tuple.Versionstamp
import maryk.lib.bytes.combineToByteArray
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class ClusterLogStoredIdentityTest {
    @Test
    fun malformedLegacyRowCanBePassedByAPersistedCursor() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "cluster-log-malformed-legacy-row", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val log = testLog(store.getTableDirs(1u).modelPrefix + "legacy-test".encodeToByteArray(), "reader")
            val start = log.initialCursorAtOrAfter(0, 1u, 0uL)
            val malformed = log.minimalKeyAtOrAfter(0, 1u, 0uL) + byteArrayOf(1)
            store.runTransaction { it.set(malformed, byteArrayOf(1)) }

            val first = store.runTransaction { log.tailOnce(it, 0, 1u, start, 1) }
            assertEquals(emptyList(), first.decoded)
            val saved = assertNotNull(first.lastKey)
            store.runTransaction { log.writeCursorKey(it, 0, 1u, saved) }
            val reopened = store.runTransaction { log.readCursorKey(it, 0, 1u) }
            assertContentEquals(saved, reopened)
            val activation = store.runTransaction { log.tailOnce(it, 0, 1u, reopened, 1) }
            assertEquals(emptyList(), activation.decoded)
            val activated = assertNotNull(activation.lastKey)
            assertNull(store.runTransaction { log.tailOnce(it, 0, 1u, activated, 1) }.lastKey)
        } finally {
            store.close()
        }
    }

    @Test
    fun malformedPersistedCursorFailsTheActiveStreamAndRemainsUnchanged() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "cluster-log-invalid-cursor", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = true,
                clusterUpdateLogConsumerId = "reader",
                clusterUpdateLogShardCount = 1,
            ),
        )
        try {
            val log = requireNotNull(store.clusterUpdateLog)
            val cursorKey = log.cursorKey(0, 1u)
            val malformed = log.shardModelPrefix(0, 1u) +
                Tuple.from(Versionstamp.complete(ByteArray(10).also { it[7] = 20 })).pack()
            store.runTransaction { it.set(cursorKey, malformed) }
            val request = SimpleMarykModel.get(SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize)))
            assertFailsWith<ClusterLogIntegrityException> {
                withTimeout(4_000) { store.executeFlow(request).collect {} }
            }
            assertContentEquals(malformed, store.runTransaction { it.get(cursorKey).awaitResult() })
        } finally {
            store.close()
        }
    }

    @Test
    fun corruptInlineUpdateStopsBeforeAdvancingTheCursor() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "cluster-log-identity", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            for (legacy in listOf(false, true)) {
                val prefix = combineToByteArray(store.getTableDirs(1u).modelPrefix, "identity-$legacy".encodeToByteArray())
                val log = testLog(prefix, "reader")
                val writer = testLog(prefix, "writer")
                val recordKey = Bytes(ByteArray(16) { 3 })
                val corrupt = writer.encodeValue(1u, ClusterLogDeletion(recordKey, 99uL, false), SimpleMarykModel)
                val valid = ClusterLogDeletion(recordKey, 11uL, false)
                fun rowKey(version: ULong, commit: Long): ByteArray {
                    val clock = ByteArray(8).also { it[7] = version.toByte() }
                    val stamp = Versionstamp.complete(ByteArray(10).also { it[7] = commit.toByte() })
                    val fields = if (legacy) {
                        listOf(0, 1L, clock, recordKey.bytes, "writer".encodeToByteArray(), stamp)
                    } else {
                        listOf(0, 1L, stamp, clock, recordKey.bytes, "writer".encodeToByteArray())
                    }
                    return combineToByteArray(prefix, Tuple.from(*fields.toTypedArray()).pack())
                }
                val corruptKey = rowKey(10uL, 41L)
                store.runTransaction { tr ->
                    tr.set(corruptKey, corrupt)
                    tr.set(rowKey(11uL, 42L), writer.encodeValue(1u, valid, SimpleMarykModel))
                }
                var cursor: ByteArray? = null
                if (!legacy) {
                    val activation = store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 1) }
                    assertEquals(0, activation.decoded.size)
                    cursor = assertNotNull(activation.lastKey)
                }
                val restored = ClusterLogDeletion(recordKey, 10uL, false)
                val payload = writer.encodeValue(1u, restored, SimpleMarykModel)
                if (!legacy) {
                    // Appending a tuple element keeps the key inside the current commit-order range
                    // while making the physical identity invalid.
                    val invalidKey = corruptKey + byteArrayOf(0)
                    store.runTransaction {
                        it.clear(corruptKey)
                        it.set(invalidKey, payload)
                    }
                    assertFailsWith<StorageException> {
                        store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 2) }
                    }
                    store.runTransaction { it.clear(invalidKey) }
                }
                for (damaged in listOf(corrupt, payload.copyOf(payload.size - 1), payload.copyOf().also { it[it.lastIndex] = 2 })) {
                    store.runTransaction { it.set(corruptKey, damaged) }
                    assertFailsWith<StorageException> {
                        store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 2) }
                    }
                    assertContentEquals(damaged, store.runTransaction { it.get(corruptKey).awaitResult() })
                }
                store.runTransaction { it.set(corruptKey, payload) }
                val recovered = store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 1) }
                assertEquals(restored, recovered.decoded.single().update)
                cursor = assertNotNull(recovered.lastKey)
                val next = store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 1) }
                assertEquals(valid, next.decoded.single().update)
                assertEquals(42L, next.decoded.single().commitVersion)
                val end = store.runTransaction { log.tailOnce(it, 0, 1u, assertNotNull(next.lastKey), 1) }
                assertEquals(0, end.decoded.size)
                if (!legacy) assertNull(end.lastKey)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun missingChunkCannotAdvanceTheCurrentLogCursorPastALaterCommit() = runBoundedIntegrationTest {
        val models = mapOf(1u to SimpleMarykModel)
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "cluster-log-chunks", Uuid.random().toString()),
            dataModelsById = models,
        )
        try {
            val prefix = store.getTableDirs(1u).modelPrefix + "chunk-order".encodeToByteArray()
            val log = testLog(prefix, "reader")
            val writer = testLog(prefix, "writer")
            val key = Bytes(ByteArray(16) { 9 })
            val large = ClusterLogAddition(key, 10uL, SimpleMarykModel.create { value with "ha${"x".repeat(200_005)}" })
            val later = ClusterLogDeletion(key, 11uL, false)
            val cursor = store.runTransaction { tr ->
                val activated = assertNotNull(log.tailOnce(tr, 0, 1u, null, 2).lastKey)
                log.writeCursorKey(tr, 0, 1u, activated)
                activated
            }
            store.runTransaction { writer.append(it, 1u, large) }
            store.runTransaction { writer.append(it, 1u, later) }
            val chunks = store.runTransaction { it.getRange(writer.chunkRange(0, 1u)).asList().awaitResult() }
            val missing = chunks[1]
            store.runTransaction { it.clear(missing.key) }

            assertFailsWith<StorageException> {
                store.runTransaction { tr ->
                    val page = log.tailOnce(tr, 0, 1u, cursor, 2)
                    page.lastKey?.let { log.writeCursorKey(tr, 0, 1u, it) }
                }
            }
            assertContentEquals(cursor, store.runTransaction { log.readCursorKey(it, 0, 1u) })

            store.runTransaction { it.set(missing.key, missing.value) }
            val recovered = store.runTransaction { log.tailOnce(it, 0, 1u, cursor, 2) }
            assertEquals(listOf(large, later), recovered.decoded.map { it.update })
            assertNull(store.runTransaction { log.tailOnce(it, 0, 1u, assertNotNull(recovered.lastKey), 2) }.lastKey)
        } finally {
            store.close()
        }
    }

    private fun testLog(prefix: ByteArray, origin: String) = ClusterUpdateLog(
        logPrefix = prefix,
        consumerPrefix = prefix + byteArrayOf(1),
        headPrefix = null,
        headGroupCount = 0,
        shardCount = 1,
        originId = origin,
        dataModelsById = mapOf(1u to SimpleMarykModel),
        consumerId = origin,
        retention = ClusterUpdateLog.retentionDefault(),
    )
}
