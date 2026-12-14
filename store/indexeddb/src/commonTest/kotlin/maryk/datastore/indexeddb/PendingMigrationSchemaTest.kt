package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.MigrationOutcome
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.SInt64
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.pairs.with
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.TransactionException
import maryk.datastore.shared.beginTransaction
import kotlin.random.Random
import maryk.datastore.test.assertEmbeddedReservationsArePublished
import maryk.datastore.test.assertReferenceReadsUseRegisteredSchema
import maryk.datastore.test.assertSchemaReservationPreservesStoredValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object PendingSource : RootDataModel<PendingSource>(name = "PendingRecord", version = Version(1)) {
    val value by string(index = 1u)
}

private object PendingTarget : RootDataModel<PendingTarget>(name = "PendingRecord", version = Version(2)) {
    val value by number(index = 1u, type = SInt32)
}

private object PendingOtherTarget : RootDataModel<PendingOtherTarget>(name = "PendingRecord", version = Version(2)) {
    val value by number(index = 1u, type = SInt64)
}

private object CrossSeedTarget : RootDataModel<CrossSeedTarget>() {
    val value by string(1u)
}

private object CompatibleNumericTarget : RootDataModel<CompatibleNumericTarget>(name = "PendingRecord", version = Version(1, 2)) {
    val value by string(1u)
    val extra by number(2u, type = SInt32, required = false)
}

private object CompatibleTextTarget : RootDataModel<CompatibleTextTarget>(name = "PendingRecord", version = Version(1, 1)) {
    val value by string(1u)
    val extra by string(2u, required = false)
}

