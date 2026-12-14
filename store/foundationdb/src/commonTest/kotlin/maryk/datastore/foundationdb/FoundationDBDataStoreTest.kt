package maryk.datastore.foundationdb

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import maryk.core.clock.HLC
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationException
import maryk.core.models.key
import maryk.core.properties.definitions.string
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
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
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
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.foundationdb.Range
import maryk.foundationdb.tuple.Tuple
import maryk.test.models.Log
import maryk.test.models.ModelV1
import maryk.test.models.ModelV2
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private object ClockTargetModel : RootDataModel<ClockTargetModel>() {
    val value by string(1u)
}

class FoundationDBDataStoreTest {
    // The full contract combines many cases; its helper still limits each case phase to one minute.
    private val fullContractTimeout = 5.minutes
    @Test
    fun committedReceiptWithTrailingReadsIsADurableHistoryCheckpoint() = runTest(timeout = 3.minutes) {
        val path = listOf("maryk", "receipt-clock", Uuid.random().toString())
        val model = SimpleMarykModel
        suspend fun open() = FoundationDBDataStore.open(
            directoryPath = path, dataModelsById = mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(clusterUpdateLogPollInterval = 60.seconds),
        )
        fun key(value: Byte) = model.key(ByteArray(model.Meta.keyByteSize) { value })
        val original = open()
        val peer = open()
        val checkpoint = try {
            val future = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u).timestamp
            original.processUpdate(UpdateResponse(model, AdditionUpdate(
                key(1), future, future, 0, false, model.create { value with "haha future seed" },
            )))
            val add = model.add(key(2) to model.create { value with "haha transaction write" })
            val request = TransactionRequest("ordered-clock", listOf(add) + List(20) { model.get(key(2)) }, commit = true)
            val response = original.executeTransaction(request)
            assertEquals(TransactionStatus.Committed, response.status)
            val version = assertNotNull(response.version)
            assertEquals(version, original.runTransaction { original.clockWatermarks.readMaximum(it) })
            val peerChange = assertIs<ChangeSuccess<*>>(peer.execute(
                model.change(key(2).change(Change(model.ref { value } with "haha changed by peer"))),
            ).statuses.single())
            assertTrue(peerChange.version > version)
            assertTrue(peer.execute(model.scanUpdateHistory(fromVersion = version)).updates.any { it.version == peerChange.version })
            val sameConnection = assertIs<AddSuccess<*>>(
                original.execute(model.add(key(3) to model.create { value with "haha immediate next write" })).statuses.single(),
            )
            assertTrue(sameConnection.version > version)
            version
        } finally {
            peer.close()
            original.close()
        }
        val reopened = open()
        try {
            val later = assertIs<AddSuccess<*>>(
                reopened.execute(model.add(key(4) to model.create { value with "haha resumed next write" })).statuses.single(),
            )
            assertTrue(reopened.execute(model.scanUpdateHistory(fromVersion = checkpoint)).updates.any { it.version == later.version })
        } finally {
            reopened.close()
        }
    }

    @Test
    fun incompatibleOpenDoesNotReserveAnUninitializedModelId() = runTest(timeout = 3.minutes) {
        val path = listOf("maryk", "test", "uninitialized-model-id", Uuid.random().toString())
        suspend fun open(models: Map<UInt, IsRootDataModel>) =
            FoundationDBDataStore.open(directoryPath = path, dataModelsById = models)
        open(mapOf(1u to ModelV1)).close()
        assertFailsWith<MigrationException> {
            open(mapOf(1u to ModelV2, 2u to Log)).close()
        }
        open(mapOf(1u to ModelV1, 2u to SimpleMarykModel)).close()
    }
    @Test
    fun reopenWithFewerModelsAdvancesPastStoreClock() = runTest(timeout = 3.minutes) {
        for (logging in listOf(false, true)) {
            val path = listOf("maryk", "test", "store-clock-floor", Uuid.random().toString())
            val future = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u).timestamp
            val original = FoundationDBDataStore.open(
                directoryPath = path,
                dataModelsById = mapOf(1u to SimpleMarykModel, 2u to ClockTargetModel),
                clusterUpdateLogConfiguration = clockTestLogConfiguration(logging, "original"),
            )
            try {
                val key = writeFutureClockVersion(original, future)
                assertEquals(future, original.execute(SimpleMarykModel.get(key)).values.single().lastVersion)
                assertEquals(future, original.runTransaction { original.clockWatermarks.readMaximum(it) })
                original.runTransaction { transaction ->
                    val clock = original.rootDirectory.open(transaction, listOf("__updates__", "v1", "hlc_max")).awaitResult()
                    val rows = transaction.getRange(Range.startsWith(clock.pack())).asList().awaitResult()
                    assertContentEquals(
                        clock.pack() + Tuple.from(shardForModelKey(1u, key.bytes, 64)).pack(),
                        rows.single().key,
                    )
                }
            } finally {
                original.close()
            }

            // Changing the logging mode does not change which clock is available on startup.
            val reopened = FoundationDBDataStore.open(
                directoryPath = path,
                dataModelsById = mapOf(2u to ClockTargetModel),
                clusterUpdateLogConfiguration = clockTestLogConfiguration(!logging, "reopened"),
            )
            try {
                assertTrue(addClockTarget(reopened) > future)
            } finally {
                reopened.close()
            }
        }
    }

    @Test
    fun liveStoreClockSyncWorksWithEitherLoggingMode() = runTest(timeout = 3.minutes) {
        for (writerLogging in listOf(false, true)) {
            for (readerLogging in listOf(false, true)) {
                val path = listOf("maryk", "test", "store-clock-sync", Uuid.random().toString())
                val writer = FoundationDBDataStore.open(
                    directoryPath = path,
                    dataModelsById = mapOf(1u to SimpleMarykModel),
                    clusterUpdateLogConfiguration = clockTestLogConfiguration(writerLogging, "writer"),
                )
                try {
                    val reader = FoundationDBDataStore.open(
                        directoryPath = path,
                        dataModelsById = mapOf(2u to ClockTargetModel),
                        clusterUpdateLogConfiguration = clockTestLogConfiguration(readerLogging, "reader"),
                    )
                    try {
                        val future = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u).timestamp
                        assertTrue(reader.observedStoreClock < future)
                        writeFutureClockVersion(writer, future)
                        // The reader has no listener and doesn't configure the written model.
                        withContext(Dispatchers.Default) {
                            withTimeout(10_000) {
                                while (reader.observedStoreClock < future) delay(20)
                            }
                        }
                        assertTrue(addClockTarget(reader) > future)
                    } finally {
                        reader.close()
                    }
                } finally {
                    writer.close()
                }
            }
        }
    }

    private fun clockTestLogConfiguration(logging: Boolean, consumerId: String) =
        FoundationDBClusterUpdateLogConfiguration(
            enableClusterUpdateLog = logging,
            clusterUpdateLogConsumerId = consumerId,
            clusterUpdateLogShardCount = 3,
        )

    private suspend fun writeFutureClockVersion(store: FoundationDBDataStore, version: ULong): Key<SimpleMarykModel> {
        val values = SimpleMarykModel.create { value with "ha future replicated write" }
        val key = Key<SimpleMarykModel>(ByteArray(16) { 42 })
        store.processUpdate(
            UpdateResponse(
                SimpleMarykModel,
                AdditionUpdate(
                    key = key,
                    version = version,
                    firstVersion = version,
                    insertionIndex = 0,
                    isDeleted = false,
                    values = values,
                ),
            ),
        )
        return key
    }

    private suspend fun addClockTarget(store: FoundationDBDataStore): ULong =
        assertIs<AddSuccess<ClockTargetModel>>(
            store.execute(ClockTargetModel.add(ClockTargetModel.create { value with "after clock sync" })).statuses.single(),
        ).version

    @Test
    fun migratesLegacyClockOfOmittedModelsAndClearsLegacyWatermarks() = runTest(timeout = 3.minutes) {
        for (clusterClockIsHigher in listOf(false, true)) {
            val path = listOf("maryk", "test", "legacy-clock-layout", Uuid.random().toString())
            val models = mapOf(1u to SimpleMarykModel, 2u to ClockTargetModel)
            val local = HLC(HLC().toPhysicalUnixTime() + 60_000uL, 0u).timestamp
            val cluster = if (clusterClockIsHigher) local + 1uL else local - 1uL
            val expected = maxOf(local, cluster)
            val oldClockPrefix = byteArrayOf(12)
            val clockPath = listOf("__updates__", "v1", "hlc_max")
            val seed = FoundationDBDataStore.open(directoryPath = path, dataModelsById = models)
            val sourcePrefix = seed.getTableDirs(1u).modelPrefix
            val seededKey = try {
                val key = writeFutureClockVersion(seed, local)
                seed.runTransaction { transaction ->
                    val clock = seed.rootDirectory.open(transaction, clockPath).awaitResult().pack()
                    transaction.clear(seed.clockWatermarks.layoutKey)
                    transaction.clear(Range.startsWith(clock))
                    for (bucket in 0..256) {
                        transaction.set(clock + Tuple.from(bucket).pack(), HLC.toStorageBytes(HLC(
                            if (bucket == 256) cluster else local - 2uL,
                        )))
                    }
                    for (id in models.keys) {
                        val prefix = seed.getTableDirs(id).modelPrefix
                        transaction.set(packKey(prefix, StorageMaintenanceMetadataKey), byteArrayOf(2, 3))
                    }
                    transaction.set(packKey(sourcePrefix, oldClockPrefix + byteArrayOf(0)), HLC.toStorageBytes(HLC(local)))
                }
                key
            } finally {
                seed.close()
            }

            val migrated = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(2u to ClockTargetModel))
            val next = try {
                migrated.runTransaction { transaction ->
                    assertEquals(expected, migrated.clockWatermarks.readMaximum(transaction))
                    assertTrue(transaction.getRange(Range.startsWith(packKey(sourcePrefix, oldClockPrefix)))
                        .asList().awaitResult().isEmpty())
                    assertContentEquals(byteArrayOf(2, 2), transaction.get(packKey(sourcePrefix, StorageMaintenanceMetadataKey)).awaitResult())
                }
                val version = addClockTarget(migrated)
                assertTrue(version > expected)
                if (clusterClockIsHigher) migrated.runTransaction { transaction ->
                    // Recreate the durable state after publication but before legacy cleanup.
                    val metadata = migrated.rootDirectory.open(transaction, StorageFormatDirectoryPath).awaitResult().pack()
                    transaction.set(packKey(metadata, "maryk.clock/legacy-cleanup".encodeToByteArray()), byteArrayOf(1))
                    transaction.set(packKey(sourcePrefix, oldClockPrefix + byteArrayOf(0)), HLC.toStorageBytes(HLC(local)))
                }
                version
            } finally {
                migrated.close()
            }
            val reopened = FoundationDBDataStore.open(directoryPath = path, dataModelsById = models)
            try {
                assertEquals(local, reopened.execute(SimpleMarykModel.get(seededKey)).values.single().lastVersion)
                reopened.runTransaction { transaction ->
                    assertEquals(next, reopened.clockWatermarks.readMaximum(transaction))
                    assertTrue(transaction.getRange(Range.startsWith(packKey(sourcePrefix, oldClockPrefix)))
                        .asList().awaitResult().isEmpty())
                }
                assertTrue(addClockTarget(reopened) > next)
            } finally {
                reopened.close()
            }
        }
    }

    @Test
    fun existingStoreWithMissingClockLayoutFailsClosed() = runTest(timeout = 3.minutes) {
        val path = listOf("maryk", "test", "missing-clock-layout", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to SimpleMarykModel))
        val original = open()
        try {
            original.runTransaction { it.clear(original.clockWatermarks.layoutKey) }
        } finally {
            original.close()
        }
        val error = assertFailsWith<StorageException> { open().close() }
        assertContains(error.message.orEmpty(), "FoundationDB clock layout is unsupported")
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
    fun testDataStore() = runTest(timeout = fullContractTimeout) {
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
    fun testDataStoreWithKeepAllVersions() = runTest(timeout = fullContractTimeout) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "history", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
            keepAllVersions = true,
        )

        runDataStoreTests(dataStore)

        dataStore.close()
    }

    @Test
    fun testDataStoreWithUpdateHistoryIndex() = runTest(timeout = fullContractTimeout) {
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
    fun closeFromACanceledCallerCompletesNativeCleanup() = runTest(timeout = 3.minutes) {
        val dataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "close-canceled-caller", Uuid.random().toString()),
            dataModelsById = dataModelsForTests,
        )
        val started = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Result<Unit>>()
        try {
            val caller = launch {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    closed.complete(runCatching { dataStore.close() })
                }
            }
            started.await()
            caller.cancelAndJoin()
            closed.await().getOrThrow()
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
