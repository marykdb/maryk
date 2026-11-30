package maryk.datastore.indexeddb

import maryk.datastore.indexeddb.processors.createUniqueRowKey
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.test.MissingUniqueIndexRecord
import maryk.datastore.test.assertUniqueScanRecoversMissingEntry
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.assertAllocationErrorsRemainSerializable
import maryk.datastore.test.assertAllocationReplayCreatesMissingMaps
import maryk.datastore.test.assertAnonymousCollectionMutations
import maryk.datastore.test.assertCollectionTargetsRespectListBounds
import maryk.datastore.test.assertCollectionKeyIndexCoverageUpgrade
import maryk.datastore.test.assertOnlineSecondaryIndexRepair
import maryk.datastore.test.assertHistoricalIndexRemovalRepair
import maryk.datastore.test.assertUnexpectedCurrentIndexRepair
import maryk.datastore.test.assertUnexpectedHistoricalIndexRepair
import maryk.datastore.indexeddb.processors.createHistoricCleanupRowKey
import maryk.datastore.indexeddb.processors.createHistoricVersionedRowKey
import maryk.datastore.indexeddb.processors.readTrailingInvertedVersion
import maryk.datastore.indexeddb.processors.createIndexRowKey
import maryk.datastore.test.assertDeletedCollectionConstraints
import maryk.datastore.test.assertDecimalWriteIntegrity
import maryk.datastore.test.assertErasedTypeWriteIntegrity
import maryk.datastore.test.assertStringRangeIntegrity
import maryk.datastore.test.assertEnumWriteIntegrity
import maryk.datastore.test.assertImmutableWriteIntegrity
import maryk.datastore.test.assertIndexBoundsHandleShortRows
import maryk.datastore.test.assertMalformedKeyDiagnosticsCanTravel
import maryk.datastore.test.assertSetItemWriteIntegrity
import maryk.datastore.test.assertStandaloneSplitIndexMigration
import maryk.datastore.test.assertSecondaryIndexMigration
import maryk.datastore.test.assertIndexBackfillAcrossSchemaChanges
import maryk.datastore.test.assertInterruptedIndexRemoval
import maryk.datastore.test.assertRetiredIndexRowsAreRemoved
import maryk.datastore.test.assertSimpleTypedReferenceWriteIntegrity
import maryk.datastore.test.assertTypedValuesRespectDefinitions
import maryk.datastore.test.assertUnicodeWriteIntegrity
import maryk.datastore.test.validatedIntegrityModels

