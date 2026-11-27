package maryk.datastore.indexeddb

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.StorageException
import kotlin.test.assertFailsWith
import kotlin.test.assertContentEquals
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt16
import maryk.datastore.indexeddb.processors.createHardDeleteHistoryRowKey
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Order
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.indexeddb.processors.hardDeleteHistoryRowReadObserver

class HardDeleteBoundaryTest {
    @Test
    fun scanUpdatesKeepsOneRevisionAcrossAnExternalRecreation() = runTest {
        installIndexedDbForTests()
        val model = HardDeleteRecord
        val name = "delete-snapshot-${Random.nextInt()}"
        val reader = IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true)
        val writer = IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val alive = model.create { id with 5u.toUShort() }
            val original = assertIs<AddSuccess<HardDeleteRecord>>(writer.execute(model.add(alive)).statuses.single())
            val other = assertIs<AddSuccess<HardDeleteRecord>>(writer.execute(
                model.add(model.create { id with 8u.toUShort() }),
            ).statuses.single())
            val otherDelete = assertIs<DeleteSuccess<HardDeleteRecord>>(
                writer.execute(model.delete(other.key, hardDelete = true)).statuses.single(),
            )
            var recreated: AddSuccess<HardDeleteRecord>? = null
            hardDeleteHistoryRowReadObserver = {
                if (recreated == null) {
                    assertIs<DeleteSuccess<HardDeleteRecord>>(
                        writer.execute(model.delete(original.key, hardDelete = true)).statuses.single(),
                    )
                    recreated = assertIs<AddSuccess<HardDeleteRecord>>(writer.execute(model.add(alive)).statuses.single())
                }
            }
            val result = reader.execute(model.scanUpdates(fromVersion = original.version, limit = 10u))
            val replacement = checkNotNull(recreated)
            val header = assertIs<OrderedKeysUpdate<HardDeleteRecord>>(result.updates.first())
            assertEquals(replacement.version, header.version)
            assertEquals(listOf(original.key), header.keys)
            assertEquals(listOf(replacement.version), result.updates.filterIsInstance<AdditionUpdate<HardDeleteRecord>>().map { it.version })
            assertTrue(result.updates.filterIsInstance<RemovalUpdate<HardDeleteRecord>>().any { it.version == otherDelete.version })
        } finally {
            hardDeleteHistoryRowReadObserver = null
            writer.close()
            reader.close()
        }
    }

    @Test
    fun compactionPreservesDeletionMarkersWithAnUnreadableVersion() = runTest {
        installIndexedDbForTests()
        val model = HardDeleteRecord
        val store = IndexedDbDataStore.open("invalid-deletion-version-${Random.nextInt()}", mapOf(1u to model))
        try {
            val key = byteArrayOf(0, 5)
            val marker = byteArrayOf(1) + ByteArray(8)
            store.byteStore.put("hd:1", key, marker)
            assertFailsWith<StorageException> { store.compactReplicationTombstones(1uL) }
            assertContentEquals(marker, store.byteStore.get("hd:1", key))
        } finally {
            store.close()
        }
    }

    @Test
    fun historicRemovalUsesDeletionStateAtTheRequestedRevision() = runTest {
        installIndexedDbForTests()
        val model = HardDeleteRecord
        val store = IndexedDbDataStore.open("historical-removal-state-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val added = assertIs<AddSuccess<HardDeleteRecord>>(store.execute(model.add(model.create { id with 5u.toUShort() })).statuses.single())
            assertIs<DeleteSuccess<HardDeleteRecord>>(store.execute(model.delete(added.key)).statuses.single())
            val page = store.execute(model.scanUpdates(where = Equals(model.ref { id } with 6u.toUShort()),
                order = Order.ascending, toVersion = added.version, orderedKeys = listOf(added.key)))
            assertEquals(NotInRange, page.updates.filterIsInstance<RemovalUpdate<*>>().single().reason)
        } finally {
            store.close()
        }
    }

    @Test
    fun malformedDeletionRowsDoNotStealTheResultOrTheRevision() = runTest {
        installIndexedDbForTests()
        val model = HardDeleteRecord
        val store = IndexedDbDataStore.open("malformed-deletions-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val key = assertIs<AddSuccess<HardDeleteRecord>>(store.execute(model.add(model.create { id with 5u.toUShort() })).statuses.single()).key
            val version = assertIs<DeleteSuccess<HardDeleteRecord>>(store.execute(model.delete(key, hardDelete = true)).statuses.single()).version
            store.byteStore.put("hdk:1", byteArrayOf(0, 1), byteArrayOf(1))
            store.byteStore.put("hdk:1", createHardDeleteHistoryRowKey(key.bytes, version + 1u) + byteArrayOf(0), byteArrayOf(1))
            store.byteStore.put("hdk:1", createHardDeleteHistoryRowKey(key.bytes, version + 2u), byteArrayOf(1, 0))
            val updates = store.execute(model.scanUpdates(fromVersion = 1uL, toVersion = version + 2u, limit = 1u))
            val removal = updates.updates.filterIsInstance<RemovalUpdate<HardDeleteRecord>>().single()
            assertEquals(key, removal.key)
            assertEquals(version, removal.version)
        } finally {
            store.close()
        }
    }

    @Test
    fun maximumHardDeleteKeyIsReturnedOnce() = runTest {
        verifyMaximumHardDelete(excludeByVersion = false)
    }

    @Test
    fun excludedMaximumHardDeleteKeyTerminates() = runTest {
        verifyMaximumHardDelete(excludeByVersion = true)
    }

    private suspend fun verifyMaximumHardDelete(excludeByVersion: Boolean) = withContext(Dispatchers.Default) {
        installIndexedDbForTests()
        val databaseName = "maryk-hard-delete-boundary-${Random.nextInt()}"
        val store = IndexedDbDataStore.open(
            databaseName = databaseName,
            dataModelsById = mapOf(1u to HardDeleteRecord),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )
        var rowsRead = 0
        try {
            val added = assertIs<AddSuccess<HardDeleteRecord>>(store.execute(HardDeleteRecord.add(HardDeleteRecord.create {
                id with 65535u.toUShort()
            })).statuses.single())
            val key = added.key
            val deleteVersion = assertIs<DeleteSuccess<HardDeleteRecord>>(
                store.execute(HardDeleteRecord.delete(key, hardDelete = true)).statuses.single()
            ).version
            hardDeleteHistoryRowReadObserver = {
                check(++rowsRead <= 20) { "Hard-delete scan exceeded its row budget (possible loop)" }
            }
            val updates = withTimeout(10.seconds) {
                store.execute(HardDeleteRecord.scanUpdates(
                    fromVersion = if (excludeByVersion) deleteVersion + 1u else 1uL,
                    toVersion = if (excludeByVersion) deleteVersion + 1u else deleteVersion,
                    limit = 10u,
                ))
            }
            assertTrue(updates.updates.filterIsInstance<OrderedKeysUpdate<HardDeleteRecord>>().single().keys.isEmpty())
            val removals = updates.updates.filterIsInstance<RemovalUpdate<HardDeleteRecord>>()
            assertEquals(if (excludeByVersion) emptyList() else listOf(key), removals.map { it.key })
            removals.forEach {
                assertEquals(deleteVersion, it.version)
                assertEquals(HardDelete, it.reason)
            }
            assertTrue(rowsRead <= 2, "Expected at most two history reads, got $rowsRead")
        } finally {
            hardDeleteHistoryRowReadObserver = null
            store.close()
        }
    }
}

private object HardDeleteRecord : RootDataModel<HardDeleteRecord>(
    keyDefinition = { HardDeleteRecord.id.ref() },
    minimumKeyScanByteRange = 0u,
) {
    val id by number(1u, type = UInt16, final = true)
}
