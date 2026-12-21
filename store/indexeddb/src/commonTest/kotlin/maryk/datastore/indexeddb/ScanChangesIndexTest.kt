package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.SplitOn
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.indexeddb.processors.ChangeHistoryEncodingException
import maryk.datastore.indexeddb.processors.addChangeLog
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.createUpdateHistoryRowKey
import maryk.datastore.indexeddb.processors.unserializableChangeLogMarker
import maryk.test.models.AnyValueIncMapIndexModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private object SplitIndexRecord : RootDataModel<SplitIndexRecord>(
    keyDefinition = { SplitIndexRecord.id.ref() },
    indexes = { listOf(
        Multiple(SplitIndexRecord.rank.ref(), Split(SplitIndexRecord.label.ref(), SplitOn.Whitespace)),
        SplitIndexRecord.rank.ref(), // Unfiltered history scans must include rows without tokens.
    ) },
    minimumKeyScanByteRange = 0u,
) {
    val id by number(1u, type = UInt32, final = true)
    val rank by number(2u, type = UInt32, final = true, default = 1u)
    val label by string(3u, final = true)
    val detail by string(4u, required = false)
}

class ScanChangesIndexTest {
    @Test
    fun descendingChangesUseTheMatchingIndexEntry() = runTest {
        installIndexedDbForTests()
        val model = SplitIndexRecord
        val store = IndexedDbDataStore.open("changes-split-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = true)
        try {
            val first = model.create {
                id with 1u
                label with "m z"
            }
            val second = model.create {
                id with 2u
                label with "m"
            }
            val (firstStatus, secondStatus) = store.execute(model.add(first, second)).statuses
            val firstAdded = assertIs<AddSuccess<SplitIndexRecord>>(firstStatus)
            val secondAdded = assertIs<AddSuccess<SplitIndexRecord>>(secondStatus)
            val order = model.rank.ref().descending()
            val filter = Equals(model.label.ref() with "m")
            val expectedOrder = listOf(secondAdded.key, firstAdded.key)
            for (version in listOf(null, secondAdded.version)) {
                val values = store.execute(model.scan(where = filter, order = order, toVersion = version))
                assertContentEquals(model.Meta.indexes!!.first().referenceStorageByteArray.bytes,
                    assertIs<FetchByIndexScan>(values.dataFetchType).index)
                assertEquals(expectedOrder, values.values.map { it.key })

                val page = store.execute(model.scanChanges(where = filter, order = order, toVersion = version, limit = 1u))
                assertEquals(listOf(secondAdded.key), page.changes.map { it.key })

                val inclusive = store.execute(model.scanChanges(
                    startKey = secondAdded.key,
                    where = filter,
                    order = order,
                    toVersion = version,
                ))
                assertEquals(expectedOrder, inclusive.changes.map { it.key })

                val exclusive = store.execute(model.scanChanges(
                    startKey = secondAdded.key,
                    includeStart = false,
                    where = filter,
                    order = order,
                    toVersion = version,
                ))
                assertEquals(listOf(firstAdded.key), exclusive.changes.map { it.key })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun unchangedCurrentSnapshotRecoversCreationMarkerForChangesReads() = runTest {
        installIndexedDbForTests()
        val model = SplitIndexRecord
        val store = IndexedDbDataStore.open("changes-marker-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = false)
        try {
            val values = model.create {
                id with 1u
                label with "m"
                detail with "original"
            }
            val added = assertIs<AddSuccess<SplitIndexRecord>>(store.execute(model.add(values)).statuses.single())
            store.byteStore.put("c:1", createChangeLogRowKey(added.key.bytes, added.version), unserializableChangeLogMarker)
            val select = model.graph { listOf(detail) }
            val expected = listOf(VersionedChanges(added.version, listOf(ObjectCreate, Change(model.ref { detail } with "original"))))

            val point = store.execute(model.getChanges(added.key, select = select)).changes.single()
            assertEquals(expected, point.changes)
            for (order in listOf(null, model.rank.ref().descending())) {
                val page = store.execute(model.scanChanges(order = order, select = select, limit = 1u)).changes.single()
                assertEquals(expected, page.changes)
            }

            assertIs<ChangeSuccess<SplitIndexRecord>>(
                store.execute(model.change(added.key.change(Change(model.ref { detail } with "updated")))).statuses.single(),
            )
            assertFailsWith<RequestException> { store.execute(model.getChanges(added.key)) }
            assertFailsWith<RequestException> { store.execute(model.scanChanges()) }
        } finally {
            store.close()
        }
    }

    @Test
    fun indexScanRecoversMissingCreationLogFromTheCreationSnapshot() = runTest {
        installIndexedDbForTests()
        val model = SplitIndexRecord
        for (keepHistory in listOf(true, false)) {
            val store = IndexedDbDataStore.open("changes-missing-${Random.nextInt()}", mapOf(1u to model), keepAllVersions = keepHistory)
            try {
                val values = model.create {
                    id with 1u
                    label with "m"
                    detail with "original"
                }
                val added = assertIs<AddSuccess<SplitIndexRecord>>(store.execute(model.add(values)).statuses.single())
                val changed = assertIs<ChangeSuccess<SplitIndexRecord>>(
                    store.execute(model.change(added.key.change(Change(model.ref { detail } with "updated")))).statuses.single(),
                )
                store.byteStore.delete("c:1", createChangeLogRowKey(added.key.bytes, added.version))
                store.byteStore.delete("c:1", createChangeLogRowKey(added.key.bytes, changed.version))

                val request = model.scanChanges(order = model.rank.ref().descending(), select = model.graph { listOf(detail) }, limit = 1u)
                if (keepHistory) {
                    val creationOnly = model.scanChanges(order = model.rank.ref().descending(), select = model.graph { listOf(detail) },
                        limit = 1u, toVersion = added.version)
                    assertEquals(
                        listOf(VersionedChanges(added.version, listOf(ObjectCreate, Change(model.ref { detail } with "original")))),
                        store.execute(creationOnly).changes.single().changes,
                    )
                    assertFailsWith<StorageException> { store.execute(request) }
                } else {
                    assertFailsWith<RequestException> { store.execute(request) }
                }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun historyScanSurfacesUnreadableRevision() = runTest {
        installIndexedDbForTests()
        val model = SplitIndexRecord
        val store = IndexedDbDataStore.open(
            "history-marker-${Random.nextInt()}",
            mapOf(1u to model),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )
        try {
            val values = model.create {
                id with 1u
                label with "m"
            }
            val added = assertIs<AddSuccess<SplitIndexRecord>>(store.execute(model.add(values)).statuses.single())
            val changed = assertIs<ChangeSuccess<SplitIndexRecord>>(
                store.execute(model.change(added.key.change(Change(model.ref { detail } with "updated")))).statuses.single(),
            )
            store.byteStore.put("uh:1", createUpdateHistoryRowKey(changed.version, added.key.bytes), unserializableChangeLogMarker)
            assertFailsWith<RequestException> {
                store.execute(model.scanUpdateHistory(fromVersion = added.version, toVersion = changed.version))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun unserializableChangeDoesNotQueueAnUnreadableLogRow() = runTest {
        val model = AnyValueIncMapIndexModel
        val values = model.create {
            name with "a"
            incMapValues with mapOf(1u to "member")
        }
        val invalidChange = Change(model.ref { incMapValues.anyKey() } with "invalid operand")
        val operations = mutableListOf<IndexedDbWriteOperation>()
        assertFailsWith<ChangeHistoryEncodingException> {
            operations.addChangeLog(
                dataModel = model,
                modelId = 1u,
                sensitiveFields = IndexedDbSensitiveFieldSupport(mapOf(1u to model), null),
                changeStoreName = "c:1",
                keyBytes = model.key(values).bytes,
                version = 1uL,
                changes = listOf(invalidChange),
            )
        }
        assertTrue(operations.isEmpty())
    }
}
