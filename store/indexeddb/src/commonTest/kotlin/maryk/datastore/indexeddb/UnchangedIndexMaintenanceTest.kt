package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.updates.Update
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private object MaintainedIndexRecord : RootDataModel<MaintainedIndexRecord>(indexes = { listOf(MaintainedIndexRecord.name.ref()) }) {
    val name by string(1u)
    val status by string(2u)
}

class UnchangedIndexMaintenanceTest {
    @Test
    fun repeatedKeyWritesKeepSeparateJournalPayloadsAndOneVerifiedRevision() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val previous = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            try {
                val database = "repeated-key-journal-${Random.nextInt()}"
                val models = mapOf(1u to MaintainedIndexRecord)
                val store = IndexedDbDataStore.open(database, models, keepAllVersions = true, keepUpdateHistoryIndex = true)
                try {
                    val peer = IndexedDbDataStore.open(database, models, keepAllVersions = true, keepUpdateHistoryIndex = true)
                    try {
                        val model = MaintainedIndexRecord
                        val added = assertIs<AddSuccess<MaintainedIndexRecord>>(store.execute(model.add(
                            model.create { name with "original"; status with "old" },
                        )).statuses.single())
                        val statuses = store.execute(model.change(
                            added.key.change(Change(model.name.ref() with "renamed")),
                            added.key.change(Change(model.status.ref() with "new")),
                        )).statuses
                        val version = statuses.map { assertIs<ChangeSuccess<MaintainedIndexRecord>>(it).version }.distinct().single()
                        val journalChanges = store.byteStore.scan(CommitJournalStoreName).mapNotNull { (key, value) ->
                            decodeCommitJournalEntry(models, store.sensitiveFields, key, value)
                                .let { it as? Update.Change<*> }?.takeIf { it.version == version }
                        }
                        assertEquals(listOf(listOf("renamed"), listOf("new")), journalChanges.map { event ->
                            event.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }.map { it.value }
                        })
                        assertEquals(true, store.verifyUpdateHistoryIndex(1u))
                    } finally { peer.close() }
                } finally { store.close() }
            } finally { indexedDbJournalPollingPausedForTests = previous }
        }
    }

    @Test
    fun descendingHistoricScanIncludesItsStartingIndexEntry() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("historic-desc-start-${Random.nextInt()}",
            mapOf(1u to MaintainedIndexRecord), keepAllVersions = true)
        try {
            val added = store.execute(MaintainedIndexRecord.add(
                MaintainedIndexRecord.create { name with "a"; status with "one" },
                MaintainedIndexRecord.create { name with "b"; status with "two" },
                MaintainedIndexRecord.create { name with "c"; status with "three" },
            )).statuses.map { assertIs<AddSuccess<MaintainedIndexRecord>>(it) }
            for (includeStart in listOf(true, false)) {
                val scanned = store.execute(MaintainedIndexRecord.scan(startKey = added[1].key,
                    order = MaintainedIndexRecord.name.ref().descending(), includeStart = includeStart,
                    toVersion = added.last().version))
                val expected = if (includeStart) listOf(added[1].key, added[0].key) else listOf(added[0].key)
                assertEquals(expected, scanned.values.map { it.key })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun unrelatedChangesKeepIndexHistoryAndDeletionTransitionsRemainReplayable() = runTest {
        installIndexedDbForTests()
        withoutBroadcastChannelForTests {
            val paused = indexedDbJournalPollingPausedForTests
            indexedDbJournalPollingPausedForTests = true
            try {
                val database = "unchanged-index-${Random.nextInt()}"
                val models = mapOf(1u to MaintainedIndexRecord)
                val store = IndexedDbDataStore.open(database, models, keepAllVersions = true)
                // Keep a peer consumer so journal payloads remain available for assertions.
                val peer = IndexedDbDataStore.open(database, models, keepAllVersions = true)
                try {
                    val added = assertIs<AddSuccess<MaintainedIndexRecord>>(store.execute(MaintainedIndexRecord.add(
                        MaintainedIndexRecord.create { name with "before"; status with "initial" }
                    )).statuses.single())
                    val keys = store.byteStore.getAllKeys("hi:1").map { Bytes(it) }
                    val changed = assertIs<ChangeSuccess<MaintainedIndexRecord>>(store.execute(MaintainedIndexRecord.change(
                        added.key.change(Change(MaintainedIndexRecord.status.ref() with "updated"))
                    )).statuses.single())
                    assertEquals(keys, store.byteStore.getAllKeys("hi:1").map { Bytes(it) })
                    val historical = store.execute(MaintainedIndexRecord.scan(
                        where = Equals(MaintainedIndexRecord.name.ref() with "before"),
                        order = MaintainedIndexRecord.name.ref().ascending(), toVersion = changed.version,
                    ))
                    assertEquals("updated", historical.values.single().values { status })
                    val moved = assertIs<ChangeSuccess<MaintainedIndexRecord>>(store.execute(MaintainedIndexRecord.change(
                        added.key.change(Change(MaintainedIndexRecord.name.ref() with "after"))
                    )).statuses.single())
                    assertEquals(1, store.execute(MaintainedIndexRecord.scan(
                        where = Equals(MaintainedIndexRecord.name.ref() with "before"),
                        order = MaintainedIndexRecord.name.ref().ascending(), toVersion = changed.version,
                    )).values.size)
                    assertEquals(1, store.execute(MaintainedIndexRecord.scan(
                        where = Equals(MaintainedIndexRecord.name.ref() with "after"),
                        order = MaintainedIndexRecord.name.ref().ascending(), toVersion = moved.version,
                    )).values.size)
                    val deleted = assertIs<ChangeSuccess<MaintainedIndexRecord>>(store.execute(MaintainedIndexRecord.change(
                        added.key.change(ObjectSoftDeleteChange(true))
                    )).statuses.single())
                    assertEquals(0, store.execute(MaintainedIndexRecord.scan(
                        where = Equals(MaintainedIndexRecord.name.ref() with "after"),
                        order = MaintainedIndexRecord.name.ref().ascending(), toVersion = deleted.version,
                    )).values.size)
                    store.execute(MaintainedIndexRecord.change(added.key.change(ObjectSoftDeleteChange(false))))
                    assertEquals(1, store.execute(MaintainedIndexRecord.scan(
                        where = Equals(MaintainedIndexRecord.name.ref() with "after"),
                        order = MaintainedIndexRecord.name.ref().ascending(),
                    )).values.size)
                    val journal = store.byteStore.scan(CommitJournalStoreName).last()
                    val update = assertIs<Update.Change<*>>(decodeCommitJournalEntry(models, store.sensitiveFields,
                        journal.first, journal.second))
                    assertEquals(1, update.changes.filterIsInstance<IndexChange>().flatMap { it.changes }.filterIsInstance<IndexUpdate>().size)
                } finally { peer.close(); store.close() }
            } finally { indexedDbJournalPollingPausedForTests = paused }
        }
    }
}
