package maryk.datastore.rocksdb

import maryk.datastore.rocksdb.processors.helpers.historicUniquePrefix
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.test.MissingUniqueIndexRecord
import maryk.datastore.test.assertUniqueScanRecoversMissingEntry
import maryk.datastore.test.legacyFloatBytes
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.core.models.key
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.requests.scan
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.pairs.with
import maryk.core.query.orders.ascending
import maryk.createTestDBFolder
import maryk.deleteFolder
import kotlinx.coroutines.test.runTest
import maryk.core.models.DataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.Float64
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.Bytes
import maryk.datastore.rocksdb.model.rewriteStoredModelDefinition
import maryk.datastore.rocksdb.model.storeModelDefinition
import maryk.datastore.rocksdb.model.modelStorageFormatKey
import maryk.datastore.rocksdb.model.modelSecondaryIndexCoverageKey
import maryk.datastore.rocksdb.metadata.readStoreMetaFile
import maryk.datastore.rocksdb.processors.deleteCompleteIndexContents
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.createIndexKey
import maryk.datastore.rocksdb.processors.helpers.createHistoricIndexKey
import maryk.core.extensions.bytes.toByteArray
import maryk.datastore.test.assertUnexpectedCurrentIndexRepair
import maryk.datastore.test.assertUnexpectedHistoricalIndexRepair
import maryk.datastore.test.assertMalformedHistoryMarkersDoNotSettleIndexMembership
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
import maryk.lib.extensions.compare.matchesRangePart
import maryk.lib.extensions.compare.nextByteInSameLength
import maryk.datastore.test.assertSecondaryIndexMigration
import maryk.datastore.test.assertIndexBackfillAcrossSchemaChanges
import maryk.datastore.test.assertInterruptedIndexRemoval
import maryk.datastore.test.assertSecondaryIndexAddedWithoutHistoryMode
import maryk.datastore.test.assertRetiredIndexRowsAreRemoved
import kotlin.test.Test
import maryk.datastore.test.assertStartupIndexRebuildChecksRetainedPrimaryData
import maryk.rocksdb.ColumnFamilyDescriptor
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.DBOptions
import maryk.rocksdb.Options
import maryk.rocksdb.listColumnFamilies
import maryk.rocksdb.openRocksDB
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.SimpleMarykModel

private object DescriptorUpgradeLeaf : DataModel<DescriptorUpgradeLeaf>() {
    val n by number(1u, type = SInt32)
}

private object DescriptorUpgradeRecord : RootDataModel<DescriptorUpgradeRecord>(indexes = {
    listOf(DescriptorUpgradeRecord.indexedNumber as IsIndexable)
}) {
    val items by map(1u, keyDefinition = NumberDefinition(type = Float64), valueDefinition = EmbeddedValuesDefinition(dataModel = { DescriptorUpgradeLeaf }))
    val indexedNumber get() = ref { items at -1.0 }.getEmbedded("n", null)
}

private fun ByteArray.replacePrefix(current: ByteArray, released: ByteArray): ByteArray =
    if (size >= current.size && current.indices.all { this[it] == current[it] }) released + copyOfRange(current.size, size) else this

