@file:Suppress("unused")

package maryk.datastore.rocksdb

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.MigrationLease
import maryk.core.models.migration.MigrationOutcome
import maryk.core.models.migration.MigrationPhase
import maryk.core.models.migration.MigrationRetryPolicy
import maryk.core.models.migration.MigrationRuntimeState
import maryk.core.models.migration.MigrationState
import maryk.core.models.migration.MigrationStateStatus
import maryk.core.models.migration.NoopMigrationLease
import maryk.datastore.rocksdb.metadata.LEGACY_INDEX_KEY_FORMAT_VERSION
import maryk.datastore.rocksdb.metadata.StoreMeta
import maryk.datastore.rocksdb.metadata.writeStoreMetaFile
import maryk.datastore.rocksdb.metadata.readMetaFile
import maryk.datastore.rocksdb.metadata.readStoreMetaFile
import maryk.datastore.rocksdb.model.RocksDBLocalMigrationLease
import maryk.datastore.rocksdb.model.modelDefinitionKey
import maryk.datastore.rocksdb.model.modelDependentsDefinitionKey
import maryk.datastore.rocksdb.model.modelInitializationNameKey
import maryk.datastore.rocksdb.model.modelMigrationStateKey
import maryk.datastore.rocksdb.model.modelNameKey
import maryk.datastore.rocksdb.model.modelVersionKey
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.reference
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.createTestDBFolder
import maryk.datastore.test.dataModelsForTests
import maryk.deleteFolder
import maryk.test.models.ModelV1
import maryk.test.models.ModelV1_1
import maryk.test.models.ModelV2
import maryk.test.models.ModelV2ExtraIndex
import maryk.test.models.ModelWithDependents
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.text.CharacterCodingException
import kotlin.time.Duration.Companion.milliseconds

private object SeedWritingModel : RootDataModel<SeedWritingModel>(name = "SeedSchemaFence") {
    val value by string(1u)
}
private object SeedIncorrectModel : RootDataModel<SeedIncorrectModel>(name = "SeedSchemaFence") {
    val value by number(1u, type = SInt32)
}
private object EarlySeedModel : RootDataModel<EarlySeedModel>(name = "EarlySeed") {
    val value by string(1u)
}
private object CompatibleSeedSource : RootDataModel<CompatibleSeedSource>(name = "CompatibleSeed", version = Version(1)) {
    val label by string(1u)
}
private object CompatibleSeedNumber : RootDataModel<CompatibleSeedNumber>(name = "CompatibleSeed", version = Version(1, 2)) {
    val label by string(1u)
    val added by number(2u, type = UInt32, required = false)
}
private object CompatibleSeedText : RootDataModel<CompatibleSeedText>(name = "CompatibleSeed", version = Version(1, 1)) {
    val label by string(1u)
    val added by string(2u, required = false)
}
private object ReplacementNameModel : RootDataModel<ReplacementNameModel>(name = "Broken\uFFFDName") {
    val value by string(1u)
}

