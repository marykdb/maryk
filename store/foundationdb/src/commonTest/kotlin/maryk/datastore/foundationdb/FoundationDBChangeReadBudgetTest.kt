package maryk.datastore.foundationdb

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.change
import maryk.core.query.filters.FilterType
import maryk.core.query.filters.IsFilter
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.encryption.AesGcmHmacSha256EncryptionProvider
import maryk.datastore.shared.backup
import maryk.datastore.shared.readCompleteRecordHistory
import maryk.datastore.shared.readCompleteRecordHistoryWithinByteLimit
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private object ChangeBudgetRecord : RootDataModel<ChangeBudgetRecord>(minimumKeyScanByteRange = 0u) {
    val label by string(1u)
    val payload by string(2u)
}

private object ChangeBudgetCollectionRecord : RootDataModel<ChangeBudgetCollectionRecord>(minimumKeyScanByteRange = 0u) {
    val label by string(1u)
    val payload by list(2u, valueDefinition = StringDefinition())
}

private object HistoricalProjectionBudgetRecord : RootDataModel<HistoricalProjectionBudgetRecord>(minimumKeyScanByteRange = 0u) {
    val code by string(1u)
    val payload by string(2u, required = false)
    val tags by list(3u, valueDefinition = StringDefinition())
    val notes by map(4u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
}

private object HistoryMergeBudgetRecord : RootDataModel<HistoryMergeBudgetRecord>() {
    val code by string(1u, unique = true)
    val payload by string(2u)
}

class FoundationDBChangeReadBudgetTest {
    @Test fun completeHistoryKeepsItsOverlapWhenAPageExceedsTheReadBudget() = runBlocking<Unit> {
        val model = ChangeBudgetRecord
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "complete-history-budget", Uuid.random().toString()),
            dataModelsById = mapOf(1u to model), keepAllVersions = true,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = 70_000, maxRequestReadBytes = 110_000),
        )
        try {
            val texts = List(12) { "$it " + "history row ".repeat(1700) }
            val added = assertIs<AddSuccess<ChangeBudgetRecord>>(store.execute(model.add(model.create {
                label with "paged"
                payload with texts.first()
            })).statuses.single())
            val payload = model.payload.ref()
            val versions = listOf(added.version) + texts.drop(1).map { text ->
                assertIs<ChangeSuccess<ChangeBudgetRecord>>(store.execute(model.change(
                    added.key.change(Change(payload with text)),
                )).statuses.single()).version
            }
            assertFailsWith<FoundationDBReadLimitExceededException> {
                store.execute(model.getChanges(added.key, maxVersions = 4u))
            }
            val bounded = store.readCompleteRecordHistoryWithinByteLimit(model, added.key, 1024 * 1024)
            val unbounded = store.readCompleteRecordHistory(model, added.key)
            val archive = AtomicRestoreBackup()
            store.backup(archive, snapshotVersion = versions.last() + 1uL)
            val records = buildList { archive.read { addAll(it.records) } }
            val history = requireNotNull(bounded)
            assertEquals(versions, history.changes.map { it.version })
            assertEquals(texts, history.changes.map { revision ->
                revision.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }
                    .single { it.reference == payload }.value
            })
            assertEquals(history, unbounded)
            assertEquals(listOf(history), records)
        } finally {
            store.close()
        }
    }

    @Test fun historyMergeReadsOnlyPotentialUniqueRootsOnTheTarget() = runBlocking<Unit> {
        val model = HistoryMergeBudgetRecord
        val targetPath = listOf("maryk", "history-merge-budget", Uuid.random().toString())
        suspend fun open(path: List<String>, budget: Long): FoundationDBDataStore = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to model), keepAllVersions = true,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = budget, maxRequestReadBytes = 64 * 1024),
        )
        val targetSeed = open(targetPath, 64 * 1024)
        val retained = try {
            val added = assertIs<AddSuccess<HistoryMergeBudgetRecord>>(targetSeed.execute(model.add(model.create {
                code with "retained"
                payload with "x".repeat(6_000)
            })).statuses.single())
            repeat(4) {
                assertIs<ChangeSuccess<HistoryMergeBudgetRecord>>(targetSeed.execute(model.change(
                    added.key.change(Change(model.payload.ref() with ("$it " + "y".repeat(6_000)))),
                )).statuses.single())
            }
            added
        } finally {
            targetSeed.close()
        }

        val source = open(targetPath.dropLast(1) + Uuid.random().toString(), 64 * 1024)
        val archive = AtomicRestoreBackup()
        val incoming = try {
            val added = assertIs<AddSuccess<HistoryMergeBudgetRecord>>(source.execute(model.add(model.create {
                code with "imported"
                payload with "small"
            })).statuses.single())
            source.backup(archive, snapshotVersion = added.version + 1uL)
            added
        } finally {
            source.close()
        }
        val target = open(targetPath, 2048)
        try {
            assertFailsWith<FoundationDBReadLimitExceededException> { target.execute(model.get(retained.key)) }
            assertEquals(1uL, target.restore(archive, requireEmpty = false).records)
            assertEquals("small", target.execute(model.get(incoming.key)).values.single().values { payload })
            val codeOnly = model.graph { listOf(code) }
            assertEquals("retained", target.execute(model.get(retained.key, select = codeOnly)).values.single().values { code })
        } finally {
            target.close()
        }
    }

    @Test fun historicalBatchFallbackOnlyChargesTheReturnedSnapshot() = runBlocking<Unit> {
        val model = HistoricalProjectionBudgetRecord
        val path = listOf("maryk", "historical-batch-budget", Uuid.random().toString())
        suspend fun open(budget: Long) = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to model), keepAllVersions = true,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = budget, maxRequestReadBytes = budget),
        )
        val writer = open(64 * 1024)
        val (first, second) = try {
            suspend fun addRow(name: String, text: String) = assertIs<AddSuccess<HistoricalProjectionBudgetRecord>>(
                writer.execute(model.add(model.create {
                    code with name
                    payload with text
                    tags with listOf(name)
                    notes with mapOf("name" to name)
                })).statuses.single(),
            )
            val first = addRow("first", "a".repeat(750))
            val second = addRow("second", "short")
            assertIs<ChangeSuccess<HistoricalProjectionBudgetRecord>>(writer.execute(model.change(
                second.key.change(Change(model.payload.ref() with "b".repeat(1100))),
            )).statuses.single())
            first to second
        } finally {
            writer.close()
        }

        val reader = open(2048)
        try {
            val firstSnapshot = reader.execute(model.get(first.key, toVersion = second.version)).values.single()
            val secondSnapshot = reader.execute(model.get(second.key, toVersion = second.version)).values.single()
            val batch = reader.execute(model.get(first.key, second.key, toVersion = second.version)).values
            assertEquals(listOf(firstSnapshot, secondSnapshot), batch)
            assertEquals("short", batch[1].values { payload })
            assertEquals(second.version, batch[1].lastVersion)
        } finally {
            reader.close()
        }
    }

    @Test fun failedReadPreparationCompletesTheRequest() = runBlocking<Unit> {
        val model = ChangeBudgetRecord
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "failed-read-preparation", Uuid.random().toString()),
            dataModelsById = mapOf(1u to model),
            maxConcurrentReads = 1,
        )
        try {
            val added = assertIs<AddSuccess<ChangeBudgetRecord>>(store.execute(model.add(model.create {
                label with "stable"
                payload with "payload"
            })).statuses.single())
            val failure = IllegalStateException("Cannot resolve filter dependencies")
            val visits = atomic(0)
            val failingFilter = object : IsFilter {
                override val filterType = FilterType.Equals

                override fun singleReference(
                    predicate: (IsPropertyReference<*, *, *>) -> Boolean,
                ): IsPropertyReference<*, *, *>? {
                    // Submission validates the filter before the worker discovers its dependencies.
                    if (visits.getAndIncrement() > 0) throw failure
                    return null
                }
            }

            withTimeout(5.seconds) {
                val returned = assertFailsWith<IllegalStateException> {
                    store.execute(model.get(added.key, where = failingFilter))
                }
                assertEquals(failure.message, returned.message)
                assertEquals("stable", store.execute(model.get(added.key)).values.single().values { label })
            }
        } finally {
            store.close()
        }
    }

    @Test fun incrementalHistoryBudgetsOnlyRequestedChangeVersions() = runBlocking<Unit> {
        val model = HistoricalProjectionBudgetRecord
        val path = listOf("maryk", "incremental-change-budget", Uuid.random().toString())
        suspend fun openChangeStore(recordBudget: Long) = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = false,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = recordBudget, maxRequestReadBytes = 64 * 1024),
        )
        val writer = openChangeStore(64 * 1024)
        val (added, versions) = try {
            val added = assertIs<AddSuccess<HistoricalProjectionBudgetRecord>>(writer.execute(model.add(model.create {
                code with "stable"
                payload with "initial"
                tags with listOf("initial")
                notes with mapOf("initial" to "value")
            })).statuses.single())
            suspend fun change(change: Change) = assertIs<ChangeSuccess<HistoricalProjectionBudgetRecord>>(
                writer.execute(model.change(added.key.change(change))).statuses.single(),
            ).version
            repeat(12) {
                val large = "$it " + "x".repeat(700)
                change(Change(model.payload.ref() with large, model.tags.ref() with listOf(large)))
            }
            change(Change(model.payload.ref() with "y".repeat(2500)))
            val replaced = change(Change(model.tags.ref() with listOf("replaced")))
            val latestList = change(Change(model.tags.ref() with listOf("latest")))
            val removed = change(Change(model.payload.ref() with null))
            added to listOf(replaced, latestList, removed)
        } finally {
            writer.close()
        }
        val reader = openChangeStore(2048)
        try {
            val (replaced, latestList, removed) = versions
            val latest = reader.execute(model.getChanges(added.key, fromVersion = removed)).changes.single()
            assertEquals(removed, latest.changes.single().version)
            assertEquals(listOf(Change(model.payload.ref() with null)), latest.changes.single().changes)
            assertEquals(latest, reader.execute(model.scanChanges(fromVersion = removed, limit = 1u)).changes.single())

            val bounded = reader.execute(model.getChanges(
                added.key, fromVersion = latestList, toVersion = removed, maxVersions = 2u,
            )).changes.single().changes
            assertEquals(listOf(latestList, removed), bounded.map { it.version })
            assertEquals(listOf(Change(model.tags.ref() with listOf("latest"))), bounded.first().changes)
            assertEquals(latest.changes.single(), bounded.last())
            val capped = reader.execute(model.getChanges(
                added.key, fromVersion = added.version + 1uL, toVersion = removed, maxVersions = 2u,
                select = model.graph { listOf(tags) },
            )).changes.single().changes
            assertEquals(listOf(replaced, latestList), capped.map { it.version })

            val selectedScalar = model.graph { listOf(payload) }
            assertEquals(emptyList(), reader.execute(model.getChanges(
                added.key, fromVersion = replaced, toVersion = replaced, select = selectedScalar,
            )).changes)
            assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(model.getChanges(
                    added.key, fromVersion = added.version + 1uL, toVersion = replaced, select = selectedScalar,
                ))
            }
            val creation = reader.execute(model.getChanges(
                added.key, fromVersion = added.version, toVersion = added.version, maxVersions = 2u,
            )).changes.single().changes.single()
            assertEquals(added.version, creation.version)
            assertEquals(ObjectCreate, creation.changes.first())
        } finally {
            reader.close()
        }
    }

    @Test fun projectedSnapshotsBudgetOnlyVisibleSelectedPayloads() = runBlocking<Unit> {
        val model = HistoricalProjectionBudgetRecord
        val path = listOf("maryk", "projected-snapshot-budget", Uuid.random().toString())
        suspend fun openProjectionStore(recordBudget: Long) = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = false,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = recordBudget, maxRequestReadBytes = 64 * 1024),
        )
        val writer = openProjectionStore(64 * 1024)
        val (added, cutoff, largePayload) = try {
            val added = assertIs<AddSuccess<HistoricalProjectionBudgetRecord>>(writer.execute(model.add(model.create {
                code with "stable"
                payload with "initial"
                tags with listOf("one", "two")
                notes with mapOf("first" to "one", "second" to "two")
            })).statuses.single())
            suspend fun writePayload(value: String) = assertIs<ChangeSuccess<HistoricalProjectionBudgetRecord>>(
                writer.execute(model.change(added.key.change(Change(model.payload.ref() with value)))).statuses.single(),
            ).version
            var cutoff = added.version
            repeat(12) { cutoff = writePayload("$it " + "x".repeat(700)) }
            val largePayload = writePayload("y".repeat(2500))
            writePayload("short final payload")
            Triple(added, cutoff, largePayload)
        } finally {
            writer.close()
        }
        val reader = openProjectionStore(2048)
        try {
            val select = model.graph { listOf(code, tags, notes) }
            val get = reader.execute(model.get(added.key, select = select, toVersion = cutoff)).values.single()
            val scan = reader.execute(model.scan(select = select, toVersion = cutoff, limit = 1u)).values.single()
            assertEquals(get, scan)
            assertEquals("stable", get.values { code })
            assertEquals(listOf("one", "two"), get.values { tags })
            assertEquals(mapOf("first" to "one", "second" to "two"), get.values { notes })
            assertEquals(null, get.values { payload })
            assertEquals(added.version, get.firstVersion)
            assertEquals(cutoff, get.lastVersion)
            val latestPayload = reader.execute(model.get(
                added.key, select = model.graph { listOf(payload) }, toVersion = cutoff,
            )).values.single()
            assertEquals("11 " + "x".repeat(700), latestPayload.values { payload })

            val complete = reader.execute(model.get(added.key, toVersion = cutoff)).values.single()
            assertEquals(complete, reader.execute(model.scan(toVersion = cutoff, limit = 1u)).values.single())
            assertEquals(latestPayload.values { payload }, complete.values { payload })
            assertEquals(get.values { tags }, complete.values { tags })
            assertEquals(get.values { notes }, complete.values { notes })
            assertEquals(cutoff, complete.lastVersion)
            assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(model.get(added.key, select = model.graph { listOf(payload) }, toVersion = largePayload))
            }
            assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(model.get(added.key, toVersion = largePayload))
            }
            val deleted = assertIs<DeleteSuccess<HistoricalProjectionBudgetRecord>>(
                reader.execute(model.delete(added.key)).statuses.single(),
            ).version
            val metadata = reader.execute(model.get(
                added.key, select = model.graph { emptyList() }, toVersion = deleted, filterSoftDeleted = false,
            )).values.single()
            assertEquals(null, metadata.values { code })
            assertEquals(true, metadata.isDeleted)
            assertEquals(deleted, metadata.lastVersion)
        } finally {
            reader.close()
        }
    }

    @Test fun currentAndHistoricChangesRespectRecordBudgets() = runBlocking<Unit> {
        val path = listOf("maryk", "change-record-budget", Uuid.random().toString())
        val writer = open(path)
        val added = try {
            assertIs<AddSuccess<ChangeBudgetRecord>>(writer.execute(ChangeBudgetRecord.add(
                ChangeBudgetRecord.create { label with "small"; payload with "x".repeat(2048) },
            )).statuses.single())
        } finally { writer.close() }
        val reader = open(path, 512, 8192)
        try {
            for (historic in listOf(false, true)) {
                val version = added.version.takeIf { historic }
                assertFailsWith<FoundationDBReadLimitExceededException> {
                    reader.execute(ChangeBudgetRecord.getChanges(added.key, toVersion = version))
                }
                assertFailsWith<FoundationDBReadLimitExceededException> {
                    reader.execute(ChangeBudgetRecord.scanChanges(toVersion = version))
                }
                assertFailsWith<FoundationDBReadLimitExceededException> {
                    reader.execute(ChangeBudgetRecord.getUpdates(added.key, toVersion = version))
                }
                assertFailsWith<FoundationDBReadLimitExceededException> {
                    reader.execute(ChangeBudgetRecord.scanUpdates(toVersion = version))
                }
                assertFailsWith<FoundationDBReadLimitExceededException> {
                    reader.execute(ChangeBudgetRecord.scanUpdateHistory(toVersion = version))
                }
            }
        } finally { reader.close() }
    }

    @Test fun requestsShareTheBudgetAcrossRecords() = runBlocking<Unit> {
        val path = listOf("maryk", "change-request-budget", Uuid.random().toString())
        val writer = open(path)
        val keys = try {
            writer.execute(ChangeBudgetRecord.add(*Array(3) {
                ChangeBudgetRecord.create { label with "small"; payload with "x".repeat(1800) }
            })).statuses.map { assertIs<AddSuccess<ChangeBudgetRecord>>(it).key }
        } finally { writer.close() }
        val reader = open(path, 4096, 5000)
        try {
            assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(ChangeBudgetRecord.getChanges(*keys.toTypedArray()))
            }
            assertFailsWith<FoundationDBReadLimitExceededException> { reader.execute(ChangeBudgetRecord.scanChanges()) }
            assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(ChangeBudgetRecord.getUpdates(*keys.toTypedArray()))
            }
            assertFailsWith<FoundationDBReadLimitExceededException> { reader.execute(ChangeBudgetRecord.scanUpdates()) }
            assertFailsWith<FoundationDBReadLimitExceededException> { reader.execute(ChangeBudgetRecord.scanUpdateHistory()) }
        } finally { reader.close() }
    }

    @Test fun versionBoundsAndProjectionRemainCorrectAndRawHistoryIsCharged() = runBlocking<Unit> {
        val path = listOf("maryk", "change-history-budget", Uuid.random().toString())
        val writer = open(path)
        val added = assertIs<AddSuccess<ChangeBudgetRecord>>(writer.execute(ChangeBudgetRecord.add(
            ChangeBudgetRecord.create { label with "small"; payload with "a".repeat(600) },
        )).statuses.single())
        val middle = assertIs<ChangeSuccess<ChangeBudgetRecord>>(writer.execute(ChangeBudgetRecord.change(
            added.key.change(Change(ChangeBudgetRecord.ref { payload } with "b".repeat(600))),
        )).statuses.single()).version
        val last = assertIs<ChangeSuccess<ChangeBudgetRecord>>(writer.execute(ChangeBudgetRecord.change(
            added.key.change(Change(ChangeBudgetRecord.ref { payload } with "c".repeat(600))),
        )).statuses.single()).version
        try {
            val result = writer.execute(ChangeBudgetRecord.getChanges(added.key,
                select = ChangeBudgetRecord.graph { listOf(payload) },
                fromVersion = middle, toVersion = last, maxVersions = 2u,
            )).changes.single()
            assertEquals(listOf(middle, last), result.changes.map { it.version })
            assertEquals(listOf(middle), writer.execute(ChangeBudgetRecord.getChanges(added.key,
                fromVersion = middle, toVersion = middle, maxVersions = 2u,
            )).changes.single().changes.map { it.version })
            assertEquals(0, writer.execute(ChangeBudgetRecord.getChanges(added.key,
                select = ChangeBudgetRecord.graph { listOf(label) }, fromVersion = middle,
                toVersion = last, maxVersions = 2u,
            )).changes.size)
        } finally { writer.close() }
        val reader = open(path, 1024, 8192)
        try {
            // A prepared scalar projection does not fetch the unselected payload history.
            assertEquals(0, reader.execute(ChangeBudgetRecord.getChanges(added.key,
                select = ChangeBudgetRecord.graph { listOf(label) }, fromVersion = middle,
                toVersion = last, maxVersions = 1u,
            )).changes.size)
            // Both selected payload revisions must still be charged to this record.
            assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(ChangeBudgetRecord.getChanges(added.key,
                    select = ChangeBudgetRecord.graph { listOf(payload) }, fromVersion = middle,
                    toVersion = last, maxVersions = 2u,
                ))
            }
        } finally { reader.close() }
    }

    @Test fun reconstructedCollectionsShareTheLogicalRecordBudget() = runBlocking<Unit> {
        val path = listOf("maryk", "change-collection-budget", Uuid.random().toString())
        val writer = FoundationDBDataStore.open(directoryPath = path,
            dataModelsById = mapOf(1u to ChangeBudgetCollectionRecord), keepAllVersions = true,
        )
        val added = try {
            assertIs<AddSuccess<ChangeBudgetCollectionRecord>>(writer.execute(ChangeBudgetCollectionRecord.add(
                ChangeBudgetCollectionRecord.create { label with "small"; payload with listOf("x".repeat(512)) },
            )).statuses.single())
        } finally { writer.close() }
        val reader = FoundationDBDataStore.open(directoryPath = path,
            dataModelsById = mapOf(1u to ChangeBudgetCollectionRecord), keepAllVersions = true,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = 1024, maxRequestReadBytes = 8192),
        )
        try {
            // The raw record fits; including a reconstruction of its collection does not.
            assertEquals(1, reader.execute(ChangeBudgetCollectionRecord.getChanges(added.key,
                select = ChangeBudgetCollectionRecord.graph { listOf(label) },
            )).changes.size)
            val failure = assertFailsWith<FoundationDBReadLimitExceededException> {
                reader.execute(ChangeBudgetCollectionRecord.getChanges(added.key))
            }
            assertEquals(1024L, failure.limitBytes)
        } finally { reader.close() }
    }

    @Test fun projectedHistoryReadsOnlyTheRequestedRevisions() = runBlocking<Unit> {
        val path = listOf("maryk", "bounded-projected-history", Uuid.random().toString())
        val store = open(path, 1024, 8192)
        try {
            val large = "x".repeat(2048)
            val added = assertIs<AddSuccess<ChangeBudgetRecord>>(store.execute(ChangeBudgetRecord.add(
                ChangeBudgetRecord.create { label with large; payload with large },
            )).statuses.single())
            suspend fun changeLabel(value: String) = assertIs<ChangeSuccess<ChangeBudgetRecord>>(store.execute(
                ChangeBudgetRecord.change(added.key.change(Change(ChangeBudgetRecord.label.ref() with value)))
            ).statuses.single()).version
            val first = changeLabel("one")
            val second = changeLabel("two")
            changeLabel(large)

            val select = ChangeBudgetRecord.graph { listOf(label) }
            suspend fun versions(from: ULong, count: UInt) = store.execute(ChangeBudgetRecord.getChanges(
                added.key, select = select, fromVersion = from, toVersion = second, maxVersions = count,
            )).changes.single().changes.map { it.version }

            // The creation marker is independent of the number of revisions per property.
            assertEquals(listOf(added.version, first, second), versions(0uL, 2u))
            assertEquals(listOf(first, second), versions(first, 3u))
            assertEquals(listOf(second), versions(second, 2u))
            val duplicateSelect = ChangeBudgetRecord.graph { listOf(label, label) }
            assertEquals(listOf(first, second), store.execute(ChangeBudgetRecord.getChanges(
                added.key, select = duplicateSelect, fromVersion = first, toVersion = second, maxVersions = 2u,
            )).changes.single().changes.map { it.version })

            val deleted = assertIs<DeleteSuccess<ChangeBudgetRecord>>(store.execute(ChangeBudgetRecord.delete(added.key)).statuses.single())
            val deletion = store.execute(ChangeBudgetRecord.getChanges(
                added.key, select = select, fromVersion = deleted.version, maxVersions = 2u, filterSoftDeleted = false,
            )).changes.single().changes.single()
            assertEquals(deleted.version, deletion.version)
            assertEquals(listOf(ObjectSoftDeleteChange(true)), deletion.changes)
        } finally { store.close() }
    }

    @Test fun encryptedScanChangesRetainCurrentAndHistoricValues() = runBlocking<Unit> {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "change-encryption", Uuid.random().toString()),
            dataModelsById = mapOf(901u to SensitiveRecord), keepAllVersions = true,
            fieldEncryptionProvider = AesGcmHmacSha256EncryptionProvider(ByteArray(32) { 5 }, ByteArray(32) { 6 }),
        )
        try {
            val added = assertIs<AddSuccess<SensitiveRecord>>(store.execute(SensitiveRecord.add(
                SensitiveRecord(Bytes(ByteArray(16) { 1 }), "record", "before"),
            )).statuses.single())
            store.execute(SensitiveRecord.change(added.key.change(Change(SensitiveRecord.ref { secret } with "after"))))
            for (version in listOf(null, added.version)) {
                val get = store.execute(SensitiveRecord.getChanges(added.key, toVersion = version)).changes
                val scan = store.execute(SensitiveRecord.scanChanges(toVersion = version)).changes
                assertEquals(get, scan)
                // Update requests share the same change decoder, including historic scans.
                store.execute(SensitiveRecord.scanUpdates(toVersion = version))
            }
        } finally { store.close() }
    }

    private suspend fun open(path: List<String>, record: Long = 16 * 1024 * 1024, request: Long = 32 * 1024 * 1024) =
        FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to ChangeBudgetRecord),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
            transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(maxRecordReadBytes = record, maxRequestReadBytes = request),
        )
}
