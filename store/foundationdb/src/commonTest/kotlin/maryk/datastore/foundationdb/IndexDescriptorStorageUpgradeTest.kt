package maryk.datastore.foundationdb

import maryk.datastore.shared.TypeIndicator
import maryk.datastore.test.MissingUniqueIndexRecord
import maryk.datastore.test.assertUniqueScanRecoversMissingEntry
import maryk.datastore.test.legacyFloatBytes
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.requests.scan
import maryk.core.query.orders.ascending
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import kotlin.random.Random
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.StorageException
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.toReversedVersionBytes
import maryk.core.clock.HLC
import maryk.core.properties.types.Bytes
import maryk.datastore.test.assertUnexpectedCurrentIndexRepair
import maryk.datastore.test.assertStartupIndexRebuildChecksRetainedPrimaryData
import maryk.datastore.test.assertUnexpectedHistoricalIndexRepair
import maryk.foundationdb.Range
import kotlinx.coroutines.test.runTest
import maryk.core.definitions.Definitions
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationException
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.foundationdb.model.encodeModelDefinition
import maryk.datastore.foundationdb.model.FoundationDBSchemaState
import maryk.datastore.foundationdb.model.modelDefinitionKey
import maryk.datastore.foundationdb.model.modelVersionKey
import maryk.datastore.foundationdb.model.readModelSchemaState
import maryk.datastore.foundationdb.model.sourceSchemaStorageFormatKey
import maryk.datastore.test.assertStandaloneSplitIndexMigration
import maryk.datastore.test.assertCollectionKeyIndexCoverageUpgrade
import maryk.datastore.test.assertOnlineSecondaryIndexRepair
import maryk.datastore.test.assertHistoricalIndexRemovalRepair
import maryk.datastore.test.assertIndexRepairPreservesHistoryWithMissingCurrentKey
import maryk.datastore.test.assertHistoryBackupRefusesMissingPrimaryCoverage
import maryk.datastore.test.assertRestoreRefusesAnIncompleteTargetDirectory
import maryk.datastore.test.RestoreTargetEvidence
import maryk.datastore.test.RestoreTargetEvidence.CurrentAndHistory
import maryk.datastore.test.RestoreTargetEvidence.CurrentOnly
import maryk.datastore.test.RestoreTargetEvidence.HistoryOnly
import maryk.lib.extensions.compare.nextByteInSameLength
import maryk.datastore.test.assertHistoricalIndexRepairAfterHiddenMove
import maryk.datastore.test.assertMalformedHistoryMarkersDoNotSettleIndexMembership
import maryk.datastore.test.assertSecondaryIndexMigration
import maryk.datastore.test.assertIndexBackfillAcrossSchemaChanges
import maryk.datastore.test.assertInterruptedIndexRemoval
import maryk.datastore.test.assertSecondaryIndexAddedWithoutHistoryMode
import maryk.datastore.test.assertRetiredIndexRowsAreRemoved
import maryk.json.JsonReader
import maryk.json.JsonWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private object DescriptorUpgradeLeaf : DataModel<DescriptorUpgradeLeaf>() {
    val n by number(1u, type = SInt32)
}

private object DescriptorUpgradeRecord : RootDataModel<DescriptorUpgradeRecord>(indexes = {
    listOf(DescriptorUpgradeRecord.indexedNumber as IsIndexable)
}) {
    val items by map(1u, keyDefinition = NumberDefinition(type = Float64), valueDefinition = EmbeddedValuesDefinition(dataModel = { DescriptorUpgradeLeaf }))
    val indexedNumber get() = ref { items at -1.0 }.getEmbedded("n", null)
}

private object LongerCompoundIndex : RootDataModel<LongerCompoundIndex>(name = "CompoundIndexRecord", indexes = {
    listOf(Multiple(LongerCompoundIndex.a.ref(), LongerCompoundIndex.b.ref(), LongerCompoundIndex.c.ref()))
}) {
    val a by string(1u)
    val b by string(2u)
    val c by string(3u)
}