class RocksDBDataStoreMigrationTest {
    @Test
    fun malformedStoredModelNameCannotMatchAReplacementCharacter() = runTest {
        val path = createTestDBFolder("malformedStoredModelName")
        try {
            val store = RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to ReplacementNameModel))
            try {
                val malformed = "Broken".encodeToByteArray() + byteArrayOf(0xff.toByte()) + "Name".encodeToByteArray()
                store.db.put(store.getColumnFamilies(1u).model, modelNameKey, malformed)
            } finally {
                store.close()
            }
            assertFailsWith<CharacterCodingException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to ReplacementNameModel)).close()
            }
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun initializationCanWriteAnotherUnpublishedModelAndResumeAfterInterruption() = runTest {
        for (interrupt in listOf(false, true)) {
            val path = createTestDBFolder("crossModelSeed-$interrupt")
            val target = SeedWritingModel
            val models = mapOf(1u to EarlySeedModel, 2u to target)
            val values = target.create { value with "cross-model seed" }
            val key = target.key(values)
            try {
                suspend fun firstOpen() = RocksDBDataStore.open(
                    relativePath = path,
                    dataModelsById = models,
                    versionUpdateHandler = { store, _, model ->
                        if (model === EarlySeedModel) {
                            assertIs<AddSuccess<*>>(store.execute(target.add(key to values)).statuses.single())
                            if (interrupt) error("Interrupted after cross-model seed")
                        }
                    },
                ).close()
                if (interrupt) {
                    assertFailsWith<IllegalStateException> { firstOpen() }
                    assertFailsWith<MigrationException> {
                        RocksDBDataStore.open(
                            relativePath = path,
                            dataModelsById = mapOf(1u to EarlySeedModel, 2u to SeedIncorrectModel),
                            versionUpdateHandler = { _, _, _ -> error("An incompatible target must stop all hooks") },
                        ).close()
                    }
                    RocksDBDataStore.open(
                        relativePath = path,
                        dataModelsById = models,
                        versionUpdateHandler = { store, _, _ ->
                            assertEquals("cross-model seed", store.execute(target.get(key)).values.single().values { value })
                        },
                    ).close()
                } else {
                    firstOpen()
                }
                val reopened = RocksDBDataStore.open(relativePath = path, dataModelsById = models)
                try {
                    assertEquals("cross-model seed", reopened.execute(target.get(key)).values.single().values { value })
                } finally { reopened.close() }
            } finally { deleteFolder(path) }
        }
    }

    @Test
    fun interruptedCompatibleHookRejectsAlternativeSchemaAndResumesOriginalTarget() = runTest {
        val path = createTestDBFolder("compatibleSeedSchemaFence")
        val target = CompatibleSeedNumber
        val targetModels = mapOf(1u to target)
        val values = target.create { label with "numeric seed"; added with 314u }
        val key = target.key(values)
        try {
            RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to CompatibleSeedSource)).close()
            assertFailsWith<IllegalStateException> {
                RocksDBDataStore.open(
                    relativePath = path,
                    dataModelsById = targetModels,
                    versionUpdateHandler = { store, _, _ ->
                        assertIs<AddSuccess<*>>(store.execute(target.add(key to values)).statuses.single())
                        error("Interrupted compatible hook")
                    },
                ).close()
            }
            assertFailsWith<MigrationException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to CompatibleSeedText)).close()
            }
            val reopened = RocksDBDataStore.open(relativePath = path, dataModelsById = targetModels)
            try {
                assertEquals(314u, reopened.execute(target.get(key)).values.single().values { added })
            } finally { reopened.close() }
        } finally { deleteFolder(path) }
    }

    @Test
    fun missingDirectoryAndSchemaCannotBindSurvivingRecordsToAnotherSchema() = runTest {
        val path = createTestDBFolder("missingDirectoryAndSchema")
        val model = SeedWritingModel
        try {
            val store = RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to model))
            try {
                val record = assertIs<AddSuccess<*>>(
                    store.execute(model.add(model.create { value with "ABCD" })).statuses.single()
                )
                val families = store.getColumnFamilies(1u)
                store.db.delete(families.keys, record.key.bytes)
                for (key in listOf(modelNameKey, modelVersionKey, modelDefinitionKey, modelDependentsDefinitionKey)) {
                    store.db.delete(families.model, key)
                }
            } finally {
                store.close()
            }
            val failure = assertFailsWith<MigrationException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to SeedIncorrectModel)).close()
            }
            assertTrue(failure.message.orEmpty().contains("Recover its writing schema"))
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun interruptedInitialSeedRequiresItsOriginalSchema() = runTest {
        val path = createTestDBFolder("initialSeedSchemaFence")
        val model = SeedWritingModel
        val models = mapOf(1u to model)
        val values = model.create { value with "ABCD" }
        val key = model.key(values)
        assertFailsWith<IllegalStateException> {
            RocksDBDataStore.open(
                relativePath = path, dataModelsById = models,
                versionUpdateHandler = { store, _, _ ->
                    assertIs<AddSuccess<*>>(store.execute(model.add(key to values)).statuses.single())
                    error("Interrupted after writing the seed")
                },
            )
        }
        assertFailsWith<MigrationException> {
            RocksDBDataStore.open(
                relativePath = path, dataModelsById = mapOf(1u to SeedIncorrectModel),
                versionUpdateHandler = { _, _, _ -> error("Incompatible hook must not run") },
            ).close()
        }
        assertFailsWith<MigrationException> {
            RocksDBDataStore.open(relativePath = path, dataModelsById = models).close()
        }
        RocksDBDataStore.open(
            relativePath = path, dataModelsById = models,
            versionUpdateHandler = { store, _, _ ->
                assertEquals("ABCD", store.execute(model.get(key)).values.single().values { value })
            },
        ).close()
        val reopened = RocksDBDataStore.open(relativePath = path, dataModelsById = models)
        try {
            assertEquals("ABCD", reopened.execute(model.get(key)).values.single().values { value })
        } finally {
            reopened.close()
        }
    }

    @Test
    fun interruptedInitialSeedCannotRebindTheModelUnderAnotherId() = runTest {
        for (keepNameReservation in listOf(true, false)) {
            val path = createTestDBFolder("interruptedModelIdReservation")
            val model = SeedWritingModel
            val initial = mapOf(1u to SimpleMarykModel)
            val original = initial + (2u to model)
            val values = model.create { value with "retained seed" }
            val key = model.key(values)
            try {
                RocksDBDataStore.open(relativePath = path, dataModelsById = initial).close()
                assertFailsWith<IllegalStateException> {
                    RocksDBDataStore.open(
                        relativePath = path,
                        dataModelsById = original,
                        versionUpdateHandler = { store, _, _ ->
                            assertIs<AddSuccess<*>>(store.execute(model.add(key to values)).statuses.single())
                            if (!keepNameReservation) {
                                store.db.delete(store.getColumnFamilies(2u).model, modelInitializationNameKey)
                            }
                            error("Interrupted after writing the seed")
                        },
                    ).close()
                }
                RocksDBDataStore.open(relativePath = path, dataModelsById = initial).close()
                assertFailsWith<MigrationException> {
                    RocksDBDataStore.open(relativePath = path, dataModelsById = initial + (3u to model)).close()
                }
                RocksDBDataStore.open(
                    relativePath = path,
                    dataModelsById = original,
                    versionUpdateHandler = { store, _, _ ->
                        assertEquals("retained seed", store.execute(model.get(key)).values.single().values { value })
                    },
                ).close()
                val reopened = RocksDBDataStore.open(relativePath = path, dataModelsById = original)
                try {
                    assertEquals("retained seed", reopened.execute(model.get(key)).values.single().values { value })
                } finally {
                    reopened.close()
                }
            } finally {
                deleteFolder(path)
            }
        }
    }

    @Test
    fun publishedSchemaProtectsItsIdWhenTheSidecarLags() = runTest {
        val path = createTestDBFolder("publishedModelIdReservation")
        val model = SeedWritingModel
        val initial = mapOf(1u to SimpleMarykModel)
        val original = initial + (2u to model)
        val values = model.create { value with "published seed" }
        val key = model.key(values)
        try {
            val store = RocksDBDataStore.open(relativePath = path, dataModelsById = original)
            try {
                assertIs<AddSuccess<*>>(store.execute(model.add(key to values)).statuses.single())
            } finally {
                store.close()
            }
            val meta = readStoreMetaFile(path)
            writeStoreMetaFile(path, meta.copy(models = meta.models - 2u))
            assertFailsWith<StorageException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = initial + (3u to model)).close()
            }
            val reopened = RocksDBDataStore.open(relativePath = path, dataModelsById = original)
            try {
                assertEquals("published seed", reopened.execute(model.get(key)).values.single().values { value })
            } finally {
                reopened.close()
            }
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun reopeningCannotRegisterAnExistingModelNameUnderAnotherId() = runTest {
        val path = createTestDBFolder("model-id-reassignment")
        try {
            RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to ModelV1)).close()
            assertFailsWith<StorageException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(8u to ModelV1),
                    versionUpdateHandler = { _, _, _ -> error("Unexpected version hook") }).close()
            }
            RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to ModelV1)).close()
            assertEquals(setOf(1u), readMetaFile(path).keys)
        } finally { deleteFolder(path) }
    }


    @Test
    fun dependentNewModelVersionHookCanReadOwnModel() = runTest {
        val path = createTestDBFolder("dependentNewModelVersionHook")
        RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(2u to Phase6OrderBaseV1)).close()
        val releaseMigration = CompletableDeferred<Unit>()
        val dependentHookCompleted = CompletableDeferred<Unit>()
        val store = RocksDBDataStore.open(
            relativePath = path,
            dataModelsById = mapOf(2u to Phase6OrderBaseV2, 1u to Phase6OrderDependentV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = -1L,
                continueMigrationsInBackground = true,
                migrationHandler = { releaseMigration.await(); MigrationOutcome.Success },
            ),
            versionUpdateHandler = { currentStore, _, model ->
                if (model.Meta.name == Phase6OrderDependentV2.Meta.name) {
                    currentStore.execute(Phase6OrderDependentV2.scan(allowTableScan = true))
                    dependentHookCompleted.complete(Unit)
                }
            },
        )
        try {
            releaseMigration.complete(Unit)
            withContext(Dispatchers.Default) {
                withTimeout(5_000) { store.awaitMigration(1u) }
                withTimeout(5_000) { dependentHookCompleted.await() }
            }
        } finally {
            releaseMigration.complete(Unit)
            store.close()
            deleteFolder(path)
        }
    }

    class CustomException : Error()

    @Test
    fun canceledCloseReleasesNativeResources() = runTest {
        val path = createTestDBFolder("canceledClose")
        val store = RocksDBDataStore.open(
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1),
        )

        try {
            launch {
                currentCoroutineContext()[Job]?.cancel()
                store.close()
            }.join()

            RocksDBDataStore.open(
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV1_1),
            ).close()
        } finally {
            store.closeResources()
            deleteFolder(path)
        }
    }

    @Test
    fun openingRejectsInvalidPersistedStateBeforeBackgroundWork() = runTest {
        val invalidStates = listOf(
            "malformed" to "not migration state".encodeToByteArray(),
            "mismatched" to MigrationState(
                migrationId = "Model:1.0->2.0",
                phase = MigrationPhase.Backfill,
                status = MigrationStateStatus.Retry,
                attempt = 1u,
                fromVersion = "1.0",
                toVersion = "2.0",
            ).toPersistedBytes(),
        )

        for ((name, state) in invalidStates) {
            val path = createTestDBFolder("migrationInvalidState$name")
            val initialStore = RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV1_1),
            )
            initialStore.db.put(initialStore.getColumnFamilies(1u).model, modelMigrationStateKey, state)
            initialStore.close()

            assertFailsWith<MigrationException> {
                RocksDBDataStore.open(
                    keepAllVersions = true,
                    relativePath = path,
                    dataModelsById = mapOf(1u to ModelV2),
                    migrationConfiguration = MigrationConfiguration(
                        migrationLease = NoopMigrationLease,
                        migrationStartupBudgetMs = -1L,
                        continueMigrationsInBackground = true,
                        migrationHandler = { MigrationOutcome.Success },
                    )
                )
            }
            deleteFolder(path)
        }
    }

    @Test
    fun testComplexMigrationCheckWithNoChange() = runTest {
        val path = createTestDBFolder("migrationWithDepsNoChange")
        var dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = dataModelsForTests
        )

        dataStore.close()

        dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = dataModelsForTests
        )

        dataStore.close()

        deleteFolder(path)
    }

    @Test
    fun freshStoreVersionUpdateHandlerCanWriteAfterIndexKeyFormatIsReady() = runTest {
        val path = createTestDBFolder("freshStoreVersionUpdateWrite")
        var seeded = false
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            versionUpdateHandler = { store, oldModel, _ ->
                assertNull(oldModel)
                val response = store.execute(
                    ModelV2.add(
                        ModelV2.create { value with "haSeed"; newNumber with 1 },
                    )
                )
                assertIs<AddSuccess<ModelV2>>(response.statuses.single())
                seeded = true
            },
        )

        try {
            assertTrue(seeded)
        } finally {
            dataStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun testMigration() = runTest {
        val path = createTestDBFolder("migration")
        var didRunUpdateHandler = false

        var dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                1u to ModelV1,
            ),
            versionUpdateHandler = { _, oldModel, newModel ->
                didRunUpdateHandler = true
                assertNull(oldModel)
                assertEquals(ModelV1, newModel)
            }
        )

        assertTrue { didRunUpdateHandler }

        dataStore.close()

        didRunUpdateHandler = false

        dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                1u to ModelV1_1,
            ),
            versionUpdateHandler = { _, oldModel, newModel ->
                didRunUpdateHandler = true
                assertNotNull(oldModel)
                assertEquals(ModelV1_1, newModel)
            }
        )

        assertTrue { didRunUpdateHandler }

        dataStore.close()

        assertFailsWith<MigrationException> {
            // Missing migration handler so will throw exception
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(
                    1u to ModelV2,
                ),
                migrationConfiguration = MigrationConfiguration(
                    migrationHandler = null,
                )
            )
        }

        assertFailsWith<CustomException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(
                    1u to ModelV2,
                ),
                migrationConfiguration = MigrationConfiguration(
                    migrationHandler = { context ->
                        val storedDataModel = context.storedDataModel
                        val newDataModel = context.newDataModel
                        assertEquals(ModelV2, newDataModel)
                        assertEquals(ModelV1_1.Meta.version, storedDataModel.Meta.version)
                        // Should throw this exception to proof it is entering this handler
                        throw CustomException()
                    },
                )
            )
        }

        deleteFolder(path)
    }

    @Test
    fun migrationRunsAllPhaseHooksInOrder() = runTest {
        val path = createTestDBFolder("migrationHookPhases")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val phases = mutableListOf<String>()
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationExpandHandler = { _ ->
                    phases += "expand"
                    MigrationOutcome.Success
                },
                migrationHandler = { _ ->
                    phases += "backfill"
                    MigrationOutcome.Success
                },
                migrationVerifyHandler = { _ ->
                    phases += "verify"
                    MigrationOutcome.Success
                },
                migrationContractHandler = { _ ->
                    phases += "contract"
                    MigrationOutcome.Success
                },
            )
        ).close()

        assertEquals(listOf("expand", "backfill", "verify", "contract"), phases)

        deleteFolder(path)
    }

    @Test
    fun migrationCanRunWithExpandHandlerOnly() = runTest {
        val path = createTestDBFolder("migrationExpandOnly")

        try {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV1_1),
            ).close()

            var expandCalls = 0
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationExpandHandler = {
                        expandCalls++
                        MigrationOutcome.Success
                    },
                ),
            ).close()

            assertEquals(1, expandCalls)
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun finalizationFailureResumesWithoutRerunningCompletedPhases() = runTest {
        val path = createTestDBFolder("migrationFinalizationResume")
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1),
        ).close()

        val phaseCalls = mutableListOf<String>()
        val migrationConfiguration = MigrationConfiguration<RocksDBDataStore>(
            migrationExpandHandler = {
                phaseCalls += "expand"
                MigrationOutcome.Success
            },
            migrationHandler = {
                phaseCalls += "backfill"
                MigrationOutcome.Success
            },
            migrationVerifyHandler = {
                phaseCalls += "verify"
                MigrationOutcome.Success
            },
            migrationContractHandler = {
                phaseCalls += "contract"
                MigrationOutcome.Success
            },
        )

        assertFailsWith<CustomException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = migrationConfiguration,
                versionUpdateHandler = { _, oldModel, _ ->
                    if (oldModel != null) throw CustomException()
                },
            )
        }

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = migrationConfiguration,
        ).close()

        assertEquals(listOf("expand", "backfill", "verify", "contract"), phaseCalls)
        deleteFolder(path)
    }

    @Test
    fun startupFinalizerCanUseStartedStore() = runTest {
        val path = createTestDBFolder("migrationFinalizerStartedStore")
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1),
        ).close()

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationHandler = { MigrationOutcome.Success },
            ),
            versionUpdateHandler = { store, oldModel, _ ->
                if (oldModel != null) {
                    withContext(Dispatchers.Default.limitedParallelism(1)) {
                        withTimeout(5_000.milliseconds) {
                            store.execute(ModelV2.scan(order = ModelV2.ref { value }.ascending()))
                        }
                    }
                }
            },
        ).close()

        deleteFolder(path)
    }

    @Test
    fun startupMigrationHandlerCanUseItsStoreApi() = runTest {
        val path = createTestDBFolder("migrationHandlerStoreApiStartup")
        val initialStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1),
        )
        val key = assertIs<AddSuccess<ModelV1_1>>(
            initialStore.execute(
                ModelV1_1.add(ModelV1_1.create { value with "ha-startup"; newNumber with 1 })
            ).statuses.single()
        ).key
        initialStore.close()
        val migratedKey = Key<ModelV2>(key.bytes)

        val migratedStore = withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000.milliseconds) {
                RocksDBDataStore.open(
                    keepAllVersions = true,
                    relativePath = path,
                    dataModelsById = mapOf(1u to ModelV2),
                    migrationConfiguration = MigrationConfiguration(
                        migrationHandler = { context ->
                            assertEquals(
                                1,
                                context.store.execute(ModelV2.get(migratedKey)).values.single().values { newNumber },
                            )
                            val response = context.store.execute(
                                ModelV2.change(migratedKey.change(Change(ModelV2.ref { newNumber } with 2)))
                            )
                            assertIs<ChangeSuccess<ModelV2>>(response.statuses.single())
                            MigrationOutcome.Success
                        },
                    ),
                )
            }
        }

        try {
            assertEquals(2, migratedStore.execute(ModelV2.get(migratedKey)).values.single().values { newNumber })
        } finally {
            migratedStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun backgroundMigrationHandlerCanUseItsStoreApi() = runTest {
        val path = createTestDBFolder("migrationHandlerStoreApiBackground")
        val initialStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1),
        )
        val key = assertIs<AddSuccess<ModelV1_1>>(
            initialStore.execute(
                ModelV1_1.add(ModelV1_1.create { value with "ha-background"; newNumber with 1 })
            ).statuses.single()
        ).key
        initialStore.close()
        val migratedKey = Key<ModelV2>(key.bytes)

        val migratedStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = -1L,
                continueMigrationsInBackground = true,
                migrationHandler = { context ->
                    assertEquals(
                        1,
                        context.store.execute(ModelV2.get(migratedKey)).values.single().values { newNumber },
                    )
                    val response = context.store.execute(
                        ModelV2.change(migratedKey.change(Change(ModelV2.ref { newNumber } with 3)))
                    )
                    assertIs<ChangeSuccess<ModelV2>>(response.statuses.single())
                    MigrationOutcome.Success
                },
            ),
        )

        try {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) {
                    migratedStore.awaitMigration(1u)
                }
            }
            assertEquals(3, migratedStore.execute(ModelV2.get(migratedKey)).values.single().values { newNumber })
        } finally {
            migratedStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun expandAndContractHooksSupportRetryAndPartial() = runTest {
        val path = createTestDBFolder("migrationHookPhasesRetry")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        var expandCalls = 0
        var contractCalls = 0
        val phases = mutableListOf<String>()

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationExpandHandler = { _ ->
                    phases += "expand"
                    expandCalls += 1
                    if (expandCalls == 1) MigrationOutcome.Retry(retryAfterMs = 1) else MigrationOutcome.Success
                },
                migrationHandler = { _ ->
                    phases += "backfill"
                    MigrationOutcome.Success
                },
                migrationVerifyHandler = { _ ->
                    phases += "verify"
                    MigrationOutcome.Success
                },
                migrationContractHandler = { _ ->
                    phases += "contract"
                    contractCalls += 1
                    if (contractCalls == 1) MigrationOutcome.Partial() else MigrationOutcome.Success
                },
            )
        ).close()

        assertEquals(listOf("expand", "expand", "backfill", "verify", "contract", "contract"), phases)

        deleteFolder(path)
    }

    @Test
    fun testMigrationWithDependents() = runTest {
        val path = createTestDBFolder("migrationWithDeps")
        var dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                1u to ModelWithDependents,
            )
        )

        dataStore.close()

        dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                1u to ModelWithDependents,
            )
        )

        dataStore.close()

        deleteFolder(path)
    }

    @Test
    fun testMigrationWithIndex() = runTest {
        val path = createTestDBFolder("migration2")
        var dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                1u to ModelV2,
            )
        )

        val addResult = dataStore.execute(
            ModelV2.add(
                ModelV2.create { value with "ha1"; newNumber with 100 },
                ModelV2.create { value with "ha2"; newNumber with 50 },
                ModelV2.create { value with "ha3"; newNumber with 3500 },
                ModelV2.create { value with "ha4"; newNumber with 1 },
            )
        )

        assertEquals(4, addResult.statuses.size)

        val keys = mutableListOf<Key<ModelV2>>()

        for (status in addResult.statuses) {
            assertIs<AddSuccess<ModelV2>>(status).apply {
                keys.add(key)
            }
        }

        val changeResult = dataStore.execute(
            ModelV2.change(
                keys[0].change(Change(ModelV2.ref { newNumber } with 40)),
                keys[1].change(Change(ModelV2.ref { newNumber } with 2000)),
                keys[2].change(Change(ModelV2.ref { newNumber } with 500)),
                keys[3].change(Change(ModelV2.ref { newNumber } with 990))
            )
        )

        for (status in changeResult.statuses) {
            assertIs<ChangeSuccess<ModelV2>>(status)
        }

        dataStore.close()

        dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                1u to ModelV2ExtraIndex,
            )
        )

        val scanResponse = dataStore.execute(
            ModelV2ExtraIndex.scan(
                order = ModelV2ExtraIndex.ref { newNumber }.ascending()
            )
        )

        assertEquals(4, scanResponse.values.size)

        assertEquals(40, scanResponse.values[0].values { newNumber })
        assertEquals(500, scanResponse.values[1].values { newNumber })
        assertEquals(990, scanResponse.values[2].values { newNumber })
        assertEquals(2000, scanResponse.values[3].values { newNumber })

        val historicScanResponse = dataStore.execute(
            ModelV2ExtraIndex.scan(
                order = ModelV2ExtraIndex.ref { newNumber }.descending(),
                toVersion = ULong.MAX_VALUE
            )
        )

        assertEquals(4, historicScanResponse.values.size)

        assertEquals(2000, historicScanResponse.values[0].values { newNumber })
        assertEquals(990, historicScanResponse.values[1].values { newNumber })
        assertEquals(500, historicScanResponse.values[2].values { newNumber })
        assertEquals(40, historicScanResponse.values[3].values { newNumber })

        dataStore.close()

        deleteFolder(path)
    }

    @Test
    fun failsWhenModelIdIsReusedForDifferentModelName() = runTest {
        val path = createTestDBFolder("migrationNameMismatch")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelWithDependents)
        ).close()

        assertFailsWith<StorageException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to SimpleMarykModel)
            )
        }

        deleteFolder(path)
    }

    @Test
    fun backgroundMigrationBlocksRequestsUntilDone() = runTest {
        val path = createTestDBFolder("migrationBackground")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val releaseMigration = kotlinx.coroutines.CompletableDeferred<Unit>()
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = -1L,
                continueMigrationsInBackground = true,
                persistMigrationAuditEvents = true,
                migrationHandler = { _ ->
                    releaseMigration.await()
                    MigrationOutcome.Success
                },
            )
        )

        repeat(50) {
            if (dataStore.pendingMigrations().containsKey(1u)) return@repeat
            delay(10.milliseconds)
        }
        assertTrue { dataStore.pendingMigrations().containsKey(1u) }
        assertEquals(MigrationRuntimeState.Running, dataStore.migrationStatus(1u).state)
        val runningStatus = dataStore.migrationStatuses()[1u]
        assertEquals(MigrationRuntimeState.Running, runningStatus?.state)
        val runningAttempt = runningStatus?.attempt
        assertTrue { runningAttempt == null || runningAttempt > 0u }

        assertFailsWith<RequestException> {
            dataStore.execute(
                ModelV2.add(
                    ModelV2.create {
                        value with "hablocked"
                        newNumber with 1
                    }
                )
            )
        }

        releaseMigration.complete(Unit)
        dataStore.awaitMigration(1u)
        assertEquals(MigrationRuntimeState.Idle, dataStore.migrationStatus(1u).state)
        assertTrue { !dataStore.migrationStatuses().containsKey(1u) }
        assertTrue { dataStore.migrationMetrics(1u).started > 0u }
        assertTrue { dataStore.migrationMetrics().containsKey(1u) }
        assertTrue { dataStore.migrationAuditEvents(1u, limit = 10).isNotEmpty() }
        dataStore.execute(
            ModelV2.add(
                ModelV2.create {
                    value with "hadone"
                    newNumber with 2
                }
            )
        )

        dataStore.close()
        deleteFolder(path)
    }

    @Test
    fun canPauseResumeAndCancelBackgroundMigration() = runTest {
        val path = createTestDBFolder("migrationControl")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        var allowSuccess = false
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = 1L,
                continueMigrationsInBackground = true,
                migrationHandler = { _ ->
                    if (allowSuccess) {
                        MigrationOutcome.Success
                    } else {
                        MigrationOutcome.Retry(retryAfterMs = 25)
                    }
                },
            )
        )

        repeat(50) {
            if (dataStore.pendingMigrations().containsKey(1u)) return@repeat
            delay(10.milliseconds)
        }
        assertTrue { dataStore.pendingMigrations().containsKey(1u) }
        assertTrue { dataStore.pauseMigration(1u) }
        assertEquals(MigrationRuntimeState.Paused, dataStore.migrationStatus(1u).state)
        val pausedStatus = dataStore.migrationStatuses()[1u]
        assertEquals(MigrationRuntimeState.Paused, pausedStatus?.state)
        val pausedAttempt = pausedStatus?.attempt
        assertTrue { pausedAttempt == null || pausedAttempt > 0u }
        delay(50.milliseconds)
        assertTrue { dataStore.resumeMigration(1u) }
        assertEquals(MigrationRuntimeState.Running, dataStore.migrationStatus(1u).state)
        assertEquals(MigrationRuntimeState.Running, dataStore.migrationStatuses()[1u]?.state)

        allowSuccess = true
        dataStore.awaitMigration(1u)
        assertEquals(MigrationRuntimeState.Idle, dataStore.migrationStatus(1u).state)
        assertTrue { !dataStore.migrationStatuses().containsKey(1u) }

        // New run to check cancel path
        dataStore.close()

        val cancelPath = createTestDBFolder("migrationControlCancel")
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = cancelPath,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val cancelStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = cancelPath,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = 1L,
                continueMigrationsInBackground = true,
                migrationHandler = { _ -> MigrationOutcome.Retry(retryAfterMs = 25) },
            )
        )

        repeat(50) {
            if (cancelStore.pendingMigrations().containsKey(1u)) return@repeat
            delay(10.milliseconds)
        }
        assertTrue { cancelStore.pendingMigrations().containsKey(1u) }
        assertTrue { cancelStore.cancelMigration(1u, "test cancel") }
        assertEquals(MigrationRuntimeState.Canceled, cancelStore.migrationStatus(1u).state)
        assertEquals(MigrationRuntimeState.Canceled, cancelStore.migrationStatuses()[1u]?.state)
        assertFailsWith<RequestException> {
            cancelStore.execute(
                ModelV2.add(
                    ModelV2.create {
                        value with "hacanceled"
                        newNumber with 3
                    }
                )
            )
        }

        cancelStore.close()
        deleteFolder(cancelPath)
        deleteFolder(path)
    }

    @Test
    fun backgroundMigrationVerifyPhaseBlocksUntilVerificationDone() = runTest {
        val path = createTestDBFolder("migrationVerifyBackground")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        var verifyAttempts = 0
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = -1L,
                continueMigrationsInBackground = true,
                migrationHandler = { _ -> MigrationOutcome.Success },
                migrationVerifyHandler = { _ ->
                    verifyAttempts += 1
                    if (verifyAttempts >= 2) {
                        MigrationOutcome.Success
                    } else {
                        MigrationOutcome.Retry(retryAfterMs = 25)
                    }
                },
            )
        )

        repeat(50) {
            if (dataStore.pendingMigrations().containsKey(1u)) return@repeat
            delay(10.milliseconds)
        }
        assertTrue { dataStore.pendingMigrations().containsKey(1u) }
        var verifyRunningStatus = dataStore.migrationStatuses()[1u]
        repeat(50) {
            if (verifyRunningStatus?.attempt != null) return@repeat
            delay(10.milliseconds)
            verifyRunningStatus = dataStore.migrationStatuses()[1u]
        }
        assertEquals(MigrationRuntimeState.Running, verifyRunningStatus?.state)
        val verifyRunningAttempt = verifyRunningStatus?.attempt
        assertTrue { verifyRunningAttempt == null || verifyRunningAttempt > 0u }

        assertFailsWith<RequestException> {
            dataStore.execute(
                ModelV2.add(
                    ModelV2.create {
                        value with "haverify-blocked"
                        newNumber with 1
                    }
                )
            )
        }

        dataStore.awaitMigration(1u)
        assertEquals(MigrationRuntimeState.Idle, dataStore.migrationStatus(1u).state)
        assertTrue { !dataStore.migrationStatuses().containsKey(1u) }
        assertTrue { verifyAttempts >= 2 }

        dataStore.close()
        deleteFolder(path)
    }

    @Test
    fun migrationRetryPolicyThresholdStopsRetryLoop() = runTest {
        val path = createTestDBFolder("migrationRetryPolicy")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        assertFailsWith<MigrationException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationRetryPolicy = MigrationRetryPolicy(maxAttempts = 1u),
                    migrationHandler = { _ -> MigrationOutcome.Retry(retryAfterMs = 1) },
                )
            )
        }

        deleteFolder(path)
    }

    @Test
    fun migrationOrderFollowsModelDependencies() = runTest {
        val path = createTestDBFolder("migrationDependencyOrder")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                2u to Phase6OrderBaseV1,
                1u to Phase6OrderDependentV1,
            )
        ).close()

        val migratedModels = mutableListOf<String>()
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                2u to Phase6OrderBaseV2,
                1u to Phase6OrderDependentV2,
            ),
            migrationConfiguration = MigrationConfiguration(
                migrationHandler = { context ->
                    migratedModels += context.newDataModel.Meta.name
                    MigrationOutcome.Success
                },
            )
        ).close()

        assertEquals(listOf("Phase6OrderBase", "Phase6OrderDependent"), migratedModels)
        deleteFolder(path)
    }

    @Test
    fun compatibleLegacyDependenciesCanReadInsideVersionHooks() = runTest {
        val path = createTestDBFolder("compatibleDependencyHooks")
        try {
            RocksDBDataStore.open(
                relativePath = path,
                dataModelsById = mapOf(2u to Phase6OrderBaseV1, 1u to Phase6OrderDependentV1),
            ).close()
            writeStoreMetaFile(path, StoreMeta(readMetaFile(path), LEGACY_INDEX_KEY_FORMAT_VERSION))
            var dependentHookRead = false
            RocksDBDataStore.open(
                relativePath = path,
                dataModelsById = mapOf(2u to SafeOrderBaseV2, 1u to SafeOrderDependentV2),
                versionUpdateHandler = { store, _, model ->
                    when (model) {
                        SafeOrderBaseV2 -> store.execute(SafeOrderBaseV2.add(SafeOrderBaseV2.create { value with "published" }))
                        SafeOrderDependentV2 -> {
                            assertEquals(listOf("published"), store.execute(SafeOrderBaseV2.scan()).values.map { it.values { value } })
                            dependentHookRead = true
                        }
                    }
                },
            ).close()
            assertTrue(dependentHookRead)
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun dependentBackfillReadsFinalizedDependencyData() = runTest {
        val path = createTestDBFolder("migrationDependencyFinalizedData")
        try {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(2u to Phase6OrderBaseV1, 1u to Phase6OrderDependentV1),
            ).close()

            val store = RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(2u to Phase6OrderBaseV2, 1u to Phase6OrderDependentV2),
                versionUpdateHandler = { dataStore, oldModel, newModel ->
                    if (oldModel != null && newModel === Phase6OrderBaseV2) {
                        dataStore.execute(Phase6OrderBaseV2.add(Phase6OrderBaseV2.create { value with 123 }))
                    }
                },
                migrationConfiguration = MigrationConfiguration(
                    migrationHandler = { context ->
                        if (context.newDataModel === Phase6OrderDependentV2) {
                            for (record in context.store.execute(Phase6OrderBaseV2.scan()).values) {
                                context.store.execute(Phase6OrderDependentV2.add(
                                    Phase6OrderDependentV2.create { value with record.values { value } }
                                ))
                            }
                        }
                        MigrationOutcome.Success
                    },
                ),
            )
            try {
                assertEquals(listOf(123), store.execute(Phase6OrderDependentV2.scan()).values.map { it.values { value } })
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun backgroundMigrationWaitsForDependencyCompletion() = runTest {
        val path = createTestDBFolder("migrationBackgroundDependencyCompletion")
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                2u to Phase6OrderBaseV1,
                1u to Phase6OrderDependentV1,
            ),
        ).close()

        val baseStarted = CompletableDeferred<Unit>()
        val releaseBase = CompletableDeferred<Unit>()
        val dependentStarted = CompletableDeferred<Unit>()
        val releaseDependent = CompletableDeferred<Unit>()
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(
                2u to Phase6OrderBaseV2,
                1u to Phase6OrderDependentV2,
            ),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = -1L,
                continueMigrationsInBackground = true,
                migrationHandler = { context ->
                    when (context.newDataModel.Meta.name) {
                        "Phase6OrderBase" -> {
                            baseStarted.complete(Unit)
                            releaseBase.await()
                        }
                        "Phase6OrderDependent" -> {
                            dependentStarted.complete(Unit)
                            releaseDependent.await()
                        }
                    }
                    MigrationOutcome.Success
                },
            ),
        )

        try {
            baseStarted.await()
            val dependentStartedBeforeRelease = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeoutOrNull(250.milliseconds) {
                    dependentStarted.await()
                    true
                } ?: false
            }
            assertFalse(dependentStartedBeforeRelease)
            assertFailsWith<RequestException> {
                dataStore.execute(Phase6OrderDependentV2.scan())
            }

            releaseBase.complete(Unit)
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) {
                    dataStore.awaitMigration(2u)
                    dependentStarted.await()
                    assertFailsWith<RequestException> { dataStore.execute(Phase6OrderDependentV2.scan()) }
                    releaseDependent.complete(Unit)
                    dataStore.awaitMigration(1u)
                }
            }
            assertTrue(dependentStarted.isCompleted)
        } finally {
            releaseBase.complete(Unit)
            releaseDependent.complete(Unit)
            dataStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun reopensStoredModelWithReferenceToLaterSortedModel() = runTest {
        val path = createTestDBFolder("migrationReferenceToLaterSortedModel")
        val models = mapOf(
            1u to Phase6ReferenceOwnerModel,
            2u to Phase6ReferenceTargetModel,
        )

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = models,
        ).close()

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = models,
        ).close()

        deleteFolder(path)
    }

    @Test
    fun migrationCycleInModelsIsRejected() = runTest {
        val path = createTestDBFolder("migrationDependencyCycle")

        val exception = assertFailsWith<MigrationException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(
                    1u to Phase6CycleLeftModel,
                    2u to Phase6CycleRightModel,
                )
            )
        }

        assertTrue(exception.message.orEmpty().contains("Dependency cycle detected"))
        deleteFolder(path)
    }

    @Test
    fun leaseIsReleasedWhenStartupMigrationFails() = runTest {
        val path = createTestDBFolder("migrationLeaseReleaseOnFailure")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val lease = ScriptedMigrationLease(
            mutableMapOf(1u to ArrayDeque(listOf(true)))
        )

        assertFailsWith<MigrationException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationLease = lease,
                    migrationHandler = { _ -> MigrationOutcome.Fatal("boom") },
                )
            )
        }

        assertEquals(1, lease.releaseCalls.value)
        deleteFolder(path)
    }

    @Test
    fun backgroundMigrationRetriesLeaseAcquisitionAndCompletes() = runTest {
        val path = createTestDBFolder("migrationLeaseRetryBackground")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val lease = ScriptedMigrationLease(
            mutableMapOf(1u to ArrayDeque(listOf(false, false, true)))
        )
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                continueMigrationsInBackground = true,
                migrationLease = lease,
                migrationHandler = { _ -> MigrationOutcome.Success },
            )
        )

        try {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) {
                    dataStore.awaitMigration(1u)
                }
            }

            assertEquals(MigrationRuntimeState.Idle, dataStore.migrationStatus(1u).state)
            assertTrue(lease.tryAcquireCalls.value >= 3)
            assertEquals(1, lease.releaseCalls.value)
        } finally {
            dataStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun canceledMigrationCanResumeAfterReopen() = runTest {
        val path = createTestDBFolder("migrationCancelResumeReopen")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val canceledStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationStartupBudgetMs = 1L,
                continueMigrationsInBackground = true,
                migrationHandler = { _ -> MigrationOutcome.Retry(retryAfterMs = 25) },
            )
        )

        repeat(50) {
            if (canceledStore.pendingMigrations().containsKey(1u)) return@repeat
            delay(10.milliseconds)
        }

        assertTrue { canceledStore.pendingMigrations().containsKey(1u) }
        assertTrue { canceledStore.cancelMigration(1u, "resume on reopen") }
        assertEquals(MigrationRuntimeState.Canceled, canceledStore.migrationStatus(1u).state)
        assertFailsWith<RequestException> {
            canceledStore.execute(
                ModelV2.add(
                    ModelV2.create {
                        value with "hastill-blocked"
                        newNumber with 4
                    }
                )
            )
        }
        canceledStore.close()

        val leaseProbe = RocksDBLocalMigrationLease(path)
        val leaseProbeMigrationId = "lease-release-probe"
        try {
            // The filesystem-backed lease releases on a real worker, so this timeout must use real time.
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) {
                    while (!leaseProbe.tryAcquire(1u, leaseProbeMigrationId)) {
                        delay(10.milliseconds)
                    }
                }
            }
        } finally {
            leaseProbe.release(1u, leaseProbeMigrationId)
        }

        val resumedStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationHandler = { _ -> MigrationOutcome.Success },
            )
        )

        try {
            resumedStore.execute(
                ModelV2.add(
                    ModelV2.create {
                        value with "haresumed"
                        newNumber with 5
                    }
                )
            )
        } finally {
            resumedStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun omittedOptionalPhaseHooksDefaultToSuccess() = runTest {
        val path = createTestDBFolder("migrationOmittedOptionalHooks")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        var backfillCalls = 0
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                migrationHandler = { _ ->
                    backfillCalls += 1
                    MigrationOutcome.Success
                },
            )
        ).close()

        assertEquals(1, backfillCalls)
        deleteFolder(path)
    }

    @Test
    fun expandAndContractFatalFailMigration() = runTest {
        val expandPath = createTestDBFolder("migrationExpandFatal")
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = expandPath,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val expandException = assertFailsWith<MigrationException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = expandPath,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationExpandHandler = { _ -> MigrationOutcome.Fatal("expand failed") },
                    migrationHandler = { _ -> MigrationOutcome.Success },
                )
            )
        }
        assertTrue(expandException.message.orEmpty().contains("Expand"))
        deleteFolder(expandPath)

        val contractPath = createTestDBFolder("migrationContractFatal")
        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = contractPath,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        val contractException = assertFailsWith<MigrationException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = contractPath,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationHandler = { _ -> MigrationOutcome.Success },
                    migrationVerifyHandler = { _ -> MigrationOutcome.Success },
                    migrationContractHandler = { _ -> MigrationOutcome.Fatal("contract failed") },
                )
            )
        }
        assertTrue(contractException.message.orEmpty().contains("Contract"))
        deleteFolder(contractPath)
    }

    @Test
    fun reopensAndResumesEachPhaseFromRetryState() = runTest {
        for (targetPhase in MigrationPhase.entries) {
            val path = createTestDBFolder("migrationResume${targetPhase.name}")
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV1_1)
            ).close()

            var retryIssued = false
            val firstStore = RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationLease = NoopMigrationLease,
                    migrationStartupBudgetMs = -1L,
                    continueMigrationsInBackground = true,
                    migrationExpandHandler = {
                        if (targetPhase == MigrationPhase.Expand && !retryIssued) {
                            retryIssued = true
                            MigrationOutcome.Retry(
                                nextCursor = byteArrayOf(targetPhase.ordinal.toByte()),
                                retryAfterMs = 5_000
                            )
                        } else {
                            MigrationOutcome.Success
                        }
                    },
                    migrationHandler = {
                        if (targetPhase == MigrationPhase.Backfill && !retryIssued) {
                            retryIssued = true
                            MigrationOutcome.Retry(
                                nextCursor = byteArrayOf(targetPhase.ordinal.toByte()),
                                retryAfterMs = 5_000
                            )
                        } else {
                            MigrationOutcome.Success
                        }
                    },
                    migrationVerifyHandler = {
                        if (targetPhase == MigrationPhase.Verify && !retryIssued) {
                            retryIssued = true
                            MigrationOutcome.Retry(
                                nextCursor = byteArrayOf(targetPhase.ordinal.toByte()),
                                retryAfterMs = 5_000
                            )
                        } else {
                            MigrationOutcome.Success
                        }
                    },
                    migrationContractHandler = {
                        if (targetPhase == MigrationPhase.Contract && !retryIssued) {
                            retryIssued = true
                            MigrationOutcome.Retry(
                                nextCursor = byteArrayOf(targetPhase.ordinal.toByte()),
                                retryAfterMs = 5_000
                            )
                        } else {
                            MigrationOutcome.Success
                        }
                    },
                )
            )

            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000.milliseconds) {
                    while (true) {
                        val status = firstStore.migrationStatus(1u)
                        if (status.phase == targetPhase && status.hasCursor == true) break
                        delay(10.milliseconds)
                    }
                }
            }
            val pendingStatus = firstStore.migrationStatus(1u)
            assertEquals(targetPhase, pendingStatus.phase)
            assertEquals(true, pendingStatus.hasCursor)
            firstStore.close()

            var resumed = false
            val secondStore = RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = path,
                dataModelsById = mapOf(1u to ModelV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationLease = NoopMigrationLease,
                    migrationExpandHandler = { context ->
                        if (targetPhase == MigrationPhase.Expand) {
                            val previousState = context.previousState
                            assertNotNull(previousState)
                            assertEquals(MigrationPhase.Expand, previousState.phase)
                            assertEquals(MigrationStateStatus.Retry, previousState.status)
                            assertContentEquals(byteArrayOf(targetPhase.ordinal.toByte()), previousState.cursor)
                            resumed = true
                        }
                        MigrationOutcome.Success
                    },
                    migrationHandler = { context ->
                        if (targetPhase == MigrationPhase.Backfill) {
                            val previousState = context.previousState
                            assertNotNull(previousState)
                            assertEquals(MigrationPhase.Backfill, previousState.phase)
                            assertEquals(MigrationStateStatus.Retry, previousState.status)
                            assertContentEquals(byteArrayOf(targetPhase.ordinal.toByte()), previousState.cursor)
                            resumed = true
                        }
                        MigrationOutcome.Success
                    },
                    migrationVerifyHandler = { context ->
                        if (targetPhase == MigrationPhase.Verify) {
                            val previousState = context.previousState
                            assertNotNull(previousState)
                            assertEquals(MigrationPhase.Verify, previousState.phase)
                            assertEquals(MigrationStateStatus.Retry, previousState.status)
                            assertContentEquals(byteArrayOf(targetPhase.ordinal.toByte()), previousState.cursor)
                            resumed = true
                        }
                        MigrationOutcome.Success
                    },
                    migrationContractHandler = { context ->
                        if (targetPhase == MigrationPhase.Contract) {
                            val previousState = context.previousState
                            assertNotNull(previousState)
                            assertEquals(MigrationPhase.Contract, previousState.phase)
                            assertEquals(MigrationStateStatus.Retry, previousState.status)
                            assertContentEquals(byteArrayOf(targetPhase.ordinal.toByte()), previousState.cursor)
                            resumed = true
                        }
                        MigrationOutcome.Success
                    },
                )
            )

            assertTrue(resumed)
            secondStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun auditLogAndMetricsTrackPhaseOutcomes() = runTest {
        val path = createTestDBFolder("migrationAuditMetrics")

        RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV1_1)
        ).close()

        var expandCalls = 0
        var verifyCalls = 0
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = path,
            dataModelsById = mapOf(1u to ModelV2),
            migrationConfiguration = MigrationConfiguration(
                persistMigrationAuditEvents = true,
                migrationAuditLogMaxEntries = 3,
                migrationExpandHandler = { _ ->
                    expandCalls += 1
                    if (expandCalls == 1) MigrationOutcome.Retry(retryAfterMs = 1) else MigrationOutcome.Success
                },
                migrationHandler = { _ -> MigrationOutcome.Success },
                migrationVerifyHandler = { _ ->
                    verifyCalls += 1
                    if (verifyCalls == 1) MigrationOutcome.Partial(nextCursor = byteArrayOf(9)) else MigrationOutcome.Success
                },
                migrationContractHandler = { _ -> MigrationOutcome.Success },
            )
        )

        try {
            val metrics = dataStore.migrationMetrics(1u)
            assertEquals(6u, metrics.started)
            assertEquals(1u, metrics.retries)
            assertEquals(1u, metrics.partials)
            assertEquals(1u, metrics.completed)

            val events = dataStore.migrationAuditEvents(1u, limit = 20)
            assertEquals(3, events.size)
            assertTrue(events.any { it.type.name == "Completed" && it.phase == MigrationPhase.Contract })
        } finally {
            dataStore.close()
            deleteFolder(path)
        }
    }

    @Test
    fun invalidAuditLogMaxEntriesFailsFast() = runTest {
        val path = createTestDBFolder("migrationAuditInvalidMax")

        try {
            assertFailsWith<IllegalArgumentException> {
                RocksDBDataStore.open(
                    keepAllVersions = true,
                    relativePath = path,
                    dataModelsById = mapOf(1u to ModelV1_1),
                    migrationConfiguration = MigrationConfiguration(
                        persistMigrationAuditEvents = true,
                        migrationAuditLogMaxEntries = 0,
                    )
                )
            }
        } finally {
            deleteFolder(path)
        }
    }
}

