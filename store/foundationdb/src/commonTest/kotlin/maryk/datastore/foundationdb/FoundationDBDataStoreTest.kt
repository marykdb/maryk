package maryk.datastore.foundationdb

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Key
import maryk.core.properties.types.invoke
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.requests.ScanCursor
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.ValidationFail
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.backup
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runDataStoreTests
import maryk.datastore.test.stateBackupModels
import maryk.datastore.test.DataStoreStateBackupTest
import maryk.datastore.test.DataStoreBackupRoundTripTest
import maryk.datastore.test.DurableReplicationTombstoneTest
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.UniqueOwnershipTest
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.model.modelHlcWatermarkPrefix
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.foundationdb.Range
import maryk.test.models.Log
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

class FoundationDBDataStoreTest {
    @Test
    fun legacyClockRecoveryDoesNotAssumeTargetKeyWidth() = runTest(timeout = 3.minutes) {
        for (source in 0..2) {
            val directory = listOf("maryk", "test", "legacy-key-width-clock", Uuid.random().toString())
            var store = FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to SimpleMarykModel))
            val future = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u)
            try {
                val dirs = store.getTableDirs(1u)
                val prefix = when (source) {
                    0 -> dirs.keysPrefix
                    1 -> dirs.tablePrefix
                    else -> dirs.replicationTombstonePrefix
                }
                // Legacy records can still have the old key width before migration finalizes.
                store.runTransaction { transaction ->
                    transaction.clear(packKey(store.getTableDirs(1u).modelPrefix, StorageMaintenanceMetadataKey))
                    transaction.set(packKey(prefix, byteArrayOf(42)), HLC.toStorageBytes(future))
                    transaction.clear(Range.startsWith(packKey(dirs.modelPrefix, modelHlcWatermarkPrefix)))
                }
            } finally {
                store.close()
            }
            store = FoundationDBDataStore.open(directoryPath = directory, dataModelsById = mapOf(1u to SimpleMarykModel))
            try {
                val added = assertIs<AddSuccess<SimpleMarykModel>>(
                    store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha recovered clock" })).statuses.single()
                )
                assertTrue(added.version > future.timestamp)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun reopenAdvancesLocalMutationClockBeyondStoredVersion() = runTest(timeout = 3.minutes) {
        val directoryPath = listOf("maryk", "test", "reopen-clock-floor", Uuid.random().toString())
        var store = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val key = try {
            assertIs<AddSuccess<SimpleMarykModel>>(
                store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha clock floor" })).statuses.single()
            ).key.also { key ->
                val future = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u)
                store.runTransaction { transaction ->
                    transaction.clear(packKey(store.getTableDirs(1u).modelPrefix, StorageMaintenanceMetadataKey))
                    transaction.set(
                        packKey(store.getTableDirs(SimpleMarykModel).tablePrefix, key.bytes),
                        HLC.toStorageBytes(future),
                    )
                    transaction.clear(
                        Range.startsWith(
                            packKey(store.getTableDirs(SimpleMarykModel).modelPrefix, modelHlcWatermarkPrefix)
                        )
                    )
                }
            }
        } finally {
            store.close()
        }

        store = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val storedBeforeDelete: ULong = store.runTransaction { transaction ->
                transaction.get(packKey(store.getTableDirs(SimpleMarykModel).tablePrefix, key.bytes))
                    .awaitResult()!!
                    .readHLCTimestampIfExact()!!
            }
            val delete = assertIs<DeleteSuccess<SimpleMarykModel>>(
                store.execute(SimpleMarykModel.delete(key)).statuses.single()
            )
            val storedAfterDelete: ULong = store.runTransaction { transaction ->
                transaction.get(packKey(store.getTableDirs(SimpleMarykModel).tablePrefix, key.bytes))
                    .awaitResult()!!
                    .readHLCTimestampIfExact()!!
            }

            assertTrue(delete.version > storedBeforeDelete)
            assertTrue(storedAfterDelete > storedBeforeDelete)
        } finally {
            store.close()
        }
    }

    @Test
    fun closeReportsTimeoutWhenNativeWorkCannotBeCancelled() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "close-noncancellable-native-work", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
        )
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocked = dataStore.launch(Dispatchers.Default) {
            started.complete(Unit)
            // Models an in-flight native commit future which Transaction.close() cannot guarantee to cancel.
            withContext(NonCancellable) { release.await() }
        }

        try {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) { started.await() }
            }
            val error = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(7_000.milliseconds) {
                    assertFailsWith<StorageException> { dataStore.close() }
                }
            }
            assertContains(error.message.orEmpty(), "native work may still be in flight")
        } finally {
            release.complete(Unit)
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) { blocked.join() }
            }
        }
    }

    @Test
    fun trackedTransactionRemainsCancelableThroughImplicitCommit() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "tracked-transaction-commit", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
        )
        val key = packKey(dataStore.getTableDirs(1u).modelPrefix, byteArrayOf(126))
        val callbackReturned = CompletableDeferred<Unit>()
        val allowImplicitCommit = CompletableDeferred<Unit>()
        val commitBarrier = object : TransactionContext by dataStore.tc {
            override fun <T> run(block: (Transaction) -> T): T = dataStore.tc.run { transaction ->
                block(transaction).also {
                    callbackReturned.complete(Unit)
                    runBlocking { allowImplicitCommit.await() }
                }
            }
        }
        val tracked = TrackingTransactionContext(commitBarrier)

        try {
            val write = async(Dispatchers.Default) {
                runCatching {
                    tracked.run { transaction -> transaction.set(key, byteArrayOf(1)) }
                }
            }
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) { callbackReturned.await() }
            }
            tracked.cancelActive()
            allowImplicitCommit.complete(Unit)
            val result = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) { write.await() }
            }

            assertTrue(result.isFailure, "canceling during implicit commit must abort the transaction")
            assertNull(dataStore.tc.run { transaction -> transaction.get(key).awaitResult() })
        } finally {
            allowImplicitCommit.complete(Unit)
            dataStore.close()
        }
    }

    @Test
    fun replicationTombstoneSurvivesReopen() = runTest(timeout = 3.minutes) {
        val directoryPath = listOf("maryk", "test", "durable-replication-tombstones", Uuid.random().toString())
        var dataStore = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
        )
        try {
            val test = DurableReplicationTombstoneTest()
            test.writeHardDelete(dataStore)
            dataStore.close()
            dataStore = FoundationDBDataStore.open(
                directoryPath = directoryPath,
                dataModelsById = dataModelsForTests,
                keepAllVersions = false,
            )
            test.replayStaleAdd(dataStore)
            test.scanReconcilesRetainedDeletion(dataStore)
            test.getReturnsRetainedDeletion(dataStore)
            test.scanDoesNotInventADeletionOutsideTheWindow(dataStore)
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun replicatedUpdatesRespectHardDeleteTombstonesWithoutUpdateHistory() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "replication-tombstones", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            keepUpdateHistoryIndex = false,
        )
        try {
            runDataStoreTests(dataStore, "executeProcessUpdatesRespectHardDeleteTombstone")
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun failedCompoundCheckDoesNotCommitLaterChange() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "compound-check-atomicity", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )

        try {
            val key = assertIs<AddSuccess<TestMarykModel>>(
                dataStore.execute(
                    TestMarykModel.add(TestMarykModel.create {
                        string with "happy"
                        int with 1
                        uint with 1u
                        double with 1.0
                        dateTime with LocalDateTime(2020, 1, 1, 0, 0)
                        bool with false
                        list with listOf(1, 2)
                    })
                ).statuses.single()
            ).key

            val before = dataStore.execute(TestMarykModel.get(key)).values.single()
            val history = dataStore.execute(TestMarykModel.getUpdateHistory(key)).updates
            assertIs<ValidationFail<*>>(
                dataStore.execute(
                    TestMarykModel.change(
                        key.change(
                            Change(TestMarykModel.ref { int } with 7),
                            Check(TestMarykModel.ref { list } with listOf(3)),
                            Change(TestMarykModel.ref { string } with "happier"),
                        )
                    )
                ).statuses.single()
            )
            assertEquals(before, dataStore.execute(TestMarykModel.get(key)).values.single())
            assertEquals(history, dataStore.execute(TestMarykModel.getUpdateHistory(key)).updates)
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun uniqueOwnershipHonorsSoftDeletesAndRestoreCollisions() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "unique-soft-delete-ownership", Uuid.random().toString()),
            dataModelsById = mapOf(6u to UniqueModel),
            keepAllVersions = true,
        )

        try {
            UniqueOwnershipTest(dataStore).finalSoftDeleteWithCollidingUniqueReleasesOwnership()
            UniqueOwnershipTest(dataStore).deletedUniqueMutationDoesNotClaimOwnership()
            UniqueOwnershipTest(dataStore).restoreCollisionKeepsDeletedRecordOwnerless()
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun abortedDeleteAttemptDoesNotEmitDeletion() = runTest(timeout = 3.minutes) {
        withContext(Dispatchers.Default) {
            val store = FoundationDBDataStore.open(
                directoryPath = listOf("maryk", "test", "aborted-delete-emission", Uuid.random().toString()),
                dataModelsById = mapOf(1u to SimpleMarykModel),
            )
            try {
                val key = assertIs<AddSuccess<SimpleMarykModel>>(
                    store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "happy delete" })).statuses.single()
                ).key
                val updates = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).produceIn(this)
                try {
                    assertIs<InitialValuesUpdate<SimpleMarykModel>>(withTimeout(10_000) { updates.receive() })

                    store.afterDeleteUpdatePrepared.value = {
                        store.runTransaction { conflictingTransaction ->
                            val dirs = store.getTableDirs(SimpleMarykModel) as HistoricTableDirectories
                            conflictingTransaction.clear(packKey(dirs.keysPrefix, key.bytes))
                            conflictingTransaction.clear(Range.startsWith(packKey(dirs.tablePrefix, key.bytes)))
                            conflictingTransaction.clear(Range.startsWith(packKey(dirs.historicTablePrefix, key.bytes)))
                        }
                    }

                    assertIs<DoesNotExist<SimpleMarykModel>>(
                        store.execute(SimpleMarykModel.delete(key, hardDelete = true)).statuses.single()
                    )
                    assertNull(withTimeoutOrNull(500) { updates.receive() })
                } finally {
                    updates.cancel()
                }
            } finally {
                store.afterDeleteUpdatePrepared.value = null
                store.close()
            }
        }
    }

    @Test
    fun retryToStaleReplicatedDeleteDoesNotEmitAbortedDeletion() = runTest(timeout = 3.minutes) {
        withContext(Dispatchers.Default) {
            val store = FoundationDBDataStore.open(
                directoryPath = listOf("maryk", "test", "aborted-stale-delete-emission", Uuid.random().toString()),
                dataModelsById = mapOf(1u to SimpleMarykModel),
            )
            try {
                val added = assertIs<AddSuccess<SimpleMarykModel>>(
                    store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha stale retry" })).statuses.single()
                )
                val deletionVersion = HLC(added.version).increment().timestamp
                val competingVersion = HLC(deletionVersion).increment().timestamp
                val updates = store.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).produceIn(this)
                try {
                    assertIs<InitialValuesUpdate<SimpleMarykModel>>(withTimeout(10_000) { updates.receive() })
                    val conflictOnce = atomic(true)
                    store.afterDeleteUpdatePrepared.value = {
                        if (conflictOnce.getAndSet(false)) {
                            store.runTransaction { transaction ->
                                transaction.set(
                                    packKey(store.getTableDirs(SimpleMarykModel).tablePrefix, added.key.bytes),
                                    HLC.toStorageBytes(HLC(competingVersion)),
                                )
                            }
                        }
                    }

                    store.processUpdate(
                        UpdateResponse(
                            SimpleMarykModel,
                            RemovalUpdate(added.key, deletionVersion, SoftDelete),
                        )
                    )
                    assertNull(withTimeoutOrNull(500) { updates.receive() })
                } finally {
                    updates.cancel()
                }
            } finally {
                store.afterDeleteUpdatePrepared.value = null
                store.close()
            }
        }
    }

    @Test
    fun rejectsReplicatedAdditionWithDifferentFirstVersion() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "invalid-addition-update", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val values = SimpleMarykModel.create { value with "invalid replicated addition" }

        try {
            assertFailsWith<RequestException> {
                store.processUpdate(
                    UpdateResponse(
                        SimpleMarykModel,
                        AdditionUpdate(
                            key = Key(ByteArray(16)),
                            version = 2uL,
                            firstVersion = 1uL,
                            insertionIndex = 0,
                            isDeleted = false,
                            values = values,
                        )
                    )
                )
            }
            assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun localUpdateEmissionCompletesBeforeMutationResponse() = runTest(timeout = 3.minutes) {
        withContext(Dispatchers.Default) {
            val dataStore = FoundationDBDataStore.open(
                fdbClusterFilePath = "./fdb.cluster",
                directoryPath = listOf("maryk", "test", "delayed-flow-update", Uuid.random().toString()),
                dataModelsById = mapOf(1u to SimpleMarykModel),
            )
            val emissionStarted = CompletableDeferred<Unit>()
            val releaseEmission = CompletableDeferred<Unit>()
            val delayFirstEmission = atomic(true)
            try {
                dataStore.beforeUpdateEmission.value = {
                    if (delayFirstEmission.getAndSet(false)) {
                        emissionStarted.complete(Unit)
                        releaseEmission.await()
                    }
                }
                val initialValues = SimpleMarykModel.create { value with "happy initial snapshot" }
                val firstAdd = async {
                    dataStore.execute(SimpleMarykModel.add(initialValues))
                }
                withTimeout(10_000) { emissionStarted.await() }
                assertFalse(firstAdd.isCompleted)
                releaseEmission.complete(Unit)
                assertIs<AddSuccess<SimpleMarykModel>>(firstAdd.await().statuses.single())

                val updates = dataStore.executeFlow(
                    SimpleMarykModel.scan(allowTableScan = true)
                ).produceIn(this)
                try {
                    assertIs<InitialValuesUpdate<SimpleMarykModel>>(withTimeout(10_000) { updates.receive() }).also {
                        assertEquals("happy initial snapshot", it.values.single().values { value })
                    }

                    dataStore.execute(
                        SimpleMarykModel.add(SimpleMarykModel.create { value with "happy after snapshot" })
                    )

                    assertIs<AdditionUpdate<SimpleMarykModel>>(withTimeout(10_000) { updates.receive() }).also {
                        assertEquals("happy after snapshot", it.values { value })
                    }
                } finally {
                    updates.cancel()
                }
            } finally {
                dataStore.beforeUpdateEmission.value = null
                releaseEmission.complete(Unit)
                dataStore.close()
            }
        }
    }

    @Test
    fun portableBackupRoundTrip() = runTest(timeout = 3.minutes) {
        val models = mapOf(1u to SimpleMarykModel)
        val source = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "backup-source", Uuid.random().toString()),
            dataModelsById = models,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )
        val target = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "backup-target", Uuid.random().toString()),
            dataModelsById = mapOf(8u to SimpleMarykModel),
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )

        try {
            DataStoreBackupRoundTripTest(source, target, useAutomaticSnapshot = false)
                .restoresCurrentValueAndCompleteHistory()
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun portableStateBackupRoundTrip() = runTest(timeout = 3.minutes) {
        val models = stateBackupModels
        val source = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "backup-source", Uuid.random().toString()),
            dataModelsById = models,
            keepAllVersions = false,
        )
        val target = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "backup-target", Uuid.random().toString()),
            dataModelsById = models,
            keepAllVersions = false,
        )

        try {
            DataStoreStateBackupTest(source, target).restoresStateWithoutHistory()
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun automaticBackupRejectsProcessLocalSnapshotAcrossWriters() = runTest(timeout = 3.minutes) {
        val directoryPath = listOf("maryk", "test", "backup-multi-writer", Uuid.random().toString())
        val models = mapOf(1u to SimpleMarykModel)
        val firstWriter = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            dataModelsById = models,
            keepAllVersions = true,
        )
        val secondWriter = FoundationDBDataStore.open(
            directoryPath = directoryPath,
            dataModelsById = models,
            keepAllVersions = true,
        )

        try {
            secondWriter.execute(
                SimpleMarykModel.add(SimpleMarykModel.create { value with "written by another process" })
            )

            val exception = assertFailsWith<RequestException> {
                firstWriter.backup(UnusedBackupWriter)
            }
            assertContains(exception.message.orEmpty(), "explicit cluster-authoritative snapshotVersion")
        } finally {
            secondWriter.close()
            firstWriter.close()
        }
    }

    @Test
    fun readContextKeepsOneReadVersionAcrossWrites() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "read-context", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
        )
        try {
            val key = packKey(
                dataStore.getTableDirs(SimpleMarykModel).keysPrefix,
                byteArrayOf(99),
            )
            dataStore.runTransaction { tr -> tr.set(key, byteArrayOf(1)) }

            val readContext = dataStore.createReadContext()
            dataStore.runTransaction { tr -> tr.set(key, byteArrayOf(2)) }

            assertEquals(
                1.toByte(),
                dataStore.runReadTransaction(readContext) { tr ->
                    tr.get(key).awaitResult()?.single()
                },
            )
            assertEquals(
                2.toByte(),
                dataStore.runTransaction { tr ->
                    tr.get(key).awaitResult()?.single()
                },
            )
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun expiredReadContextFailsBeforeFoundationDbRejectsItsSnapshot() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "expired-read-context", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
        )
        try {
            val key = packKey(
                dataStore.getTableDirs(SimpleMarykModel).keysPrefix,
                byteArrayOf(99),
            )
            dataStore.runTransaction { tr -> tr.set(key, byteArrayOf(1)) }
            val readContext = dataStore.createReadContext()

            withContext(Dispatchers.Default) {
                delay(4_100.milliseconds)
            }

            val exception = assertFailsWith<FoundationDBSnapshotExpiredException> {
                dataStore.runReadTransaction(readContext) { tr ->
                    tr.get(key).awaitResult()
                }
            }
            assertContains(exception.message.orEmpty(), "snapshot expired")
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun testDataStore() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "no-history", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
            databaseOptionsSetter = {
                setTransactionRetryLimit(3)
                setTransactionMaxRetryDelay(5000)
            }
        )

        runDataStoreTests(dataStore)

        dataStore.close()
    }

    @Test
    fun geoRadiusScanWithinSnapshotWindow() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "geo-snapshot", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = true,
        )
        try {
            runDataStoreTests(dataStore, "executesGeoRadiusIndexScan")
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun testDataStoreWithKeepAllVersions() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "history", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = true,
        )

        runDataStoreTests(dataStore)

        dataStore.close()
    }

    @Test
    fun testDataStoreWithUpdateHistoryIndex() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "update-history", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
        )

        runDataStoreTests(dataStore)

        dataStore.close()
    }

    @Test
    fun testOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "any-value-flow-sorted-value", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
        )

        try {
            runDataStoreTests(dataStore, "executeOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame")
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun tableScanContinuesAcrossMultipleBatches() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "paged-table-scan", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = false,
        )

        try {
            val values = Array(700) { index ->
                Log(
                    message = "paged-$index",
                    timestamp = LocalDateTime(2024, 1, 1, 0, index / 60, index % 60)
                )
            }
            dataStore.execute(Log.add(*values)).statuses.forEach {
                assertIs<AddSuccess<Log>>(it)
            }

            val scannedValues = mutableListOf<ValuesWithMetaData<Log>>()
            var cursor: ScanCursor? = null
            do {
                val response = dataStore.execute(Log.scan(limit = 100u, cursor = cursor))
                scannedValues.addAll(response.values)
                cursor = response.nextCursor
            } while (cursor != null)

            assertEquals(700, scannedValues.size)
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun closeAbortsBlockedFoundationDbFutureBeforeJoiningStoreScope() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "close-blocked-fdb-future", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
        )
        val started = CompletableDeferred<Unit>()
        val watchKey = packKey(dataStore.getTableDirs(1u).modelPrefix, byteArrayOf(127))
        val blocked = dataStore.launch(Dispatchers.Default) {
            started.complete(Unit)
            val _ = runCatching {
                // The tracker owns futures returned from runAsync and can cancel them during close.
                dataStore.tc.runAsync { transaction -> transaction.watch(watchKey) }.awaitResult()
            }
        }

        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000.milliseconds) { started.await() }
        }
        delay(100.milliseconds)
        val closeFailure = runCatching {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(6_000.milliseconds) { dataStore.close() }
            }
        }.exceptionOrNull()
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(6_000.milliseconds) { blocked.join() }
        }

        assertNull(closeFailure, "close must abort the FDB future before waiting for its coroutine")
    }
}

private object UnusedBackupWriter : DataStoreBackupWriter {
    override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
    override suspend fun write(chunk: DataStoreBackupChunk) = Unit
    override suspend fun complete() = Unit
}
