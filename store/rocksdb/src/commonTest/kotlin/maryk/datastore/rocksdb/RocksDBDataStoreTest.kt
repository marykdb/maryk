package maryk.datastore.rocksdb

import maryk.datastore.rocksdb.metadata.writeStoreMetaFile
import maryk.datastore.rocksdb.metadata.StoreMeta
import maryk.datastore.rocksdb.metadata.ModelMeta
import maryk.datastore.rocksdb.metadata.LEGACY_INDEX_KEY_FORMAT_VERSION
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.clock.HLC
import maryk.core.extensions.bytes.invert
import maryk.core.exceptions.StorageException
import maryk.core.models.migration.MigrationAuditEvent
import maryk.core.models.migration.MigrationAuditEventType
import maryk.datastore.rocksdb.model.modelMigrationAuditLogKey
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.query.changes.Change
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.MultiTypeChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.change
import maryk.core.properties.references.dsl.at
import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.processors.deleteCompleteIndexContents
import maryk.datastore.rocksdb.processors.helpers.createIndexKey
import maryk.datastore.rocksdb.processors.processChange
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.UniqueModel.email
import maryk.datastore.test.UniqueOwnershipTest
import maryk.datastore.test.stateBackupModels
import maryk.datastore.test.DataStoreStateBackupTest
import maryk.datastore.test.DataStoreBackupRoundTripTest
import maryk.datastore.test.DurableReplicationTombstoneTest
import maryk.datastore.test.assertStatusIs
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runDataStoreTests
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import maryk.deleteFolder
import maryk.createTestDBFolder
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.rocksdb.RocksDBException
import maryk.rocksdb.rocksDBNotFound
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class RocksDBDataStoreTest {
    @Test
    fun damagedAuditLogCannotBeRewrittenOrReadAsAnotherModel() = runTest {
        val folder = createTestDBFolder("damaged-migration-audit")
        val store = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to TestMarykModel),
            migrationConfiguration = MigrationConfiguration(persistMigrationAuditEvents = true),
        )
        try {
            val log = requireNotNull(store.migrationAuditLogStore)
            val handle = store.getColumnFamilies(TestMarykModel).model
            val event = MigrationAuditEvent(1L, 1u, "test", MigrationAuditEventType.Partial)
            val other = event.copy(modelId = 2u)
            assertFailsWith<IllegalArgumentException> { log.append(1u, other) }
            for (damaged in listOf(
                other.toPersistedLine().encodeToByteArray(),
                event.toPersistedLine().substringBefore(";message=").encodeToByteArray(),
                byteArrayOf(-1),
            )) {
                store.db.put(handle, modelMigrationAuditLogKey, damaged)
                assertFailsWith<StorageException> { log.read(1u) }
                assertFailsWith<StorageException> { log.append(1u, event) }
                assertContentEquals(damaged, store.db.get(handle, modelMigrationAuditLogKey))
            }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun concurrentMigrationAuditAppendsKeepEveryEvent() = runTest {
        val folder = createTestDBFolder("concurrent-migration-audit")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to TestMarykModel),
            migrationConfiguration = MigrationConfiguration(persistMigrationAuditEvents = true),
        )

        try {
            coroutineScope {
                (0 until 100).map { eventNumber ->
                    async(Dispatchers.Default) {
                        dataStore.appendMigrationAuditEvent(
                            modelId = 1u,
                            migrationId = "concurrent-audit",
                            type = MigrationAuditEventType.Partial,
                            message = eventNumber.toString(),
                        )
                    }
                }.awaitAll()
            }

            assertEquals(
                (0 until 100).map(Int::toString).toSet(),
                dataStore.migrationAuditEvents(1u, limit = 100).mapNotNull { it.message }.toSet(),
            )
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun replicationTombstoneSurvivesReopen() = runTest {
        val folder = createTestDBFolder("durable-replication-tombstones")
        var dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
        )
        try {
            val test = DurableReplicationTombstoneTest()
            test.writeHardDelete(dataStore)
            dataStore.close()
            dataStore = RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = dataModelsForTests,
                keepAllVersions = false,
            )
            test.replayStaleAdd(dataStore)
            test.scanReconcilesRetainedDeletion(dataStore)
            test.getReturnsRetainedDeletion(dataStore)
            test.scanDoesNotInventADeletionOutsideTheWindow(dataStore)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun replicatedUpdatesRespectHardDeleteTombstonesWithoutUpdateHistory() = runTest {
        val folder = createTestDBFolder("replication-tombstones")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            keepUpdateHistoryIndex = false,
        )
        try {
            runDataStoreTests(dataStore, "executeProcessUpdatesRespectHardDeleteTombstone")
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }


    @Test
    fun legacyUniqueRebuildSkipsSoftDeletedRecords() = runTest {
        val folder = createTestDBFolder("legacy-unique-soft-delete-rebuild")
        val models = mapOf(6u to UniqueModel)
        val initial = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = models,
        )

        try {
            val deleted = assertStatusIs<AddSuccess<UniqueModel>>(
                initial.execute(UniqueModel.add(UniqueModel.create { email with "legacy-deleted@test.com" })).statuses.single()
            )
            initial.execute(UniqueModel.delete(deleted.key))
            initial.execute(UniqueModel.add(UniqueModel.create { email with "live@test.com" }))
        } finally {
            initial.close()
        }

        writeStoreMetaFile(
            folder,
            StoreMeta(
                models = mapOf(6u to ModelMeta(UniqueModel.Meta.name, UniqueModel.Meta.keyByteSize)),
                indexKeyFormatVersion = LEGACY_INDEX_KEY_FORMAT_VERSION,
            )
        )
        val rebuilt = RocksDBDataStore.open(relativePath = folder, dataModelsById = models)
        try {
            assertStatusIs<AddSuccess<UniqueModel>>(
                rebuilt.execute(UniqueModel.add(UniqueModel.create { email with "legacy-deleted@test.com" })).statuses.single()
            )
        } finally {
            rebuilt.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun uniqueOwnershipHonorsSoftDeletesAndRestoreCollisions() = runTest {
        val folder = createTestDBFolder("unique-soft-delete-ownership")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(6u to UniqueModel),
            keepAllVersions = true,
        )

        try {
            UniqueOwnershipTest(dataStore).finalSoftDeleteWithCollidingUniqueReleasesOwnership()
            UniqueOwnershipTest(dataStore).deletedUniqueMutationDoesNotClaimOwnership()
            UniqueOwnershipTest(dataStore).restoreCollisionKeepsDeletedRecordOwnerless()
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun reopenKeepsColumnFamiliesForRemovedModels() = runTest {
        val folder = createTestDBFolder("removed-model-column-families")
        RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        ).close()

        try {
            RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = mapOf(1u to TestMarykModel),
            ).close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun reopenKeepsColumnFamiliesForDisabledHistory() = runTest {
        val folder = createTestDBFolder("disabled-history-column-families")
        RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to TestMarykModel),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        ).close()

        try {
            RocksDBDataStore.open(
                relativePath = folder,
                dataModelsById = mapOf(1u to TestMarykModel),
                keepAllVersions = false,
                keepUpdateHistoryIndex = false,
            ).close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun historicalListShiftPreservesPayload() = runTest {
        val folder = createTestDBFolder("historical-list-shift")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to TestMarykModel),
            keepAllVersions = true,
        )

        try {
            val addStatus = assertStatusIs<AddSuccess<TestMarykModel>>(
                dataStore.execute(
                    TestMarykModel.add(
                        TestMarykModel.create {
                            int with 1
                            uint with 1u
                            double with 1.0
                            dateTime with LocalDateTime(2026, 8, 7, 0, 0)
                            bool with false
                            listOfString with listOf("first", "second")
                        }
                    )
                ).statuses.single()
            )
            val shiftStatus = assertStatusIs<ChangeSuccess<TestMarykModel>>(
                dataStore.execute(
                    TestMarykModel.change(
                        addStatus.key.change(
                            Change(TestMarykModel.ref { listOfString.at(0u) } with null)
                        )
                    )
                ).statuses.single()
            )

            val shiftedReference = TestMarykModel.ref { listOfString.at(0u) }.toStorageByteArray()
            val shiftedKey = addStatus.key.bytes + shiftedReference
            val columnFamilies = dataStore.getColumnFamilies(TestMarykModel) as HistoricTableColumnFamilies
            val currentBytes = dataStore.db.get(columnFamilies.table, shiftedKey)!!
            val historicKey = (shiftedKey + HLC.toStorageBytes(HLC(shiftStatus.version))).also {
                it.invert(it.size - VERSION_BYTE_SIZE)
            }

            assertContentEquals(
                currentBytes.copyOfRange(VERSION_BYTE_SIZE, currentBytes.size),
                dataStore.db.get(columnFamilies.historic.table, historicKey),
            )
            assertEquals(
                listOf("second"),
                dataStore.execute(TestMarykModel.get(addStatus.key)).values.single().values { listOfString },
            )
            assertEquals(
                listOf("second"),
                dataStore.execute(
                    TestMarykModel.get(addStatus.key, toVersion = shiftStatus.version)
                ).values.single().values { listOfString },
            )
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun addingToAnAbsentListCreatesTheList() = runTest {
        val folder = createTestDBFolder("absent-list")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = mapOf(1u to TestMarykModel),
        )

        try {
            val added = assertStatusIs<AddSuccess<TestMarykModel>>(
                dataStore.execute(
                    TestMarykModel.add(
                        TestMarykModel.create {
                            int with 1
                            uint with 1u
                            double with 1.0
                            dateTime with LocalDateTime(2026, 1, 1, 0, 0)
                            bool with false
                        }
                    )
                ).statuses.single()
            )

            val result = dataStore.execute(
                    TestMarykModel.change(
                        added.key.change(
                            ListChange(
                                TestMarykModel.ref { listOfString }.change(
                                    addValuesAtIndex = mapOf(0u to "first"),
                                )
                            )
                        )
                    )
                ).statuses.single()
            assertStatusIs<ChangeSuccess<TestMarykModel>>(result)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun portableBackupRoundTrip() = runTest {
        val sourceFolder = createTestDBFolder("backup-source")
        val targetFolder = createTestDBFolder("backup-target")
        val models = mapOf(1u to SimpleMarykModel)
        val source = RocksDBDataStore.open(
            relativePath = sourceFolder,
            dataModelsById = models,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )
        val target = RocksDBDataStore.open(
            relativePath = targetFolder,
            dataModelsById = mapOf(8u to SimpleMarykModel),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )

        try {
            DataStoreBackupRoundTripTest(source, target).restoresCurrentValueAndCompleteHistory()
        } finally {
            source.close()
            target.close()
            deleteFolder(sourceFolder)
            deleteFolder(targetFolder)
        }
    }

    @Test
    fun portableStateBackupRoundTrip() = runTest {
        val sourceFolder = createTestDBFolder("backup-source")
        val targetFolder = createTestDBFolder("backup-target")
        val models = stateBackupModels
        val source = RocksDBDataStore.open(
            relativePath = sourceFolder,
            dataModelsById = models,
            keepAllVersions = false,
        )
        val target = RocksDBDataStore.open(
            relativePath = targetFolder,
            dataModelsById = models,
            keepAllVersions = false,
        )

        try {
            DataStoreStateBackupTest(source, target).restoresStateWithoutHistory()
        } finally {
            source.close()
            target.close()
            deleteFolder(sourceFolder)
            deleteFolder(targetFolder)
        }
    }

    @Test
    fun opensWithNativeOptimisticTransactionSupport() = runTest {
        val folder = createTestDBFolder("optimistic-transaction-db")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            assertEquals("OptimisticTransactionDB", dataStore.db::class.simpleName)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun readContextKeepsOneSnapshotAcrossWrites() = runTest {
        val folder = createTestDBFolder("read-context-snapshot")
        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val keys = dataStore.getColumnFamilies(SimpleMarykModel).keys
            val key = byteArrayOf(99)
            dataStore.db.put(keys, key, byteArrayOf(1))

            dataStore.createReadContext().use { readContext ->
                dataStore.db.put(keys, key, byteArrayOf(2))

                assertContentEquals(
                    byteArrayOf(1),
                    dataStore.db.get(keys, readContext.defaultReadOptions, key),
                )
            }

            assertContentEquals(
                byteArrayOf(2),
                dataStore.db.get(keys, dataStore.defaultReadOptions, key),
            )
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun testDataStore() = runTest(timeout = 3.minutes) {
        val folder = createTestDBFolder("no-history")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
        )
        try {
            runDataStoreTests(dataStore)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun testDataStoreWithKeepAllVersions() = runTest(timeout = 3.minutes) {
        val folder = createTestDBFolder("history")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            dataModelsById = dataModelsForTests,
        )
        try {
            runDataStoreTests(dataStore)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun testDataStoreWithUpdateHistoryIndex() = runTest(timeout = 3.minutes) {
        val folder = createTestDBFolder("update-history")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = dataModelsForTests,
        )
        try {
            runDataStoreTests(dataStore)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun testOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame() = runTest {
        val folder = createTestDBFolder("any-value-flow-sorted-value")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
        )
        try {
            runDataStoreTests(dataStore, "executeOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame")
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun closeIsIdempotent() = runTest {
        val folder = createTestDBFolder("close-idempotent")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            dataStore.close()
            dataStore.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun closeFailsPendingMigrationWaiters() = runTest {
        val folder = createTestDBFolder("close-pending-migration-waiter")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val waiter = dataStore.ensurePendingMigrationWaiter(1u)
            dataStore.close()

            assertFailsWith<CancellationException> {
                waiter.await()
            }
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun failedDuplicateAddDoesNotPersistStagedObject() = runTest {
        val folder = createTestDBFolder("duplicate-add-rollback")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val firstKey = Key<UniqueModel>(ByteArray(16) { 1 })
            val duplicateKey = Key<UniqueModel>(ByteArray(16) { 2 })
            val addResponse = dataStore.execute(
                UniqueModel.add(
                    firstKey to UniqueModel.create { email with "dup@test.com" },
                    duplicateKey to UniqueModel.create { email with "dup@test.com" },
                )
            )

            assertStatusIs<AddSuccess<UniqueModel>>(addResponse.statuses[0])
            assertStatusIs<ValidationFail<UniqueModel>>(addResponse.statuses[1])

            val getResponse = dataStore.execute(UniqueModel.get(duplicateKey))
            assertEquals(0, getResponse.values.size)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun unsupportedChangeDoesNotCommitPreviouslyStagedWrites() = runTest {
        val folder = createTestDBFolder("failed-change-rollback")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val key = Key<UniqueModel>(ByteArray(16) { 1 })
            dataStore.execute(
                UniqueModel.add(key to UniqueModel.create { email with "before@test.com" })
            ).statuses.forEach { assertStatusIs<AddSuccess<UniqueModel>>(it) }

            val transaction = Transaction(dataStore)
            val status = dataStore.processChange(
                dataModel = UniqueModel,
                columnFamilies = dataStore.getColumnFamilies(UniqueModel),
                key = key,
                lastVersion = null,
                changes = listOf(
                    Change(UniqueModel.email.ref() with "after@test.com"),
                    MultiTypeChange(),
                ),
                transaction = transaction,
                dbIndex = dataStore.getDataModelId(UniqueModel),
                version = HLC(2uL),
            )
            assertStatusIs<ServerFail<UniqueModel>>(status)
            transaction.commit()

            val getResponse = dataStore.execute(UniqueModel.get(key))
            assertEquals("before@test.com", getResponse.values.first().values { email })
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun uniqueIndexDefinitionsAreFoundAfterReopenForHardDeleteCleanup() = runTest {
        val folder = createTestDBFolder("unique-definitions-reopen")

        var dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        val key = Key<UniqueModel>(ByteArray(16) { 1 })
        try {
            dataStore.execute(
                UniqueModel.add(key to UniqueModel.create { email with "reuse@test.com" })
            ).statuses.forEach { assertStatusIs<AddSuccess<UniqueModel>>(it) }
        } finally {
            dataStore.close()
        }

        dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            dataStore.execute(UniqueModel.delete(key, hardDelete = true))
                .statuses
                .forEach { assertStatusIs<DeleteSuccess<UniqueModel>>(it) }

            val addAgain = dataStore.execute(
                UniqueModel.add(Key<UniqueModel>(ByteArray(16) { 2 }) to UniqueModel.create { email with "reuse@test.com" })
            )
            assertStatusIs<AddSuccess<UniqueModel>>(addAgain.statuses.first())
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun hardDeleteCleanupFallsBackToModelUniqueDefinitionsWhenMarkerIsMissing() = runTest {
        val folder = createTestDBFolder("unique-definitions-missing-marker")

        var dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        val key = Key<UniqueModel>(ByteArray(16) { 3 })
        val uniqueDefinitionMarker = byteArrayOf(0) + UniqueModel.ref { email }.toStorageByteArray()
        try {
            dataStore.execute(
                UniqueModel.add(key to UniqueModel.create { email with "markerless@test.com" })
            ).statuses.forEach { assertStatusIs<AddSuccess<UniqueModel>>(it) }

            val uniqueHandle = dataStore.getColumnFamilies(UniqueModel).unique
            dataStore.db.delete(uniqueHandle, uniqueDefinitionMarker)
        } finally {
            dataStore.close()
        }

        dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            dataStore.execute(UniqueModel.delete(key, hardDelete = true))
                .statuses
                .forEach { assertStatusIs<DeleteSuccess<UniqueModel>>(it) }

            val addAgain = dataStore.execute(
                UniqueModel.add(Key<UniqueModel>(ByteArray(16) { 4 }) to UniqueModel.create { email with "markerless@test.com" })
            )
            assertStatusIs<AddSuccess<UniqueModel>>(addAgain.statuses.first())
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun transactionIteratorReverseSeekHandlesPendingOnlyColumnFamily() = runTest {
        val folder = createTestDBFolder("transaction-iterator-pending-only")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            val transaction = Transaction(dataStore)
            transaction.put(columnFamilies.keys, byteArrayOf(1), byteArrayOf(11))

            transaction.getIterator(dataStore.defaultReadOptions, columnFamilies.keys).use { iterator ->
                iterator.seekToLast()
                assertTrue(iterator.isValid())
                assertContentEquals(byteArrayOf(1), iterator.key())

                iterator.seekForPrev(byteArrayOf(0))
                assertFalse(iterator.isValid())
            }
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun transactionGetWithBufferReturnsLengthWhenPendingValueDoesNotFit() = runTest {
        val folder = createTestDBFolder("transaction-get-large-pending")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            val transaction = Transaction(dataStore)
            val key = byteArrayOf(1)
            val value = byteArrayOf(2, 3, 4, 5)
            val buffer = ByteArray(2)

            transaction.put(columnFamilies.keys, key, value)

            assertEquals(value.size, transaction.get(columnFamilies.keys, dataStore.defaultReadOptions, key, buffer))
            assertContentEquals(byteArrayOf(2, 3), buffer)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun transactionGetWithBufferDoesNotMutateBufferWhenKeyIsMissing() = runTest {
        val folder = createTestDBFolder("transaction-get-missing-buffer")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            val transaction = Transaction(dataStore)
            val buffer = byteArrayOf(7, 8, 9, 10)

            assertEquals(
                rocksDBNotFound,
                transaction.get(
                    columnFamilies.keys,
                    dataStore.defaultReadOptions,
                    byteArrayOf(99),
                    0,
                    1,
                    buffer,
                    1,
                    2
                )
            )
            assertContentEquals(byteArrayOf(7, 8, 9, 10), buffer)
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun transactionSavePointRollbackRemovesPendingWritesAfterSavePoint() = runTest {
        val folder = createTestDBFolder("transaction-savepoint-rollback")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            val transaction = Transaction(dataStore)

            transaction.put(columnFamilies.keys, byteArrayOf(1), byteArrayOf(11))
            transaction.setSavePoint()
            transaction.put(columnFamilies.keys, byteArrayOf(2), byteArrayOf(22))
            transaction.rollbackToSavePoint()
            transaction.commit()

            assertContentEquals(byteArrayOf(11), dataStore.db.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(1)))
            assertEquals(null, dataStore.db.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(2)))
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun optimisticTransactionCommitDetectsWriteConflict() = runTest {
        val folder = createTestDBFolder("transaction-write-conflict")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            val first = Transaction(dataStore)
            val second = Transaction(dataStore)

            first.put(columnFamilies.keys, byteArrayOf(1), byteArrayOf(11))
            second.put(columnFamilies.keys, byteArrayOf(1), byteArrayOf(22))
            second.commit()

            assertFailsWith<RocksDBException> {
                first.commit()
            }
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun deleteCompleteIndexContentsIsInvisibleUntilTransactionCommit() = runTest {
        val folder = createTestDBFolder("transaction-index-clear")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(TestMarykModel)
            val index = TestMarykModel.Meta.indexes!!.first()
            val key = createIndexKey(index.referenceStorageByteArray.bytes, byteArrayOf(1, 2, 3))
            dataStore.db.put(columnFamilies.index, key, byteArrayOf(44))

            val transaction = Transaction(dataStore)
            deleteCompleteIndexContents(transaction, columnFamilies, index)

            assertContentEquals(byteArrayOf(44), dataStore.db.get(columnFamilies.index, dataStore.defaultReadOptions, key))
            assertEquals(null, transaction.get(columnFamilies.index, dataStore.defaultReadOptions, key))

            transaction.commit()

            assertEquals(null, dataStore.db.get(columnFamilies.index, dataStore.defaultReadOptions, key))
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun transactionDeleteRangeClearsLargeRangeInBatches() = runTest {
        val folder = createTestDBFolder("transaction-delete-range-large")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            repeat(1500) { index ->
                val key = byteArrayOf(1, (index / 256).toByte(), index.toByte())
                dataStore.db.put(columnFamilies.keys, key, byteArrayOf(index.toByte()))
            }
            dataStore.db.put(columnFamilies.keys, byteArrayOf(2, 0), byteArrayOf(99))

            val transaction = Transaction(dataStore)
            transaction.deleteRange(columnFamilies.keys, byteArrayOf(1), byteArrayOf(2))

            assertEquals(null, transaction.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(1, 0, 0)))
            assertContentEquals(byteArrayOf(0), dataStore.db.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(1, 0, 0)))
            assertContentEquals(byteArrayOf(99), transaction.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(2, 0)))

            transaction.commit()

            assertEquals(null, dataStore.db.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(1, 0, 0)))
            assertEquals(null, dataStore.db.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(1, 5, 200.toByte())))
            assertContentEquals(byteArrayOf(99), dataStore.db.get(columnFamilies.keys, dataStore.defaultReadOptions, byteArrayOf(2, 0)))
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun transactionIteratorReverseWalkIncludesFirstPendingChangeAfterCommittedKey() = runTest {
        val folder = createTestDBFolder("transaction-iterator-reverse-first-pending")

        val dataStore = RocksDBDataStore.open(
            relativePath = folder,
            dataModelsById = dataModelsForTests,
        )
        try {
            val columnFamilies = dataStore.getColumnFamilies(SimpleMarykModel)
            dataStore.db.put(columnFamilies.keys, byteArrayOf(2), byteArrayOf(22))

            val transaction = Transaction(dataStore)
            transaction.put(columnFamilies.keys, byteArrayOf(1), byteArrayOf(11))

            transaction.getIterator(dataStore.defaultReadOptions, columnFamilies.keys).use { iterator ->
                iterator.seekToLast()
                assertTrue(iterator.isValid())
                assertContentEquals(byteArrayOf(2), iterator.key())

                iterator.prev()
                assertTrue(iterator.isValid())
                assertContentEquals(byteArrayOf(1), iterator.key())
            }
        } finally {
            dataStore.close()
            deleteFolder(folder)
        }
    }
}
