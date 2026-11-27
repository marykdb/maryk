package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.requests.add
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.change
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.restore
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.orders.Order
import maryk.core.query.pairs.with
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanUpdates
import maryk.core.query.requests.scan
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.FetchByUniqueKey
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith

object HistoricalOwner : RootDataModel<HistoricalOwner>(
    indexes = { listOf(HistoricalOwner.code.ref()) },
    minimumKeyScanByteRange = 0u,
) {
    val code by string(1u, unique = true)
    val body by string(2u)
    val items by list(3u, required = false, valueDefinition = StringDefinition())
}

val historicalOwnershipModels = mapOf(1u to HistoricalOwner)

/** Valid source histories; conflicting overlapping claims remain an engine-specific policy. */
class HistoricalOwnershipConformance(
    private val retainsErasedValues: Boolean = false,
    private val createStore: suspend (String) -> IsDataStore,
) {
    private fun key(value: Int) = Key<HistoricalOwner>(ByteArray(16).also { it[15] = value.toByte() })

    suspend fun reversedRecordHistoriesPreserveUniqueOwnership() = withStore("ownership-reversed") { store ->
        val first = key(1)
        val second = key(2)
        store.add(second, 5uL, "second")
        store.deleted(second, 8uL, true)
        store.add(first, 1uL, "first")
        store.deleted(first, 4uL, true)
        for ((version, owner) in listOf(0uL to null, 2uL to first, 4uL to null, 5uL to second, 7uL to second, 8uL to null)) {
            store.assertOwner(version, owner)
        }
        store.assertOwner(null, null)
    }

    suspend fun equalVersionTransfersRetainAppliedOrder() = withStore("ownership-ties") { store ->
        val first = key(1)
        val second = key(2)
        store.add(first, 1uL, "first")
        store.deleted(first, 4uL, true)
        store.add(second, 4uL, "second")
        store.deleted(second, 6uL, true)
        store.deleted(first, 6uL, false)
        store.assertOwner(3uL, first)
        store.assertOwner(4uL, second)
        store.assertOwner(5uL, second)
        store.assertOwner(6uL, first)
        store.assertOwner(null, first)
    }

    suspend fun hardDeletedKeyReusePreservesHistoricalIncarnations() = withStore("ownership-incarnations") { store ->
        val reused = key(1)
        suspend fun editBody(revision: ULong, value: String, vararg additional: IsChange) {
            val write = store.processUpdate(UpdateResponse(HistoricalOwner,
                ChangeUpdate(reused, revision, 0, listOf(Change(HistoricalOwner.body.ref() with value)) + additional)))
            assertIs<ChangeSuccess<HistoricalOwner>>(assertIs<ChangeResponse<HistoricalOwner>>(write.result).statuses.single())
        }
        store.add(reused, 1uL, "before old edit")
        editBody(2uL, "old")
        editBody(3uL, "after old cutoff")
        store.processUpdate(UpdateResponse(HistoricalOwner, RemovalUpdate(reused, 4uL, HardDelete)))
        store.add(reused, 5uL, "before new edit")
        editBody(6uL, "new", ListChange(HistoricalOwner.items.ref().change(addValuesToEnd = listOf("included once"))))
        editBody(7uL, "new")
        editBody(10uL, "after new cutoff")
        store.assertOwner(2uL, reused.takeIf { retainsErasedValues })
        store.assertOwner(4uL, null)
        store.assertOwner(6uL, reused)
        val old = store.execute(HistoricalOwner.get(reused, toVersion = 2uL)).values
        if (retainsErasedValues) assertEquals("old", old.single().values { body })
        else assertEquals(emptyList(), old)
        assertEquals("new", store.execute(HistoricalOwner.get(reused, toVersion = 6uL)).values.single().values { body })

        val model = HistoricalOwner
        val chronological = store.execute(model.getUpdates(reused, fromVersion = 2uL, toVersion = 6uL, maxVersions = 8u))
        if (retainsErasedValues) {
            assertEquals(2uL, chronological.updates.filterIsInstance<ChangeUpdate<*>>().first().version)
        }
        val legacy = UpdatesResponse(model, chronological.updates, chronological.dataFetchType)
        val atCutoff = store.execute(model.get(reused, toVersion = 6uL)).values
        assertEquals(atCutoff, processUpdateResponse(legacy, emptyList()))
        assertEquals(listOf("included once"), atCutoff.single().values { items })
        val overlapping = store.execute(model.getUpdates(reused, fromVersion = 6uL, toVersion = 6uL, maxVersions = 8u))
        assertEquals(listOf(6uL), overlapping.updates.filterIsInstance<ChangeUpdate<*>>().map { it.version })
        assertEquals(atCutoff, processUpdateResponse(
            UpdatesResponse(model, overlapping.updates, overlapping.dataFetchType), atCutoff,
        ))

        val order = model.code.ref().ascending()
        val expectedLifetimes = listOf(
            Triple(2uL, 1uL.takeIf { retainsErasedValues }, 2uL),
            Triple(4uL, null, 0uL),
            Triple(6uL, 5uL, 6uL),
            Triple(7uL, 5uL, 7uL),
            Triple(9uL, 5uL, 7uL),
        )
        for ((version, creation, checkpoint) in expectedLifetimes) {
            for (select in listOf(model.graph { listOf(code) }, model.graph { emptyList() })) {
                val primary = store.execute(model.get(reused, toVersion = version, select = select)).values
                assertEquals(listOfNotNull(creation?.let { it to checkpoint }), primary.map { it.firstVersion to it.lastVersion })
                val indexed = store.execute(model.scan(order = order, toVersion = version, select = select))
                assertIs<FetchByIndexScan>(indexed.dataFetchType)
                assertEquals(primary, indexed.values)
                val opening = store.execute(model.getUpdates(
                    reused, toVersion = version, select = select, where = Equals(model.code.ref() with "shared"),
                ))
                assertEquals(primary, opening.orderedView?.values)
                val expectedCheckpoint = if (creation == null) 0uL else checkpoint
                assertEquals(expectedCheckpoint, assertIs<OrderedKeysUpdate<*>>(opening.updates.first()).version)
                assertEquals(expectedCheckpoint, opening.orderedView?.version)
                val scanUpdates = store.execute(model.scanUpdates(
                    order = order, toVersion = version, select = select, orderedKeys = listOf(reused),
                ))
                assertEquals(primary, scanUpdates.orderedView?.values)
                if (creation != null) {
                    assertEquals(expectedCheckpoint, assertIs<OrderedKeysUpdate<*>>(scanUpdates.updates.first()).version)
                }
            }
        }
        val afterFilter = store.execute(model.getUpdates(
            reused, fromVersion = 9uL, toVersion = 9uL, where = Equals(model.code.ref() with "missing"),
        ))
        val emptyHeader = assertIs<OrderedKeysUpdate<*>>(afterFilter.updates.first())
        assertEquals(emptyList(), emptyHeader.keys)
        assertEquals(8uL, emptyHeader.version)

        val departed = key(0)
        val outside = key(3)
        store.add(departed, 3uL, "removed", codeValue = "departed")
        store.processUpdate(UpdateResponse(model, RemovalUpdate(departed, 4uL, HardDelete)))
        val table = store.execute(model.scan(order = Order.ascending, toVersion = 9uL, limit = 1u, allowTableScan = true)).values
        assertEquals(listOf(reused), table.map { it.key })
        val merged = store.execute(model.scanUpdates(
            order = Order.ascending, fromVersion = 4uL, toVersion = 9uL, limit = 1u,
            orderedKeys = listOf(departed, outside),
        ))
        val mergedHeader = assertIs<OrderedKeysUpdate<*>>(merged.updates.first())
        if (store.keepUpdateHistoryIndex) assertEquals(emptyList(), mergedHeader.keys)
        assertEquals(7uL, mergedHeader.version)
        assertEquals(7uL, merged.orderedView?.version)
        assertEquals(table, processUpdateResponse(merged, emptyList()))
        val removals = merged.updates.filterIsInstance<RemovalUpdate<HistoricalOwner>>().associateBy { it.key }
        assertEquals(RemovalUpdate(departed, 4uL, HardDelete), removals[departed])
        assertEquals(RemovalUpdate(outside, 7uL, NotInRange), removals[outside])
    }

    suspend fun tiedHistorySurvivesAnInterruptedRestoreAndRetry() = withStore("ownership-replay-source") { source ->
        val first = key(1)
        val second = key(2)
        source.add(first, 10uL, "erased")
        source.processUpdate(UpdateResponse(HistoricalOwner, RemovalUpdate(first, 20uL, HardDelete)))
        source.add(first, 30uL, "current lifetime")
        val codeReference = HistoricalOwner.code.ref()
        val values = HistoricalOwner.create { code with "shared"; body with "new owner" }
        val transaction = source.executeAtomic(AtomicRequest("history-ownership-transfer",
            HistoricalOwner.change(first.change(Change(codeReference with "released"))),
            HistoricalOwner.add(second to values),
        ))
        assertEquals(AtomicStatus.Committed, transaction.status)
        val transfer = source.execute(HistoricalOwner.get(second)).values.single().lastVersion
        assertEquals(transfer, source.execute(HistoricalOwner.get(first)).values.single().lastVersion)

        suspend fun readPages(store: IsDataStore): List<Pair<ULong, Key<HistoricalOwner>>> {
            val request = HistoricalOwner.scanUpdateHistory(limit = 1u)
            val observed = mutableListOf<Pair<ULong, Key<HistoricalOwner>>>()
            var page = store.execute(request)
            while (true) {
                val event = page.updates.single()
                val owner = when (event) {
                    is ChangeUpdate -> event.key
                    is AdditionUpdate -> event.key
                    is RemovalUpdate -> event.key
                    else -> error("Unexpected history event: $event")
                }
                observed += event.version to owner
                val cursor = page.nextCursor ?: return observed
                check(observed.size < 5) { "Unexpected history continuation" }
                page = store.execute(request.copy(cursor = cursor))
            }
        }

        val retained = listOf(transfer to first, transfer to second, 30uL to first)
        assertEquals(retained + (20uL to first), readPages(source))
        val archive = SerializedBackup(source)
        source.backup(archive, snapshotVersion = transfer + 1uL, batchSize = 1u)
        withStore("ownership-replay-target") { target ->
            val versioned = assertIs<VersionedRestoreDataStore>(target)
            val interrupted = object : IsDataStore by target, VersionedRestoreDataStore by versioned {
                override suspend fun restoreVersion(request: RestoreVersionRequest) {
                    versioned.restoreVersion(request)
                    throw InterruptedHistoryRestore()
                }
            }
            assertFailsWith<InterruptedHistoryRestore> { interrupted.restore(archive) }
            assertEquals(listOf(30uL to first), readPages(target))
            target.assertOwner(null, first)

            assertEquals(2uL, target.restore(archive, requireEmpty = false).records)
            assertEquals(retained, readPages(target))
            target.assertOwner(30uL, first)
            target.assertOwner(transfer, second)
        }
    }

    private class InterruptedHistoryRestore : Exception()

    private suspend fun IsDataStore.add(key: Key<HistoricalOwner>, version: ULong, body: String, codeValue: String = "shared") {
        val result = processUpdate(UpdateResponse(HistoricalOwner, AdditionUpdate(key, version, version, 0, false,
            HistoricalOwner.create { code with codeValue; HistoricalOwner.body with body })))
        assertIs<AddSuccess<HistoricalOwner>>(assertIs<AddResponse<HistoricalOwner>>(result.result).statuses.single())
    }

    private suspend fun IsDataStore.deleted(key: Key<HistoricalOwner>, version: ULong, deleted: Boolean) {
        val result = processUpdate(UpdateResponse(HistoricalOwner,
            ChangeUpdate(key, version, 0, listOf(ObjectSoftDeleteChange(deleted)))))
        assertIs<ChangeSuccess<HistoricalOwner>>(assertIs<ChangeResponse<HistoricalOwner>>(result.result).statuses.single())
    }

    private suspend fun IsDataStore.assertOwner(version: ULong?, expected: Key<HistoricalOwner>?) {
        val response = execute(HistoricalOwner.scan(
            where = Equals(HistoricalOwner.code.ref() with "shared"), toVersion = version, limit = 2u,
        ))
        assertIs<FetchByUniqueKey>(response.dataFetchType)
        assertEquals(listOfNotNull(expected), response.values.map { it.key }, "unique ownership at $version")
        if (expected != null) assertEquals(expected, execute(HistoricalOwner.get(expected, toVersion = version)).values.single().key)
    }

    private suspend fun withStore(name: String, block: suspend (IsDataStore) -> Unit) {
        val store = createStore(name)
        try { block(store) } finally { store.close() }
    }
}