class ValueIntegrityTest {
    @Test
    fun uniqueScansCanRecoverMissingEntriesFromPrimaryTable() = runTest {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("missing-unique-index-${Random.nextInt()}", mapOf(1u to MissingUniqueIndexRecord), keepAllVersions = true)
        try {
            assertUniqueScanRecoversMissingEntry(store) { version ->
                val reference = MissingUniqueIndexRecord.ref { name }.toStorageByteArray()
                val value = MissingUniqueIndexRecord.name.definition.toStorageBytes("retained", TypeIndicator.NoTypeIndicator.byte)
                val row = createUniqueRowKey(reference, value)
                store.byteStore.writeBatch(listOf(
                    IndexedDbWriteOperation.Delete("u:1", row),
                    IndexedDbWriteOperation.Delete("hu:1", createHistoricVersionedRowKey(row, version)),
                ))
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun verificationDetectsUnexpectedHistoricalEntries() = runTest {
        installIndexedDbForTests()
        val name = "unexpected-historic-index-${Random.nextInt()}"
        assertUnexpectedHistoricalIndexRepair(
            open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
            injectMarkers = { store, sources, version ->
                val entries = store.byteStore.scan("hi:1").mapNotNull { (key, _) ->
                    val source = sources.indexOf(key.readTrailingInvertedVersion())
                    if (source < 0) null else source to key.copyOf(key.size - ULong.SIZE_BYTES)
                }
                assertEquals(2, entries.size)
                val keySize = store.dataModelsById.getValue(1u).Meta.keyByteSize
                for ((source, qualifier) in entries) {
                    val key = createHistoricVersionedRowKey(qualifier, version)
                    val owner = qualifier.copyOfRange(qualifier.size - keySize, qualifier.size)
                    store.byteStore.put("hi:1", key, byteArrayOf(if (source == 0) 1 else 0))
                    store.byteStore.put("hik:1", createHistoricCleanupRowKey(owner, key), key)
                }
            },
        )
    }

    @Test
    fun verificationDetectsUnexpectedCurrentEntries() = runTest {
        installIndexedDbForTests()
        val name = "unexpected-current-index-${Random.nextInt()}"
        assertUnexpectedCurrentIndexRepair(
            open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
            addStaleEntry = { store, ref, stale, replaced, owner, _ ->
                if (replaced != null) store.byteStore.delete("i:1", createIndexRowKey(ref, replaced))
                store.byteStore.put("i:1", createIndexRowKey(ref, stale), owner)
            },
        )
    }

    @Test
    fun verifiesAndRepairsMissingHistoricalRemoval() = runTest {
        installIndexedDbForTests()
        val name = "verify-index-retirement-${Random.nextInt()}"
        assertHistoricalIndexRemovalRepair(
            open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
            removeHistoricalRetirement = { store ->
                val (key, _) = store.byteStore.scan("hi:1").first { it.second.singleOrNull() == 0.toByte() }
                store.byteStore.delete("hi:1", key)
            },
        )
    }

    @Test
    fun verifiesAndRepairsMissingRowsWithValidCoverage() = runTest {
        installIndexedDbForTests()
        for (history in listOf(true, false)) {
            val name = "verify-secondary-index-${Random.nextInt()}"
            assertOnlineSecondaryIndexRepair(
                history = history,
                open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = history) },
                removeIndexRows = { store, historicOnly ->
                    if (historicOnly) {
                        val (key, _) = store.byteStore.scan("hi:1").first { it.second.singleOrNull() == 1.toByte() }
                        store.byteStore.delete("hi:1", key)
                    } else {
                        val namespaces = if (history) listOf("i:1", "hi:1", "hik:1") else listOf("i:1")
                        for (namespace in namespaces) {
                            store.byteStore.writeBatch(store.byteStore.scan(namespace).map { (key, _) ->
                                IndexedDbWriteOperation.Delete(namespace, key)
                            })
                        }
                    }
                },
            )
        }
    }

    @Test
    fun reopeningRestoresMissingCurrentAndHistoricIndexEntries() = runTest {
        installIndexedDbForTests()
        val name = "secondary-index-coverage-${Random.nextInt()}"
        assertCollectionKeyIndexCoverageUpgrade(
            open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
            seedOldCoverage = { store ->
                for (name in listOf("i:1", "hi:1", "hik:1")) {
                    store.byteStore.writeBatch(store.byteStore.scan(name).map { (key, _) ->
                        IndexedDbWriteOperation.Delete(name, key)
                    })
                }
                store.byteStore.delete("meta", secondaryIndexCoverageKey(1u))
            },
        )
    }

    @Test
    fun removingAnIndexErasesItsCurrentAndHistoricalRows() = runTest {
        installIndexedDbForTests()
        val name = "retire-secondary-index-${Random.nextInt()}"
        assertRetiredIndexRowsAreRemoved(
            open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
            readIndexRows = { store -> listOf("i:1", "hi:1", "hik:1").map { store.byteStore.scan(it, limit = 1u).isNotEmpty() } },
        )
    }

    @Test
    fun interruptedIndexRemovalCanResumeWithoutExposingStaleRows() = runTest {
        installIndexedDbForTests()
        val name = "interrupted-index-removal-${Random.nextInt()}"
        assertInterruptedIndexRemoval { model, handler ->
            IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true,
                versionUpdateHandler = handler?.let { update -> { store, _, _ -> update(store) } })
        }
    }

    @Test
    fun backfillsIndexesAcrossCompatibleSchemaChanges() = runTest {
        installIndexedDbForTests()
        val name = "schema-index-backfill-${Random.nextInt()}"
        assertIndexBackfillAcrossSchemaChanges { scope, model, handler ->
            IndexedDbDataStore.open(
                "$name-$scope",
                mapOf(1u to model),
                keepAllVersions = true,
                versionUpdateHandler = handler?.let { update -> { store, _, _ -> update(store) } },
            )
        }
    }