class PendingMigrationSchemaTest {
    @Test
    fun malformedStoreNamesCannotDisappearFromTheLegacyInventory() = runTest {
        installIndexedDbForTests()
        for (invalid in listOf("t:0", "t:01", "ht:broken", "i:1:extra")) {
            val store = openIndexedDbByteStore("invalid-store-${Random.nextInt()}", setOf("meta", invalid))
            try {
                assertFailsWith<MigrationException> { store.checkLegacyModelInventory() }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun retainedIdentitiesMustObeyTheRegistrationRules() {
        for (names in listOf(mapOf(0u to "Zero"), mapOf(1u to " "), mapOf(1u to "one\ntwo"))) {
            assertFailsWith<MigrationException> { validateIndexedDbModelNames(names, emptyMap()) }
        }
    }

    @Test
    fun invalidInitializationNameBlocksOpeningEvenWhenThatModelIsOmitted() = runTest {
        installIndexedDbForTests()
        val database = "indexeddb-invalid-name-${Random.nextInt()}"
        val models = mapOf(1u to PendingSource)
        val store = IndexedDbDataStore.open(database, models)
        try {
            store.byteStore.put("meta", initializationMetadataKey(2u), byteArrayOf(-1) + ByteArray(32))
        } finally {
            store.close()
        }
        assertFailsWith<MigrationException> { IndexedDbDataStore.open(database, models).close() }
    }

    @Test
    fun interruptedInitializerCanRecoverAWriteToALaterModel() = runTest {
        installIndexedDbForTests()
        val database = "indexeddb-cross-seed-${Random.nextInt()}"
        val models = mapOf(1u to PendingSource, 2u to CrossSeedTarget)
        val key = CrossSeedTarget.key(ByteArray(CrossSeedTarget.Meta.keyByteSize) { 1 })
        assertFailsWith<IllegalStateException> {
            IndexedDbDataStore.open(database, models, versionUpdateHandler = { store, _, model ->
                if (model === PendingSource) {
                    assertIs<AddSuccess<CrossSeedTarget>>(store.execute(
                        CrossSeedTarget.add(key to CrossSeedTarget.create { value with "seed from model 1" }),
                    ).statuses.single())
                    error("Interrupted after the seed committed")
                }
            }).close()
        }
        IndexedDbDataStore.open(database, models, versionUpdateHandler = { _, _, _ -> }).close()
        val reopened = IndexedDbDataStore.open(database, models)
        try {
            assertEquals("seed from model 1", reopened.execute(CrossSeedTarget.get(key)).values.single().values { value })
        } finally {
            reopened.close()
        }
    }

    @Test
    fun compatibleCallbackMustResumeWithItsOriginalSchema() = runTest {
        installIndexedDbForTests()
        val database = "indexeddb-compatible-target-${Random.nextInt()}"
        val model = CompatibleNumericTarget
        val key = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        IndexedDbDataStore.open(database, mapOf(1u to PendingSource)).close()
        assertFailsWith<IllegalStateException> {
            IndexedDbDataStore.open(database, mapOf(1u to model), versionUpdateHandler = { store, _, _ ->
                assertIs<AddSuccess<CompatibleNumericTarget>>(store.execute(
                    model.add(key to model.create { value with "seed"; extra with 314 }),
                ).statuses.single())
                error("Interrupted after writing the new field")
            }).close()
        }
        assertFailsWith<MigrationException> {
            IndexedDbDataStore.open(database, mapOf(1u to CompatibleTextTarget)).close()
        }
        val reopened = IndexedDbDataStore.open(database, mapOf(1u to model))
        try {
            assertEquals(314, reopened.execute(model.get(key)).values.single().values { extra })
        } finally {
            reopened.close()
        }
    }
    @Test
    fun referencedReadsUseTheRegisteredSchema() = runTest {
        installIndexedDbForTests()
        val database = "reference-schema-${Random.nextInt()}"
        assertReferenceReadsUseRegisteredSchema { models ->
            IndexedDbDataStore.open(database, models, keepAllVersions = true)
        }
    }

    @Test
    fun publishedBundleRetainsEmbeddedReservations() = runTest {
        installIndexedDbForTests()
        val database = "embedded-schema-reservations-${Random.nextInt()}"
        assertEmbeddedReservationsArePublished { model ->
            IndexedDbDataStore.open(database, mapOf(1u to model), keepAllVersions = true)
        }
    }

    @Test
    fun retiredSchemaIdentifiersCannotResurfaceStoredValues() = runTest {
        installIndexedDbForTests()
        val database = "schema-reservations-${Random.nextInt()}"
        assertSchemaReservationPreservesStoredValues { model ->
            IndexedDbDataStore.open(database, mapOf(1u to model), keepAllVersions = true)
        }
    }

    @Test
    fun storedModelIdCannotChangeWhenTheOriginalIdIsOmitted() = runTest {
        installIndexedDbForTests()
        val database = "maryk-durable-model-id-${Random.nextInt()}"
        val models = mapOf(1u to PendingSource)
        val first = IndexedDbDataStore.open(database, models)
        val key = try {
            assertIs<AddSuccess<PendingSource>>(first.execute(
                PendingSource.add(PendingSource.create { value with "original" }),
            ).statuses.single()).key
        } finally {
            first.close()
        }
        assertFailsWith<MigrationException> {
            IndexedDbDataStore.open(database, mapOf(8u to PendingSource)).close()
        }
        val reopened = IndexedDbDataStore.open(database, models)
        try {
            assertEquals("original", reopened.execute(PendingSource.get(key)).values.single().values { value })
            // Simulate definitions left by an earlier open that admitted the same name under a second ID.
            reopened.byteStore.storeModelDefinition(8u, PendingSource)
        } finally {
            reopened.close()
        }
        assertFailsWith<MigrationException> { IndexedDbDataStore.open(database, models).close() }
    }

    @Test
    fun interruptedInitialSeedRequiresTheOriginalSchemaAndHandler() = runTest {
        installIndexedDbForTests()
        val database = "maryk-initial-seed-${Random.nextInt()}"
        val models = mapOf(1u to PendingSource)
        var seedKey: Key<PendingSource>? = null
        assertFailsWith<IllegalStateException> {
            IndexedDbDataStore.open(database, models, versionUpdateHandler = { store, previous, _ ->
                assertNull(previous)
                seedKey = assertIs<AddSuccess<PendingSource>>(store.execute(
                    PendingSource.add(PendingSource.create { value with "ABCD" }),
                ).statuses.single()).key
                error("Interrupted after the seed committed")
            }).close()
        }
        val key = assertNotNull(seedKey)
        assertFailsWith<MigrationException> { IndexedDbDataStore.open(database, models).close() }
        assertFailsWith<MigrationException> {
            IndexedDbDataStore.open(database, mapOf(1u to PendingTarget), versionUpdateHandler = { _, _, _ ->
                error("Do not run an incompatible seed handler")
            }).close()
        }
        assertFailsWith<MigrationException> { IndexedDbDataStore.open(database, mapOf(8u to PendingSource)).close() }
        IndexedDbDataStore.open(database, models, versionUpdateHandler = { store, previous, _ ->
            assertNull(previous)
            assertEquals("ABCD", store.execute(PendingSource.get(key)).values.single().values { value })
        }).close()
        val reopened = IndexedDbDataStore.open(database, models)
        try {
            assertEquals("ABCD", reopened.execute(PendingSource.get(key)).values.single().values { value })
        } finally {
            reopened.close()
        }
    }

    @Test
    fun olderOrphanedSeedCannotBeOpenedWithAnUnverifiedSchema() = runTest {
        installIndexedDbForTests()
        val database = "maryk-legacy-orphaned-seed-${Random.nextInt()}"
        val models = mapOf(1u to PendingSource)
        assertFailsWith<IllegalStateException> {
            IndexedDbDataStore.open(database, models, versionUpdateHandler = { store, _, _ ->
                assertIs<AddSuccess<PendingSource>>(store.execute(
                    PendingSource.add(PendingSource.create { value with "ABCD" }),
                ).statuses.single())
                store.byteStore.delete("meta", initializationMetadataKey(1u))
                error("Leave the same bytes as older interrupted initialization")
            }).close()
        }
        val failure = assertFailsWith<MigrationException> {
            IndexedDbDataStore.open(database, mapOf(1u to PendingTarget)).close()
        }
        assertTrue(failure.message.orEmpty().contains("writing schema"))
    }

    @Test
    fun failedMigrationFencesOldReadsAndBindsTheExactTarget() = runTest {
        installIndexedDbForTests()
        for (history in listOf(false, true)) {
            val database = "maryk-pending-target-$history-${Random.nextInt()}"
            val old = IndexedDbDataStore.open(database, mapOf(1u to PendingSource), keepAllVersions = history)
            var inserted: AddSuccess<PendingTarget>? = null
            try {
                val transaction = old.beginTransaction(readOnly = true)
                assertFailsWith<RequestException> {
                    IndexedDbDataStore.open(database, mapOf(1u to PendingTarget), keepAllVersions = history,
                        migrationConfiguration = MigrationConfiguration(migrationHandler = { context ->
                            inserted = assertIs<AddSuccess<PendingTarget>>(context.store.execute(
                                PendingTarget.add(PendingTarget.create { value with 123456789 })
                            ).statuses.single())
                            MigrationOutcome.Fatal("injected failure after target data commit")
                        }))
                }
                val added = assertNotNull(inserted)
                val oldKey = Key<PendingSource>(added.key.bytes)
                assertFailsWith<RequestException> { old.execute(PendingSource.get(oldKey)) }
                assertFailsWith<RequestException> { old.execute(PendingSource.scan(allowTableScan = true)) }
                if (history) assertFailsWith<RequestException> { old.execute(PendingSource.getChanges(oldKey)) }
                assertFailsWith<TransactionException> { old.beginTransaction() }
                assertFailsWith<TransactionException> { old.beginTransaction(readOnly = true) }
                assertFailsWith<TransactionException> { transaction.execute(PendingSource.get(oldKey)) }
                transaction.rollback()
                assertFailsWith<RequestException> { IndexedDbDataStore.open(database, mapOf(1u to PendingSource), keepAllVersions = history) }
                assertFailsWith<MigrationException> {
                    IndexedDbDataStore.open(database, mapOf(1u to PendingOtherTarget), keepAllVersions = history,
                        migrationConfiguration = MigrationConfiguration(migrationHandler = {
                            error("Same-version replacement target must never run")
                        }))
                }
                val identityKey = migrationTargetMetadataKey(1u)
                val identity = assertNotNull(old.byteStore.get("meta", identityKey))
                old.byteStore.delete("meta", identityKey)
                val missingIdentity = assertFailsWith<MigrationException> {
                    IndexedDbDataStore.open(database, mapOf(1u to PendingTarget), keepAllVersions = history,
                        migrationConfiguration = MigrationConfiguration(migrationHandler = {
                            error("Unbound legacy progress must never run")
                        }))
                }
                assertTrue(missingIdentity.message.orEmpty().contains("authoritative"))
                // This fixture retained the authoritative original identity; real legacy jobs may not have it.
                old.byteStore.put("meta", identityKey, identity)
                val current = IndexedDbDataStore.open(database, mapOf(1u to PendingTarget), keepAllVersions = history,
                    migrationConfiguration = MigrationConfiguration(migrationHandler = { context ->
                        assertEquals(123456789, context.store.execute(PendingTarget.get(added.key)).values.single().values { value })
                        MigrationOutcome.Success
                    }))
                try {
                    assertEquals(123456789, current.execute(PendingTarget.get(added.key)).values.single().values { value })
                    assertNull(current.byteStore.get("meta", identityKey))
                    assertNull(current.byteStore.get("meta", migrationStateMetadataKey(1u)))
                    assertFailsWith<RequestException> { old.execute(PendingSource.get(oldKey)) }
                } finally { current.close() }
                IndexedDbDataStore.open(database, mapOf(1u to PendingTarget), keepAllVersions = history).close()
            } finally { old.close() }
        }
    }
}