class IndexDescriptorStorageUpgradeTest {
    @Test
    fun batchAddRejectsOrphanedPrimaryRowsAndSeesItsPreviousCommits() = runTest {
        val directory = createTestDBFolder("batch-add-record-directory")
        val model = SimpleMarykModel
        val (first, currentOrphan, historicOrphan, last) = (1..4).map { id ->
            model.key(ByteArray(model.Meta.keyByteSize) { id.toByte() })
        }
        val qualifier = model.value.ref().toStorageByteArray()
        val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model), keepAllVersions = true)
        try {
            val seeded = store.execute(model.add(
                currentOrphan to model.create { value with "ha-current" },
                historicOrphan to model.create { value with "ha-historic" },
            )).statuses
            val historicalVersion = assertIs<AddSuccess<SimpleMarykModel>>(seeded[1]).version
            assertIs<AddSuccess<SimpleMarykModel>>(seeded[0])
            val families = assertIs<HistoricTableColumnFamilies>(store.getColumnFamilies(1u))
            val currentKey = currentOrphan.bytes + qualifier
            val historicKey = historicOrphan.bytes + qualifier + historicalVersion.toReversedVersionBytes()
            val savedCurrent = assertNotNull(store.db.get(families.table, currentKey))
            val savedHistory = assertNotNull(store.db.get(families.historic.table, historicKey))
            Transaction(store).use {
                it.delete(families.keys, currentOrphan.bytes)
                it.delete(families.keys, historicOrphan.bytes)
                it.deletePrefix(families.table, historicOrphan.bytes)
                it.commit()
            }

            val result = store.execute(model.add(
                first to model.create { value with "ha-first" },
                currentOrphan to model.create { value with "ha-overwrite" },
                historicOrphan to model.create { value with "ha-overwrite" },
                first to model.create { value with "ha-duplicate" },
                last to model.create { value with "ha-last" },
            )).statuses
            assertIs<AddSuccess<SimpleMarykModel>>(result[0])
            assertIs<ServerFail<SimpleMarykModel>>(result[1])
            assertIs<ServerFail<SimpleMarykModel>>(result[2])
            assertIs<AlreadyExists<SimpleMarykModel>>(result[3])
            assertIs<AddSuccess<SimpleMarykModel>>(result[4])
            assertEquals(listOf("ha-first", "ha-last"), store.execute(model.get(first, last)).values.map { it.values { value } })
            assertNull(store.db.get(families.keys, currentOrphan.bytes))
            assertNull(store.db.get(families.keys, historicOrphan.bytes))
            assertContentEquals(savedCurrent, store.db.get(families.table, currentKey))
            assertContentEquals(savedHistory, store.db.get(families.historic.table, historicKey))
        } finally {
            store.close()
            deleteFolder(directory)
        }
    }

    @Test
    fun repairsSetMembersLeftInTheIndexAfterReplacement() = runTest {
        val model = AnyValueSetIndexModel
        val index = model.Meta.indexes!!.single()
        val original = model.create { name with "replacement"; setValues with setOf("obsolete") }
        val obsolete = Equals(model.ref { setValues.any() } with "obsolete")
        val order = model.ref { setValues.any() }.ascending()
        for (retainHistory in listOf(false, true)) {
            val folder = createTestDBFolder("set-index-repair")
            try {
                val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model),
                    keepAllVersions = retainHistory)
                try {
                    val added = assertIs<AddSuccess<AnyValueSetIndexModel>>(store.execute(model.add(original)).statuses.single())
                    val changed = assertIs<ChangeSuccess<AnyValueSetIndexModel>>(store.execute(model.change(added.key.change(
                        Change(model.ref { setValues } with setOf("replacement")),
                    ))).statuses.single())
                    val oldIndexValue = index.toStorageByteArraysForIndex(original, added.key.bytes).single()
                    val families = store.getColumnFamilies(1u)
                    Transaction(store).use { transaction ->
                        transaction.put(families.index, createIndexKey(index.referenceStorageByteArray.bytes, oldIndexValue),
                            added.version.toByteArray())
                        if (families is HistoricTableColumnFamilies) {
                            transaction.delete(families.historic.index, createHistoricIndexKey(
                                index.referenceStorageByteArray.bytes, oldIndexValue, changed.version.toReversedVersionBytes(),
                            ))
                        }
                        transaction.commit()
                    }

                    val report = store.verifySecondaryIndexes(1u)
                    assertEquals(1L, report.unexpectedCurrentEntries)
                    assertEquals(if (retainHistory) 1L else 0L, report.missingHistoricalEntries)
                    store.repairSecondaryIndexes(1u)
                    assertTrue(store.verifySecondaryIndexes(1u).isComplete)
                    assertTrue(store.execute(model.scan(where = obsolete, order = order)).values.isEmpty())
                    if (retainHistory) {
                        assertEquals(listOf(added.key), store.execute(model.scan(
                            where = obsolete, order = order, toVersion = added.version,
                        )).values.map { it.key })
                        assertTrue(store.execute(model.scan(where = obsolete, order = order, toVersion = changed.version)).values.isEmpty())
                    }
                } finally {
                    store.close()
                }
            } finally {
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun uniqueScansCanRecoverMissingEntriesFromPrimaryTable() = runTest {
        val directory = createTestDBFolder("missing-unique-index")
        try {
            val store = RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to MissingUniqueIndexRecord), keepAllVersions = true)
            try {
                val families = store.getColumnFamilies(1u) as HistoricTableColumnFamilies
                assertUniqueScanRecoversMissingEntry(store) { version ->
                    val reference = MissingUniqueIndexRecord.ref { name }.toStorageByteArray()
                    val value = MissingUniqueIndexRecord.name.definition.toStorageBytes("retained", TypeIndicator.NoTypeIndicator.byte)
                    store.db.delete(families.unique, reference + value)
                    store.db.delete(families.historic.unique, historicUniquePrefix(reference, value) + version.toReversedVersionBytes())
                }
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun startupRebuildChecksRetainedPrimaryBeforeClearingIndexes() = runTest { checkStartupPrimaryMetadata(history = true) }

    @Test
    fun currentOnlyStartupRebuildChecksPrimaryBeforeClearingIndexes() = runTest { checkStartupPrimaryMetadata(history = false) }

    private suspend fun checkStartupPrimaryMetadata(history: Boolean) {
        val directory = createTestDBFolder("startup-index-missing-primary")
        try {
            assertStartupIndexRebuildChecksRetainedPrimaryData(
                history = history,
                open = { model ->
                    RocksDBDataStore.open(relativePath = directory, keepAllVersions = history, dataModelsById = mapOf(1u to model))
                },
                revokeCoverageAndRemoveCurrentKey = { store, key ->
                    val families = store.getColumnFamilies(1u)
                    Transaction(store).use {
                        it.delete(families.keys, key)
                        it.delete(families.model, modelSecondaryIndexCoverageKey)
                        it.commit()
                    }
                },
                readIndexRows = { readRawIndex(directory, if (history) TableType.HistoricIndex else TableType.Index) },
            )
        } finally {
            deleteFolder(directory)
        }
    }

    private fun readRawIndex(path: String, type: TableType): List<Pair<Bytes, Bytes>> {
        val families = Options().use { listColumnFamilies(it, path) }
        val target = families.indexOfFirst { it.contentEquals(type.getName(1u)) }
        check(target >= 0)
        val keySize = readStoreMetaFile(path).models.getValue(1u).keySize
        return DBOptions().use { dbOptions ->
            val cache = RocksDBBlockCache()
            try {
                val descriptors = families.map { name ->
                    val options = when (name.firstOrNull()) {
                        TableType.HistoricTable.byte, TableType.HistoricIndex.byte, TableType.HistoricUnique.byte ->
                            cache.createVersionedColumnFamilyOptions(keySize)
                        else -> cache.createColumnFamilyOptions()
                    }
                    ColumnFamilyDescriptor(name, options)
                }
                val handles = mutableListOf<ColumnFamilyHandle>()
                openRocksDB(dbOptions, path, descriptors, handles).use { db ->
                    try {
                        DBIterator(db.newIterator(handles[target])).use { rows ->
                            buildList {
                                rows.seekToFirst()
                                while (rows.isValid()) {
                                    add(Bytes(rows.key()) to Bytes(rows.value()))
                                    rows.next()
                                }
                            }
                        }
                    } finally {
                        handles.forEach { it.close() }
                    }
                }
            } finally {
                cache.close()
            }
        }
    }

    @Test
    fun indexRepairCannotClearReadableHistoryWithMissingCurrentKey() = runTest {
        val directory = createTestDBFolder("verify-missing-current-key")
        try {
            assertIndexRepairPreservesHistoryWithMissingCurrentKey(
                open = { model -> RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model)) },
                removeCurrentKey = { store, key ->
                    Transaction(store).use {
                        it.delete(store.getColumnFamilies(1u).keys, key)
                        it.commit()
                    }
                },
            )
        } finally {
            deleteFolder(directory)
        }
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
        val directory = createTestDBFolder("restore-hidden-record")
        try {
            assertRestoreRefusesAnIncompleteTargetDirectory(
                history = history,
                merge = merge,
                canReadRetainedHistory = history && evidence != CurrentOnly,
                open = { model -> RocksDBDataStore.open(relativePath = directory, keepAllVersions = history, dataModelsById = mapOf(1u to model)) },
                removeCurrentKey = { store, key ->
                    Transaction(store).use {
                        val families = store.getColumnFamilies(1u)
                        it.delete(families.keys, key)
                        if (evidence != CurrentAndHistory) {
                            val historyTable = (families as HistoricTableColumnFamilies).historic.table
                            val removeFrom = if (evidence == CurrentOnly) historyTable else families.table
                            it.deleteRange(removeFrom, key, key.nextByteInSameLength())
                        }
                        it.commit()
                    }
                },
                readPrimaryEvidence = { store, key ->
                    val families = store.getColumnFamilies(1u)
                    val tables = listOfNotNull(families.table, (families as? HistoricTableColumnFamilies)?.historic?.table)
                    buildList {
                        for (table in tables) store.readAccessor.getIterator(store.maintenanceReadOptions, table).use { rows ->
                            rows.seek(key)
                            while (rows.isValid() && rows.key().matchesRangePart(0, key)) {
                                add(Bytes(rows.key()) to Bytes(rows.value()))
                                rows.next()
                            }
                        }
                    }
                },
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun historyBackupRefusesARecordMissingFromTheKeyDirectory() = runTest {
        val directory = createTestDBFolder("backup-missing-current-key")
        try {
            assertHistoryBackupRefusesMissingPrimaryCoverage(
                open = { model -> RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model)) },
                removePrimaryEvidence = { store, key, _ ->
                    Transaction(store).use {
                        it.delete(store.getColumnFamilies(1u).keys, key)
                        it.commit()
                    }
                },
                retainedHistory = true,
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun historyBackupRefusesRetainedValuesWithoutEitherCreationAnchor() = runTest {
        val directory = createTestDBFolder("backup-orphan-retained-values")
        try {
            assertHistoryBackupRefusesMissingPrimaryCoverage(
                open = { model -> RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model)) },
                removePrimaryEvidence = { store, key, _ ->
                    val families = store.getColumnFamilies(1u) as HistoricTableColumnFamilies
                    Transaction(store).use {
                        it.delete(families.keys, key)
                        it.delete(families.historic.table, key)
                        it.commit()
                    }
                },
                retainedHistory = true,
                expectPointRead = false,
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun indexVerificationDetectsMissingCurrentKeyWithoutDerivedRows() = runTest {
        val directory = createTestDBFolder("verify-missing-primary-unindexed")
        try {
            assertIndexRepairPreservesHistoryWithMissingCurrentKey(
                open = { model -> RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model)) },
                removeCurrentKey = { store, key ->
                    val families = store.getColumnFamilies(1u) as HistoricTableColumnFamilies
                    Transaction(store).use {
                        it.delete(families.keys, key)
                        it.deletePrefix(families.index, byteArrayOf())
                        it.deletePrefix(families.historic.index, byteArrayOf())
                        it.commit()
                    }
                },
                retainedIndexEntry = false,
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun verificationDetectsUnexpectedHistoricalEntries() = runTest {
        val directory = createTestDBFolder("unexpected-historic-index")
        try {
            assertUnexpectedHistoricalIndexRepair(
                open = { model -> RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model)) },
                injectMarkers = { store, sources, version ->
                    val family = (store.getColumnFamilies(1u) as HistoricTableColumnFamilies).historic.index
                    val sourceVersions = sources.map { it.toReversedVersionBytes() }
                    Transaction(store).use { transaction ->
                        val entries = transaction.getIterator(store.maintenanceReadOptions, family).use { iterator ->
                            buildList {
                                iterator.seekToFirst()
                                while (iterator.isValid()) {
                                    val key = iterator.key()
                                    val suffix = key.copyOfRange(key.size - ULong.SIZE_BYTES, key.size)
                                    val source = sourceVersions.indexOfFirst { it.contentEquals(suffix) }
                                    if (source >= 0) add(source to key.copyOf(key.size - ULong.SIZE_BYTES))
                                    iterator.next()
                                }
                            }
                        }
                        assertEquals(2, entries.size)
                        for ((source, qualifier) in entries) {
                            val marker = if (source == 0) byteArrayOf() else byteArrayOf(0)
                            transaction.put(family, qualifier + version.toReversedVersionBytes(), marker)
                        }
                        transaction.commit()
                    }
                },
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun verificationDetectsUnexpectedCurrentEntries() = runTest {
        val directory = createTestDBFolder("unexpected-current-index")
        try {
            assertUnexpectedCurrentIndexRepair(
                open = { model -> RocksDBDataStore.open(relativePath = directory, dataModelsById = mapOf(1u to model)) },
                addStaleEntry = { store, ref, stale, replaced, _, version ->
                    val index = store.getColumnFamilies(1u).index
                    Transaction(store).use { transaction ->
                        if (replaced != null) transaction.delete(index, createIndexKey(ref, replaced))
                        transaction.put(index, createIndexKey(ref, stale), version.toByteArray())
                        transaction.commit()
                    }
                },
            )
        } finally {
            deleteFolder(directory)
        }
    }

    @Test
    fun malformedMarkersDoNotSettleHistoricalIndexMembership() = runTest {
        val folder = createTestDBFolder("malformed-index-markers")
        try {
            assertMalformedHistoryMarkersDoNotSettleIndexMembership(
                open = { model -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model)) },
                injectMarkers = { store, sources, versions ->
                    val historical = (store.getColumnFamilies(1u) as HistoricTableColumnFamilies).historic.index
                    val sourceVersions = sources.map { it.toReversedVersionBytes() }
                    Transaction(store).use { transaction ->
                        val qualifiers = transaction.getIterator(store.maintenanceReadOptions, historical).use { iterator ->
                            buildList {
                                iterator.seekToFirst()
                                while (iterator.isValid()) {
                                    val key = iterator.key()
                                    val suffix = key.copyOfRange(key.size - ULong.SIZE_BYTES, key.size)
                                    if (sourceVersions.any { it.contentEquals(suffix) }) add(key.copyOf(key.size - ULong.SIZE_BYTES))
                                    iterator.next()
                                }
                            }
                        }
                        assertEquals(2, qualifiers.size)
                        for (qualifier in qualifiers) {
                            for (version in versions) {
                                transaction.put(historical, qualifier + version.toReversedVersionBytes(), byteArrayOf(1, 0))
                            }
                        }
                        transaction.commit()
                    }
                },
            )
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun verifiesAndRepairsMissingHistoricalRemoval() = runTest {
        val folder = createTestDBFolder("verify-index-retirement")
        try {
            assertHistoricalIndexRemovalRepair(
                open = { model -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model)) },
                removeHistoricalRetirement = { store ->
                    val historical = (store.getColumnFamilies(1u) as HistoricTableColumnFamilies).historic.index
                    Transaction(store).use { transaction ->
                        val key = transaction.getIterator(store.maintenanceReadOptions, historical).use { iterator ->
                            iterator.seekToFirst()
                            while (iterator.isValid() && iterator.value().isEmpty()) iterator.next()
                            iterator.key()
                        }
                        transaction.delete(historical, key)
                        transaction.commit()
                    }
                },
            )
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun verifiesAndRepairsMissingRowsWithValidCoverage() = runTest {
        for (history in listOf(true, false)) {
            val folder = createTestDBFolder("verify-secondary-index")
            try {
                assertOnlineSecondaryIndexRepair(
                    history = history,
                    open = { model -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model), keepAllVersions = history) },
                    removeIndexRows = { store, historicOnly ->
                        val families = store.getColumnFamilies(1u)
                        val historical = (families as? HistoricTableColumnFamilies)?.historic?.index
                        Transaction(store).use { transaction ->
                            if (historicOnly) {
                                val family = requireNotNull(historical)
                                val key = transaction.getIterator(store.maintenanceReadOptions, family).use { iterator ->
                                    iterator.seekToFirst()
                                    while (iterator.isValid() && iterator.value().isNotEmpty()) iterator.next()
                                    iterator.key()
                                }
                                transaction.delete(family, key)
                            } else {
                                transaction.deletePrefix(families.index, byteArrayOf())
                                historical?.let { transaction.deletePrefix(it, byteArrayOf()) }
                            }
                            transaction.commit()
                        }
                    },
                )
            } finally {
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun reopeningRepairsCollectionKeyIndexesWithOldCoverage() = runTest {
        val folder = createTestDBFolder("collection-key-index-coverage")
        try {
            assertCollectionKeyIndexCoverageUpgrade(
                open = { model -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model), keepAllVersions = true) },
                seedOldCoverage = { store ->
                    val families = store.getColumnFamilies(1u)
                    Transaction(store).use { tr ->
                        deleteCompleteIndexContents(tr, families, store.dataModelsById.getValue(1u).Meta.indexes!!.single())
                        tr.put(families.model, modelSecondaryIndexCoverageKey, byteArrayOf(2))
                        tr.commit()
                    }
                }
            )
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun removingAnIndexErasesItsCurrentAndHistoricalRows() = runTest {
        val folder = createTestDBFolder("retire-secondary-index")
        try {
            assertRetiredIndexRowsAreRemoved(
                open = { model -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model)) },
                readIndexRows = { store ->
                    val families = store.getColumnFamilies(1u) as HistoricTableColumnFamilies
                    listOf(families.index, families.historic.index).map { family ->
                        store.db.newIterator(family).use { it.seekToFirst(); it.isValid() }
                    }
                },
            )
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun addingAnIndexInCurrentOnlyModeMarksItsHistoryForRebuild() = runTest {
        val folder = createTestDBFolder("secondary-index-history-mode")
        try {
            assertSecondaryIndexAddedWithoutHistoryMode { model, retainHistory ->
                RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model), keepAllVersions = retainHistory)
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun interruptedIndexRemovalCanResumeWithoutExposingStaleRows() = runTest {
        val folder = createTestDBFolder("interrupted-index-removal")
        try {
            assertInterruptedIndexRemoval { model, handler ->
                RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model),
                    versionUpdateHandler = handler?.let { update -> { store, _, _ -> update(store) } })
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun backfillsIndexesAcrossCompatibleSchemaChanges() = runTest {
        val folders = mutableMapOf<String, String>()
        try {
            assertIndexBackfillAcrossSchemaChanges { scope, model, handler ->
                RocksDBDataStore.open(
                    relativePath = folders.getOrPut(scope) { createTestDBFolder("schema-index-backfill-$scope") },
                    dataModelsById = mapOf(1u to model),
                    keepAllVersions = true,
                    versionUpdateHandler = handler?.let { update -> { store, _, _ -> update(store) } },
                )
            }
        } finally {
            folders.values.forEach(::deleteFolder)
        }
    }

    @Test
    fun restoresRemovedSecondaryIndexesInCurrentAndReleasedStores() = runTest {
        for (released in listOf(false, true)) {
            val folder = createTestDBFolder("secondary-index-rebuild")
            try {
                assertSecondaryIndexMigration(
                    open = { model -> RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model)) },
                    emulateReleasedMetadata = if (released) { store, oldModel ->
                        val metadata = store.getColumnFamilies(1u).model
                        // Released stores retained both the previous definition and its version.
                        storeModelDefinition(store.db, mutableMapOf(), 1u, metadata, oldModel)
                        store.db.delete(metadata, modelSecondaryIndexCoverageKey)
                    } else null,
                )
            } finally {
                deleteFolder(folder)
            }
        }
    }

    @Test
    fun rebuildsLegacyStandaloneSplitFromRetainedValues() = runTest {
        val folder = createTestDBFolder("standalone-split-rebuild")
        try {
            assertStandaloneSplitIndexMigration(
                open = { model ->
                    RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model), onlyCheckModelVersion = true)
                },
                seedLegacyMetadata = { store, legacy ->
                    val families = store.getColumnFamilies(1u)
                    Transaction(store).use { transaction ->
                        deleteCompleteIndexContents(transaction, families, store.dataModelsById.getValue(1u).Meta.indexes!!.single())
                        transaction.commit()
                    }
                    rewriteStoredModelDefinition(store.db, families.model, legacy)
                },
                removeSchemaCodecMarker = { store -> store.db.delete(store.getColumnFamilies(1u).model, modelStorageFormatKey) },
            )
        } finally {
            deleteFolder(folder)
        }
    }


    @Test
    fun upgradesIntegerLeafIndexDescriptorUnderFloatingMapKey() = runTest {
        val folder = createTestDBFolder("floating-ancestor-index-descriptor")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to DescriptorUpgradeRecord), keepAllVersions = true)
        var store = open()
        try {
            val values = DescriptorUpgradeRecord.create { items with mapOf(-1.0 to DescriptorUpgradeLeaf.create { n with 123 }) }
            val added = assertIs<AddSuccess<DescriptorUpgradeRecord>>(store.execute(DescriptorUpgradeRecord.add(values)).statuses.single())
            val families = store.getColumnFamilies(1u) as HistoricTableColumnFamilies
            val currentMap = DescriptorUpgradeRecord.ref { items at -1.0 }.toStorageByteArray()
            val releasedMap = currentMap.copyOf().apply { legacyFloatBytes(-1.0).copyInto(this, size - 8) }
            for ((family, historic) in listOf(families.table to false, families.historic.table to true)) {
                val rows = mutableListOf<Pair<ByteArray, ByteArray>>()
                store.db.newIterator(family).use { iterator ->
                    iterator.seekToFirst()
                    while (iterator.isValid()) { rows += iterator.key() to iterator.value(); iterator.next() }
                }
                for ((key, value) in rows) {
                    val end = key.size - if (historic) 8 else 0
                    if (end <= added.key.bytes.size) continue
                    val qualifier = key.copyOfRange(added.key.bytes.size, end)
                    val target = key.copyOfRange(0, added.key.bytes.size) + qualifier.replacePrefix(currentMap, releasedMap) + key.copyOfRange(end, key.size)
                    store.db.delete(family, key); store.db.put(family, target, value)
                }
            }
            val currentDescriptor = (DescriptorUpgradeRecord.indexedNumber as IsIndexable).referenceStorageByteArray.bytes
            val releasedDescriptor = "5a0c08c01000000000000009".hexToByteArray()
            for (family in listOf(families.index, families.historic.index)) {
                val rows = mutableListOf<Pair<ByteArray, ByteArray>>()
                store.db.newIterator(family).use { iterator ->
                    iterator.seekToFirst()
                    while (iterator.isValid()) { rows += iterator.key() to iterator.value(); iterator.next() }
                }
                for ((key, value) in rows) {
                    val target = key.replacePrefix(byteArrayOf(currentDescriptor.size.toByte()) + currentDescriptor,
                        byteArrayOf(releasedDescriptor.size.toByte()) + releasedDescriptor)
                    store.db.delete(family, key); store.db.put(family, target, value)
                }
            }
            store.db.delete(store.transactionMetadataHandle, StorageFormatMetadataKey)
            store.close(); store = open()
            for (version in listOf(null, added.version)) {
                val result = store.execute(DescriptorUpgradeRecord.scan(order = DescriptorUpgradeRecord.indexedNumber.ascending(), toVersion = version))
                assertIs<FetchByIndexScan>(result.dataFetchType)
                assertEquals(listOf(added.key), result.values.map { it.key })
                assertEquals(values, result.values.single().values)
            }
        } finally { store.close(); deleteFolder(folder) }
    }
}