    @Test
    fun restoresRemovedSecondaryIndexesInCurrentAndReleasedStores() = runTest {
        installIndexedDbForTests()
        for (released in listOf(false, true)) {
            val name = "secondary-index-rebuild-${Random.nextInt()}"
            assertSecondaryIndexMigration(
                open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
                emulateReleasedMetadata = if (released) { store, oldModel ->
                    store.byteStore.storeModelDefinition(1u, oldModel)
                    store.byteStore.delete("meta", secondaryIndexCoverageKey(1u))
                    for ((key, snapshot) in store.byteStore.scan("k:1")) {
                        store.byteStore.put("k:1", key, encodeRecordMeta(decodeRecordMeta(snapshot)))
                    }
                } else null,
            )
        }
    }

    @Test
    fun rebuildsLegacyStandaloneSplitFromRetainedValues() = runTest {
        installIndexedDbForTests()
        val name = "standalone-split-rebuild-${Random.nextInt()}"
        assertStandaloneSplitIndexMigration(
            open = { model -> IndexedDbDataStore.open(name, mapOf(1u to model), keepAllVersions = true) },
            seedLegacyMetadata = { store, legacy ->
                for (name in listOf("i:1", "hi:1", "hik:1")) {
                    val rows = store.byteStore.scan(name)
                    store.byteStore.writeBatch(rows.map { (key, _) -> IndexedDbWriteOperation.Delete(name, key) })
                }
                store.byteStore.storeModelDefinition(1u, legacy)
            },
            removeSchemaCodecMarker = { store -> store.byteStore.delete("meta", sourceSchemaFormatMetadataKey(1u)) },
        )
    }

    private suspend fun withStore(history: Boolean = false, block: suspend (IsDataStore) -> Unit) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open(
            "value-integrity-${Random.nextInt()}", validatedIntegrityModels, keepAllVersions = history,
        )
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun unrepresentableStringsCannotBecomeStoredData() = runTest {
        withStore { assertUnicodeWriteIntegrity(it) }
    }

    @Test
    fun malformedMapKeyRejectionsRemainSerializable() = runTest {
        withStore { assertMalformedKeyDiagnosticsCanTravel(it) }
    }

    @Test
    fun typedValuesRespectDefinitions() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertTypedValuesRespectDefinitions(it) }
    }

    @Test
    fun immutableValuesAndKeysCannotChange() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertImmutableWriteIntegrity(it) }
    }

    @Test
    fun indexBoundsHandleShortRows() = runTest {
        withStore { assertIndexBoundsHandleShortRows(it) }
    }
    @Test
    fun allocationErrorsRemainSerializable() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertAllocationErrorsRemainSerializable(it) }
    }

    @Test
    fun anonymousCollectionDeltasPreserveValues() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertAnonymousCollectionMutations(it) }
    }
    @Test
    fun resolvedAllocationReplayCreatesMissingMaps() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertAllocationReplayCreatesMissingMaps(it) }
    }
    @Test
    fun collectionTargetsRespectListBounds() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertCollectionTargetsRespectListBounds(it) }
    }
    @Test
    fun deletedRowsRetainCollectionConstraints() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertDeletedCollectionConstraints(it) }
    }
    @Test
    fun simpleTypedReferencesCannotOverwriteDiscriminators() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertSimpleTypedReferenceWriteIntegrity(it) }
    }
    @Test
    fun setItemWritesPreserveQualifierIdentity() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertSetItemWriteIntegrity(it) }
    }

    @Test
    fun decimalsMustFitTheirScaleAndStorageWidth() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertDecimalWriteIntegrity(it) }
    }
    @Test
    fun enumValuesMustBeReadableByTheirDefinition() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertEnumWriteIntegrity(it) }
    }
    @Test
    fun erasedWritesCannotBypassTheirDeclaredTypes() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertErasedTypeWriteIntegrity(it) }
    }
    @Test
    fun indexedStringRangesMatchTableScans() = runTest {
        for (history in listOf(false, true)) withStore(history) { assertStringRangeIntegrity(it) }
    }
}