private object BothCompoundIndexes : RootDataModel<BothCompoundIndexes>(name = "CompoundIndexRecord", version = Version(1, 1), indexes = {
    listOf(
        Multiple(BothCompoundIndexes.a.ref(), BothCompoundIndexes.b.ref()),
        Multiple(BothCompoundIndexes.a.ref(), BothCompoundIndexes.b.ref(), BothCompoundIndexes.c.ref()),
    )
}) {
    val a by string(1u)
    val b by string(2u)
    val c by string(3u)
}

private fun ByteArray.replacePrefix(current: ByteArray, released: ByteArray): ByteArray =
    if (size >= current.size && current.indices.all { this[it] == current[it] }) released + copyOfRange(current.size, size) else this

class IndexDescriptorStorageUpgradeTest {
    @Test
    fun uniqueScansCanRecoverMissingEntriesFromPrimaryTable() = runTest {
        val path = listOf("maryk", "test", "missing-unique-index", Random.nextLong().toString())
        val store = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to MissingUniqueIndexRecord), keepAllVersions = true)
        try {
            val dirs = store.getTableDirs(1u) as HistoricTableDirectories
            assertUniqueScanRecoversMissingEntry(store) { version ->
                val reference = MissingUniqueIndexRecord.ref { name }.toStorageByteArray()
                val value = MissingUniqueIndexRecord.name.definition.toStorageBytes("retained", TypeIndicator.NoTypeIndicator.byte)
                store.runTransaction(1u) {
                    it.clear(packKey(dirs.uniquePrefix, reference, value))
                    it.clear(packKey(dirs.historicUniquePrefix, encodeZeroFreeUsing01(reference + value), byteArrayOf(0), version.toReversedVersionBytes()))
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun startupRebuildChecksRetainedPrimaryBeforeClearingIndexes() = runTest { checkStartupPrimaryMetadata(history = true) }

    @Test
    fun currentOnlyStartupRebuildChecksPrimaryBeforeClearingIndexes() = runTest { checkStartupPrimaryMetadata(history = false) }

    private suspend fun checkStartupPrimaryMetadata(history: Boolean) {
        val directory = listOf("maryk", "startup-index-missing-primary-${Random.nextInt()}")
        var indexPrefix: ByteArray? = null
        assertStartupIndexRebuildChecksRetainedPrimaryData(
            history = history,
            open = { model ->
                FoundationDBDataStore.open(directoryPath = directory, keepAllVersions = history, dataModelsById = mapOf(1u to model))
            },
            revokeCoverageAndRemoveCurrentKey = { store, key ->
                val dirs = store.getTableDirs(1u)
                indexPrefix = (dirs as? HistoricTableDirectories)?.historicIndexPrefix ?: dirs.indexPrefix
                store.runTransaction {
                    it.clear(packKey(dirs.keysPrefix, key))
                    it.clear(packKey(dirs.modelPrefix, "maryk.storage/secondary-index-coverage".encodeToByteArray()))
                }
            },
            readIndexRows = {
                val db = openFoundationDatabase(null)
                try {
                    db.run { tr ->
                        tr.getRange(Range.startsWith(checkNotNull(indexPrefix))).asList().awaitResult()
                            .map { Bytes(it.key) to Bytes(it.value) }
                    }
                } finally {
                    db.close()
                }
            },
        )
    }

    @Test
    fun verificationDetectsUnexpectedHistoricalEntries() = runTest {
        val directory = listOf("maryk", "unexpected-historic-index-${Random.nextInt()}")
        assertUnexpectedHistoricalIndexRepair(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            injectMarkers = { store, sources, version ->
                val prefix = (store.getTableDirs(1u) as HistoricTableDirectories).historicIndexPrefix
                val sourceVersions = sources.map { it.toReversedVersionBytes() }
                store.runTransaction { transaction ->
                    val entries = transaction.getRange(Range.startsWith(prefix)).asList().awaitResult().mapNotNull { row ->
                        val suffix = row.key.copyOfRange(row.key.size - ULong.SIZE_BYTES, row.key.size)
                        val source = sourceVersions.indexOfFirst { it.contentEquals(suffix) }
                        if (source < 0) null else source to row.key.copyOf(row.key.size - ULong.SIZE_BYTES)
                    }
                    assertEquals(2, entries.size)
                    for ((source, qualifier) in entries) {
                        val marker = if (source == 0) byteArrayOf() else byteArrayOf(1)
                        transaction.set(qualifier + version.toReversedVersionBytes(), marker)
                    }
                }
            },
        )
    }

    @Test
    fun verificationDetectsUnexpectedCurrentEntries() = runTest {
        val directory = listOf("maryk", "unexpected-current-index-${Random.nextInt()}")
        assertUnexpectedCurrentIndexRepair(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            addStaleEntry = { store, ref, stale, replaced, _, version ->
                val prefix = store.getTableDirs(1u).indexPrefix
                store.runTransaction { transaction ->
                    if (replaced != null) transaction.clear(packKey(prefix, ref, replaced))
                    transaction.set(packKey(prefix, ref, stale), HLC.toStorageBytes(HLC(version)))
                }
            },
        )
    }

    @Test
    fun malformedMarkersDoNotSettleHistoricalIndexMembership() = runTest {
        val directory = listOf("maryk", "malformed-index-markers-${Random.nextInt()}")
        assertMalformedHistoryMarkersDoNotSettleIndexMembership(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            injectMarkers = { store, sources, versions ->
                val historical = (store.getTableDirs(1u) as HistoricTableDirectories).historicIndexPrefix
                val sourceVersions = sources.map { it.toReversedVersionBytes() }
                store.runTransaction { transaction ->
                    val qualifiers = transaction.getRange(Range.startsWith(historical)).asList().awaitResult().mapNotNull { row ->
                        val suffix = row.key.copyOfRange(row.key.size - ULong.SIZE_BYTES, row.key.size)
                        row.key.copyOf(row.key.size - ULong.SIZE_BYTES).takeIf { sourceVersions.any { it.contentEquals(suffix) } }
                    }
                    assertEquals(2, qualifiers.size)
                    for (qualifier in qualifiers) {
                        for (version in versions) {
                            transaction.set(qualifier + version.toReversedVersionBytes(), byteArrayOf(1, 0))
                        }
                    }
                }
            },
        )
    }

    @Test
    fun verifiesAndRepairsMissingHistoricalRemoval() = runTest {
        val directory = listOf("maryk", "verify-index-retirement-${Random.nextInt()}")
        assertHistoricalIndexRemovalRepair(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            removeHistoricalRetirement = { store ->
                val historical = (store.getTableDirs(1u) as HistoricTableDirectories).historicIndexPrefix
                store.runTransaction { transaction ->
                    val entry = transaction.getRange(Range.startsWith(historical)).asList().awaitResult().first { it.value.isNotEmpty() }
                    transaction.clear(entry.key)
                }
            },
        )
    }

    @Test
    fun indexRepairCannotClearReadableHistoryWithMissingCurrentKey() = runTest {
        val directory = listOf("maryk", "verify-missing-current-key-${Random.nextInt()}")
        assertIndexRepairPreservesHistoryWithMissingCurrentKey(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            removeCurrentKey = { store, key ->
                val keys = store.getTableDirs(1u).keysPrefix
                store.runTransaction { it.clear(packKey(keys, key)) }
            },
        )
    }

    @Test
    fun historyRestoreRejectsAnApparentlyEmptyTargetWithRetainedRecords() = checkRestoreTargetDirectory(history = true)

    @Test
    fun stateRestoreRejectsAnApparentlyEmptyTargetWithRetainedRecords() = checkRestoreTargetDirectory(history = false)

    @Test
    fun historyMergeRejectsReplacingARecordHiddenFromTheDirectory() = checkRestoreTargetDirectory(history = true, merge = true)

    @Test
    fun historyMergeRejectsHiddenCurrentRowsBeforeReplay() = checkRestoreTargetDirectory(true, true, CurrentOnly)

    @Test
    fun historyMergeRejectsHiddenRetainedRowsBeforeReplay() = checkRestoreTargetDirectory(true, true, HistoryOnly)

    private fun checkRestoreTargetDirectory(history: Boolean, merge: Boolean = false, evidence: RestoreTargetEvidence = CurrentAndHistory) = runTest {
        val directory = listOf("maryk", "restore-hidden-record-${Random.nextInt()}")
        assertRestoreRefusesAnIncompleteTargetDirectory(
            history = history,
            merge = merge,
            canReadRetainedHistory = history && evidence != CurrentOnly,
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, keepAllVersions = history, dataModelsById = mapOf(1u to model)) },
            removeCurrentKey = { store, key ->
                val dirs = store.getTableDirs(1u)
                store.runTransaction {
                    it.clear(packKey(dirs.keysPrefix, key))
                    if (evidence != CurrentAndHistory) {
                        val historyTable = (dirs as HistoricTableDirectories).historicTablePrefix
                        val prefix = packKey(if (evidence == CurrentOnly) historyTable else dirs.tablePrefix, key)
                        it.clear(Range(prefix, prefix.nextByteInSameLength()))
                    }
                }
            },
            readPrimaryEvidence = { store, key ->
                val dirs = store.getTableDirs(1u)
                val tables = listOfNotNull(dirs.tablePrefix, (dirs as? HistoricTableDirectories)?.historicTablePrefix)
                store.runTransaction { tr ->
                    tables.flatMap { table ->
                        val prefix = packKey(table, key)
                        tr.getRange(Range(prefix, prefix.nextByteInSameLength())).asList().awaitResult().map { Bytes(it.key) to Bytes(it.value) }
                    }
                }
            },
        )
    }

    @Test
    fun historyBackupRefusesARecordMissingFromTheKeyDirectory() = runTest {
        val directory = listOf("maryk", "backup-missing-current-key-${Random.nextInt()}")
        assertHistoryBackupRefusesMissingPrimaryCoverage(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            removePrimaryEvidence = { store, key, _ ->
                val keys = store.getTableDirs(1u).keysPrefix
                store.runTransaction { it.clear(packKey(keys, key)) }
            },
            retainedHistory = true,
        )
    }

    @Test
    fun historyBackupRefusesRetainedValuesWithoutEitherCreationAnchor() = runTest {
        val directory = listOf("maryk", "backup-orphan-retained-values-${Random.nextInt()}")
        assertHistoryBackupRefusesMissingPrimaryCoverage(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            removePrimaryEvidence = { store, key, _ ->
                val directories = store.getTableDirs(1u) as HistoricTableDirectories
                store.runTransaction {
                    it.clear(packKey(directories.keysPrefix, key))
                    it.clear(packKey(directories.historicTablePrefix, key))
                }
            },
            retainedHistory = true,
            expectPointRead = false,
        )
    }

    @Test
    fun indexVerificationDetectsMissingCurrentKeyWithoutDerivedRows() = runTest {
        val directory = listOf("maryk", "verify-missing-primary-unindexed-${Random.nextInt()}")
        assertIndexRepairPreservesHistoryWithMissingCurrentKey(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            removeCurrentKey = { store, key ->
                val dirs = store.getTableDirs(1u) as HistoricTableDirectories
                store.runTransaction {
                    it.clear(packKey(dirs.keysPrefix, key))
                    it.clear(Range.startsWith(dirs.indexPrefix))
                    it.clear(Range.startsWith(dirs.historicIndexPrefix))
                }
            },
            retainedIndexEntry = false,
        )
    }

    @Test
    fun verifiesHistoricalRetirementWhileTheRecordIsSoftDeleted() = runTest {
        val directory = listOf("maryk", "verify-hidden-index-move-${Random.nextInt()}")
        assertHistoricalIndexRepairAfterHiddenMove(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            removeRetirement = { store, version ->
                val historical = (store.getTableDirs(1u) as HistoricTableDirectories).historicIndexPrefix
                val suffix = version.toReversedVersionBytes()
                store.runTransaction { transaction ->
                    val entry = transaction.getRange(Range.startsWith(historical)).asList().awaitResult().single {
                        it.value.contentEquals(byteArrayOf(1)) &&
                            it.key.copyOfRange(it.key.size - suffix.size, it.key.size).contentEquals(suffix)
                    }
                    transaction.clear(entry.key)
                }
            },
        )
    }

    @Test
    fun aConcurrentCommitInvalidatesIndexVerificationBeforeRepair() = runTest {
        val model = LongerCompoundIndex
        val directory = listOf("maryk", "verify-index-concurrent-${Random.nextInt()}")
        val writer = FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model))
        val countdown = atomic(0)
        val auditor = FoundationDBDataStore.open(
            directoryPath = directory,
            dataModelsById = mapOf(1u to model),
            transactionConfiguration = FoundationDBTransactionConfiguration(optionsSetter = { context ->
                if (context.kind == FoundationDBTransactionKind.Maintenance && context.dataModelId == 1u &&
                    countdown.value > 0 && countdown.decrementAndGet() == 0) {
                    runBlocking(Dispatchers.IO) {
                        assertIs<AddSuccess<*>>(writer.execute(model.add(
                            model.create { a with "concurrent"; b with "two"; c with "three" },
                        )).statuses.single())
                    }
                }
            }),
        )
        try {
            assertIs<AddSuccess<*>>(writer.execute(model.add(
                model.create { a with "missing"; b with "two"; c with "three" },
            )).statuses.single())
            val dirs = writer.getTableDirs(1u)
            writer.runTransaction { it.clear(Range.startsWith(dirs.indexPrefix)) }
            // The second model-specific maintenance transaction validates the completed audit.
            countdown.value = 2
            assertFailsWith<StorageException> { auditor.repairSecondaryIndexes(1u) }
            assertEquals(0, countdown.value)
            assertEquals(1L, auditor.verifySecondaryIndexes(1u).missingCurrentEntries)
            assertEquals(1L, auditor.repairSecondaryIndexes(1u).missingCurrentEntries)
            assertEquals(true, auditor.verifySecondaryIndexes(1u).isComplete)
            assertFailsWith<StorageException> { writer.verifySecondaryIndexes(1u) }
        } finally {
            auditor.close()
            writer.close()
        }
    }

    @Test
    fun interruptedRepairResumesOnReopen() = runTest {
        val model = LongerCompoundIndex
        val directory = listOf("maryk", "interrupted-index-repair-${Random.nextInt()}")
        val observer = FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model))
        val armed = atomic(false)
        val interrupted = atomic(false)
        val coverageKey = packKey(observer.getTableDirs(1u).modelPrefix, "maryk.storage/secondary-index-coverage".encodeToByteArray())
        val auditor = FoundationDBDataStore.open(
            directoryPath = directory,
            dataModelsById = mapOf(1u to model),
            transactionConfiguration = FoundationDBTransactionConfiguration(optionsSetter = { context ->
                if (armed.value && context.kind == FoundationDBTransactionKind.Maintenance && context.dataModelId == null &&
                    observer.runTransaction { readModelSchemaState(it, observer.getTableDirs(1u).modelPrefix) } is FoundationDBSchemaState.Rebuilding) {
                    interrupted.value = true
                    armed.value = false
                    throw StorageException("Test interruption after acquiring the repair fence")
                }
            }),
        )
        try {
            assertIs<AddSuccess<*>>(observer.execute(model.add(
                model.create { a with "missing"; b with "two"; c with "three" },
            )).statuses.single())
            observer.runTransaction { it.clear(Range.startsWith(observer.getTableDirs(1u).indexPrefix)) }
            checkNotNull(observer.runTransaction { it.get(coverageKey).awaitResult() })
            armed.value = true
            assertFailsWith<StorageException> { auditor.repairSecondaryIndexes(1u) }
            assertEquals(true, interrupted.value)
            assertEquals(null, observer.runTransaction { it.get(coverageKey).awaitResult() })
            assertFailsWith<StorageException> { observer.verifySecondaryIndexes(1u) }
        } finally {
            auditor.close()
            observer.close()
        }
        val reopened = FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model))
        try {
            assertEquals(true, reopened.verifySecondaryIndexes(1u).isComplete)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun verifiesAndRepairsMissingRowsWithValidCoverage() = runTest {
        for (history in listOf(true, false)) {
            val directory = listOf("maryk", "verify-secondary-index-${Random.nextInt()}")
            assertOnlineSecondaryIndexRepair(
                history = history,
                open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model), keepAllVersions = history) },
                removeIndexRows = { store, historicOnly ->
                    val dirs = store.getTableDirs(1u)
                    val historical = (dirs as? HistoricTableDirectories)?.historicIndexPrefix?.let(Range::startsWith)
                    store.runTransaction { transaction ->
                        if (historicOnly) {
                            val entry = transaction.getRange(requireNotNull(historical)).asList().awaitResult().first { it.value.isEmpty() }
                            transaction.clear(entry.key)
                        } else {
                            transaction.clear(Range.startsWith(dirs.indexPrefix))
                            historical?.let(transaction::clear)
                        }
                    }
                },
            )
        }
    }

    @Test
    fun reopeningRepairsCollectionKeyIndexesWithOldCoverage() = runTest {
        val directory = listOf("maryk", "collection-key-index-coverage-${Random.nextInt()}")
        assertCollectionKeyIndexCoverageUpgrade(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model), keepAllVersions = true) },
            seedOldCoverage = { store ->
                val dirs = store.getTableDirs(1u) as HistoricTableDirectories
                store.runTransaction { tr ->
                    tr.clear(Range.startsWith(dirs.indexPrefix))
                    tr.clear(Range.startsWith(dirs.historicIndexPrefix))
                    tr.set(packKey(dirs.modelPrefix, "maryk.storage/secondary-index-coverage".encodeToByteArray()), byteArrayOf(2))
                }
            }
        )
    }

    @Test
    fun compoundIndexUpgradeRebuildsBothNamespacesWithoutClearingTheLongerOne() = runTest {
        val oldModel = LongerCompoundIndex
        val both = BothCompoundIndexes
        val selectors = both.Meta.indexes!!.map { it.referenceStorageByteArray.bytes }
        fun FoundationDBDataStore.rowCounts(selector: ByteArray): List<Int> {
            val dirs = getTableDirs(1u) as HistoricTableDirectories
            return runTransaction { tr ->
                listOf(dirs.indexPrefix + selector, dirs.historicIndexPrefix + encodeZeroFreeUsing01(selector)).map {
                    tr.getRange(Range.startsWith(it)).asList().awaitResult().size
                }
            }
        }

        // Test both a namespace created with the framed descriptor and a store with older metadata.
        for (legacy in listOf(false, true)) {
            val dir = listOf("maryk", "compound-index-overlap-${Random.nextInt()}")
            suspend fun open(model: IsRootDataModel) = FoundationDBDataStore.open(directoryPath = dir, dataModelsById = mapOf(1u to model))
            val source = if (legacy) {
                val encoded = buildString {
                    Definitions.Serializer.writeObjectAsJson(Definitions(oldModel), JsonWriter(writer = { append(it) }), DefinitionsConversionContext())
                }
                val definitions = Definitions.Serializer.readJson(
                    JsonReader(encoded.replace("\"MultipleV2\"", "\"Multiple\"")), DefinitionsConversionContext(),
                ).toDataObject()
                assertIs<RootDataModel<*>>(definitions.definitions.single())
            } else oldModel
            if (legacy) assertFailsWith<MigrationException> { open(source).close() }
            val first = open(oldModel)
            try {
                val record = oldModel.create { a with "one"; b with "two"; c with "three" }
                assertIs<AddSuccess<*>>(first.execute(oldModel.add(record)).statuses.single())
                assertEquals(listOf(1, 1), first.rowCounts(oldModel.Meta.indexes!!.single().referenceStorageByteArray.bytes))
                if (legacy) {
                    first.seedLegacyIndexMetadata(source)
                }
            } finally {
                first.close()
            }
            val upgraded = open(both)
            try {
                for (selector in selectors) assertEquals(listOf(1, 1), upgraded.rowCounts(selector))
            } finally {
                upgraded.close()
            }
        }
    }

    @Test
    fun removingAnIndexErasesItsCurrentAndHistoricalRows() = runTest {
        val directory = listOf("maryk", "retire-secondary-index-${Random.nextInt()}")
        assertRetiredIndexRowsAreRemoved(
            open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
            readIndexRows = { store ->
                val directories = store.getTableDirs(1u) as HistoricTableDirectories
                store.runTransaction { tr ->
                    listOf(directories.indexPrefix, directories.historicIndexPrefix).map { prefix ->
                        val reader = tr.getRange(Range.startsWith(prefix), 1).iterator()
                        try { reader.hasNext() } finally { reader.cancel() }
                    }
                }
            },
        )
    }

    @Test
    fun addingAnIndexInCurrentOnlyModeMarksItsHistoryForRebuild() = runTest {
        val directory = listOf("maryk", "secondary-index-history-mode-${Random.nextInt()}")
        assertSecondaryIndexAddedWithoutHistoryMode { model, retainHistory ->
            FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model), keepAllVersions = retainHistory)
        }
    }

    @Test
    fun interruptedIndexRemovalCanResumeWithoutExposingStaleRows() = runTest {
        val directory = listOf("maryk", "interrupted-index-removal-${Random.nextInt()}")
        assertInterruptedIndexRemoval { model, handler ->
            FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model),
                versionUpdateHandler = handler?.let { update -> { store, _, _ -> update(store) } })
        }
    }

    @Test
    fun backfillsIndexesAcrossCompatibleSchemaChanges() = runTest {
        val directory = listOf("maryk", "schema-index-backfill-${Random.nextInt()}")
        assertIndexBackfillAcrossSchemaChanges { scope, model, handler ->
            FoundationDBDataStore.open(
                directoryPath = directory + scope,
                dataModelsById = mapOf(1u to model),
                keepAllVersions = true,
                versionUpdateHandler = handler?.let { update -> { store, _, _ -> update(store) } },
            )
        }
    }

    @Test
    fun restoresRemovedSecondaryIndexesInCurrentAndReleasedStores() = runTest {
        for (released in listOf(false, true)) {
            val directory = listOf("maryk", "secondary-index-rebuild-${Random.nextInt()}")
            assertSecondaryIndexMigration(
                open = { model -> FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model)) },
                emulateReleasedMetadata = if (released) { store, oldModel ->
                    store.runTransaction { transaction ->
                        val modelPrefix = store.getTableDirs(1u).modelPrefix
                        // Released stores retained both the previous definition and its version.
                        val previous = encodeModelDefinition(oldModel)
                        transaction.set(packKey(modelPrefix, modelDefinitionKey), previous.model)
                        transaction.set(packKey(modelPrefix, modelVersionKey), previous.version)
                        transaction.clear(packKey(modelPrefix, "maryk.storage/secondary-index-coverage".encodeToByteArray()))
                    }
                } else null,
            )
        }
    }

    @Test
    fun rebuildsLegacyStandaloneSplitFromRetainedValues() = runTest {
        val directory = listOf("maryk", "standalone-split-rebuild-${Random.nextInt()}")
        assertStandaloneSplitIndexMigration(
            open = { model ->
                FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to model), onlyCheckModelVersion = true)
            },
            seedLegacyMetadata = { store, legacy -> store.seedLegacyIndexMetadata(legacy) },
            removeSchemaCodecMarker = { store ->
                store.runTransaction { it.clear(packKey(store.getTableDirs(1u).modelPrefix, sourceSchemaStorageFormatKey)) }
            },
        )
    }


    @Test
    fun upgradesIntegerLeafIndexDescriptorUnderFloatingMapKey() = runTest {
        val directory = listOf("maryk", "floating-ancestor-index-descriptor-${Random.nextInt()}")
        suspend fun open() = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster", directoryPath = directory,
            dataModelsById = mapOf(1u to DescriptorUpgradeRecord), keepAllVersions = true)
        var store = open()
        try {
            val values = DescriptorUpgradeRecord.create { items with mapOf(-1.0 to DescriptorUpgradeLeaf.create { n with 123 }) }
            val added = assertIs<AddSuccess<DescriptorUpgradeRecord>>(store.execute(DescriptorUpgradeRecord.add(values)).statuses.single())
            val dirs = store.getTableDirs(1u) as HistoricTableDirectories
            val currentMap = DescriptorUpgradeRecord.ref { items at -1.0 }.toStorageByteArray()
            val releasedMap = currentMap.copyOf().apply { legacyFloatBytes(-1.0).copyInto(this, size - 8) }
            for ((prefix, historic) in listOf(dirs.tablePrefix to false, dirs.historicTablePrefix to true)) {
                store.tc.run { transaction ->
                    val iterator = transaction.getRange(Range.startsWith(prefix)).iterator()
                    val rows = buildList { while (iterator.hasNext()) add(iterator.nextBlocking()) }
                    for (row in rows) {
                        val end = row.key.size - if (historic) 9 else 0
                        val start = prefix.size + added.key.bytes.size
                        if (end <= start) continue
                        val qualifier = if (historic) decodeZeroFreeUsing01(row.key, start, end - start) else row.key.copyOfRange(start, end)
                        val released = qualifier.replacePrefix(currentMap, releasedMap)
                        val target = row.key.copyOfRange(0, start) + (if (historic) encodeZeroFreeUsing01(released) else released) + row.key.copyOfRange(end, row.key.size)
                        transaction.clear(row.key); transaction.set(target, row.value)
                    }
                }
            }
            val currentDescriptor = (DescriptorUpgradeRecord.indexedNumber as IsIndexable).referenceStorageByteArray.bytes
            val releasedDescriptor = "5a0c08c01000000000000009".hexToByteArray()
            for ((prefix, historic) in listOf(dirs.indexPrefix to false, dirs.historicIndexPrefix to true)) {
                store.tc.run { transaction ->
                    val iterator = transaction.getRange(Range.startsWith(prefix)).iterator()
                    val rows = buildList { while (iterator.hasNext()) add(iterator.nextBlocking()) }
                    for (row in rows) {
                        val end = row.key.size - if (historic) 9 else 0
                        val content = if (historic) decodeZeroFreeUsing01(row.key, prefix.size, end - prefix.size) else row.key.copyOfRange(prefix.size, end)
                        val released = content.replacePrefix(currentDescriptor, releasedDescriptor)
                        val target = prefix + (if (historic) encodeZeroFreeUsing01(released) else released) + row.key.copyOfRange(end, row.key.size)
                        transaction.clear(row.key); transaction.set(target, row.value)
                    }
                }
            }
            store.tc.run { it.clear(store.storageFormatPrefix + StorageFormatMetadataKey) }
            store.close(); store = open()
            for (version in listOf(null, added.version)) {
                val result = store.execute(DescriptorUpgradeRecord.scan(order = DescriptorUpgradeRecord.indexedNumber.ascending(), toVersion = version))
                assertIs<FetchByIndexScan>(result.dataFetchType)
                assertEquals(listOf(added.key), result.values.map { it.key })
                assertEquals(values, result.values.single().values)
            }
        } finally { store.close() }
    }
}

/** Simulate a legacy store whose derived rows are missing while its primary history is intact. */
private fun FoundationDBDataStore.seedLegacyIndexMetadata(legacy: IsRootDataModel) {
    val dirs = getTableDirs(1u) as HistoricTableDirectories
    val definition = encodeModelDefinition(legacy)
    runTransaction { transaction ->
        transaction.clear(Range.startsWith(dirs.indexPrefix))
        transaction.clear(Range.startsWith(dirs.historicIndexPrefix))
        transaction.set(packKey(dirs.modelPrefix, modelDefinitionKey), definition.model)
    }
}