private class ScriptedMigrationLease(
    private val outcomesByModelId: MutableMap<UInt, ArrayDeque<Boolean>> = mutableMapOf(),
) : MigrationLease {
    val tryAcquireCalls = atomic(0)
    val releaseCalls = atomic(0)

    override suspend fun tryAcquire(modelId: UInt, migrationId: String): Boolean {
        tryAcquireCalls.incrementAndGet()
        return outcomesByModelId[modelId]?.removeFirstOrNull() ?: true
    }

    override suspend fun release(modelId: UInt, migrationId: String) {
        releaseCalls.incrementAndGet()
    }
}

private object Phase6OrderBaseV1 : RootDataModel<Phase6OrderBaseV1>(
    name = "Phase6OrderBase",
    version = Version(1),
) {
    val value by string(index = 1u)
}

private object Phase6OrderBaseV2 : RootDataModel<Phase6OrderBaseV2>(
    name = "Phase6OrderBase",
    version = Version(2),
    minimumKeyScanByteRange = 0u,
) {
    val value by number(index = 1u, type = SInt32, required = true)
}

private object Phase6OrderDependentV1 : RootDataModel<Phase6OrderDependentV1>(
    name = "Phase6OrderDependent",
    version = Version(1),
) {
    val base by embed(index = 1u, required = false, dataModel = { Phase6OrderBaseV1 })
    val value by string(index = 2u)
}

