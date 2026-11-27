package maryk.datastore.test

import maryk.core.definitions.Definitions
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.models.migration.MigrationException
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.SplitOn
import maryk.core.properties.definitions.string
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import maryk.json.JsonReader
import maryk.json.JsonWriter
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

private object StandaloneSplitMigrationRecord : RootDataModel<StandaloneSplitMigrationRecord>(
    indexes = { listOf(Split(StandaloneSplitMigrationRecord.text.ref(), SplitOn.Whitespace)) },
) {
    val text by string(1u)
}

suspend fun <S : IsDataStore> assertStandaloneSplitIndexMigration(
    open: suspend (IsRootDataModel) -> S,
    seedLegacyMetadata: suspend (S, IsRootDataModel) -> Unit,
    removeSchemaCodecMarker: suspend (S) -> Unit,
) {
    val model = StandaloneSplitMigrationRecord
    val currentDefinition = buildString {
        Definitions.Serializer.writeObjectAsJson(Definitions(model), JsonWriter(writer = { append(it) }), DefinitionsConversionContext())
    }
    val legacyDefinition = currentDefinition.replace(",\"rowFormat\":2", "")
    val legacy = assertIs<IsRootDataModel>(Definitions.Serializer.readJson(
        JsonReader(legacyDefinition), DefinitionsConversionContext(),
    ).toDataObject().definitions.single())
    assertNotEquals(model.Meta.indexes!!.single().referenceStorageByteArray, legacy.Meta.indexes!!.single().referenceStorageByteArray)

    assertFailsWith<MigrationException> { open(legacy).close() }
    val original = open(model)
    val added = try {
        val record = model.create { text with "alpha beta alpha" }
        val legacyIndex = assertIs<Split>(legacy.Meta.indexes!!.single())
        assertEquals(1, legacyIndex.toStorageByteArraysForIndex(record).size)
        assertEquals(legacyIndex.referenceStorageByteArray, legacyIndex.copy().referenceStorageByteArray)
        assertIs<AddSuccess<StandaloneSplitMigrationRecord>>(original.execute(model.add(record)).statuses.single()).also {
            seedLegacyMetadata(original, legacy)
        }
    } finally {
        original.close()
    }

    val updated = open(model)
    try {
        val key = model.key(added.key.bytes)
        val beta = Equals(model.text.ref() with "beta")
        val current = updated.execute(model.scan(where = beta))
        assertIs<FetchByIndexScan>(current.dataFetchType)
        assertEquals(listOf(key), current.values.map { it.key })
        assertIs<ChangeSuccess<StandaloneSplitMigrationRecord>>(updated.execute(model.change(
            key.change(Change(model.text.ref() with "alpha gamma")),
        )).statuses.single())
        assertEquals(emptyList(), updated.execute(model.scan(where = beta)).values)
        assertEquals(listOf(key), updated.execute(model.scan(where = beta, toVersion = added.version)).values.map { it.key })
        removeSchemaCodecMarker(updated)
    } finally {
        updated.close()
    }
    val failure = assertFailsWith<MigrationException> { open(model).close() }
    assertContains(failure.message.orEmpty(), "current codec marker")
}