private object Phase6OrderDependentV2 : RootDataModel<Phase6OrderDependentV2>(
    name = "Phase6OrderDependent",
    version = Version(2),
    minimumKeyScanByteRange = 0u,
) {
    val base by embed(index = 1u, required = false, dataModel = { Phase6OrderBaseV2 })
    val value by number(index = 2u, type = SInt32, required = true)
}

private object Phase6CycleLeftModel : RootDataModel<Phase6CycleLeftModel>(
    name = "Phase6CycleLeftModel",
    version = Version(1),
) {
    val right by embed(index = 1u, required = false, dataModel = { Phase6CycleRightModel })
}

private object Phase6CycleRightModel : RootDataModel<Phase6CycleRightModel>(
    name = "Phase6CycleRightModel",
    version = Version(1),
) {
    val left by embed(index = 1u, required = false, dataModel = { Phase6CycleLeftModel })
}

private object Phase6ReferenceOwnerModel : RootDataModel<Phase6ReferenceOwnerModel>(
    name = "Phase6ReferenceOwner",
    version = Version(1),
) {
    val target by reference(index = 1u, required = false, dataModel = { Phase6ReferenceTargetModel })
}

private object Phase6ReferenceTargetModel : RootDataModel<Phase6ReferenceTargetModel>(
    name = "Phase6ReferenceTarget",
    version = Version(1),
) {
    val value by string(index = 1u)
}

private object SafeOrderBaseV2 : RootDataModel<SafeOrderBaseV2>(
    name = "Phase6OrderBase",
    version = Version(1, 1),
    minimumKeyScanByteRange = 0u,
) {
    val value by string(1u)
    val extra by string(2u, required = false)
}

private object SafeOrderDependentV2 : RootDataModel<SafeOrderDependentV2>(
    name = "Phase6OrderDependent",
    version = Version(1, 1),
) {
    val base by embed(1u, required = false, dataModel = { SafeOrderBaseV2 })
    val value by string(2u)
    val extra by string(3u, required = false)
}
