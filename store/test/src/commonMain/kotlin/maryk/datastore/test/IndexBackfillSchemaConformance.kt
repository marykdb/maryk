package maryk.datastore.test

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.ReferenceToMax
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SecondaryIndexMaintenance

private object EntryMap : RootDataModel<EntryMap>(name = "IndexBackfillEntryMap", version = Version(1)) {
    val entries by map(1u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
}

private object SearchableEntryMap : RootDataModel<SearchableEntryMap>(
    name = "IndexBackfillEntryMap",
    version = Version(1, 1),
    indexes = { listOf(AnyOf("lookup", SearchableEntryMap.ref { entries.anyKey() }, SearchableEntryMap.alias.ref())) },
) {
    val entries by map(1u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
    val alias by string(2u, required = false)
}

private object StartOnly : RootDataModel<StartOnly>(name = "IndexBackfillStartOnly", version = Version(1)) {
    val start by number(1u, SInt32)
}

private object WithEnd : RootDataModel<WithEnd>(
    name = "IndexBackfillStartOnly",
    version = Version(1, 1),
    indexes = { listOf(Multiple(WithEnd.start.ref(), ReferenceToMax(WithEnd.end.ref()))) },
) {
    val start by number(1u, SInt32)
    val end by number(2u, SInt32, required = false, maxValue = 40)
}

private object ShortPeriod : RootDataModel<ShortPeriod>(
    name = "IndexBackfillPeriod",
    version = Version(1),
    indexes = { listOf(Multiple(ShortPeriod.start.ref(), ReferenceToMax(ShortPeriod.end.ref()))) },
) {
    val start by number(1u, SInt32)
    val end by number(2u, SInt32, required = false, maxValue = 30)
}

private object LongPeriod : RootDataModel<LongPeriod>(
    name = "IndexBackfillPeriod",
    version = Version(1, 1),
    indexes = { listOf(Multiple(LongPeriod.start.ref(), ReferenceToMax(LongPeriod.end.ref()))) },
) {
    val start by number(1u, SInt32)
    val end by number(2u, SInt32, required = false, maxValue = 40)
}

suspend fun <S> assertIndexBackfillAcrossSchemaChanges(
    open: suspend (scope: String, model: IsRootDataModel, beforePublish: (suspend (S) -> Unit)?) -> S,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    assertAlternativeBackfill { open("alternative", it, null) }
    assertNewFallbackBackfill { open("new-fallback", it, null) }
    assertWidenedFallbackRebuild { model, beforePublish -> open("widened-fallback", model, beforePublish) }
}

private suspend fun <S> assertAlternativeBackfill(open: suspend (IsRootDataModel) -> S)
    where S : IsDataStore, S : SecondaryIndexMaintenance {
    val old = open(EntryMap)
    val added = try {
        val row = EntryMap.create { entries with mapOf("old" to "a", "keep" to "b") }
        val status = assertIs<AddSuccess<EntryMap>>(old.execute(EntryMap.add(row)).statuses.single())
        assertIs<ChangeSuccess<EntryMap>>(old.execute(EntryMap.change(
            status.key.change(Change(EntryMap.entries.ref() with mapOf("keep" to "b"))),
        )).statuses.single())
        status
    } finally {
        old.close()
    }
    val model = SearchableEntryMap
    val key = model.key(added.key.bytes)
    repeat(2) {
        val store = open(model)
        try {
            val check = store.verifySecondaryIndexes(1u)
            assertTrue(check.isComplete, check.toString())
            val current = store.execute(model.scan(where = Matches("lookup" with "keep")))
            val historical = store.execute(model.scan(where = Matches("lookup" with "old"), toVersion = added.version))
            assertIs<FetchByIndexScan>(current.dataFetchType)
            assertIs<FetchByIndexScan>(historical.dataFetchType)
            assertEquals(mapOf("keep" to "b"), current.values.single().values { entries })
            assertEquals(mapOf("old" to "a", "keep" to "b"), historical.values.single().values { entries })
            assertEquals(store.execute(model.get(key)).values, current.values)
            assertEquals(store.execute(model.get(key, toVersion = added.version)).values, historical.values)
            assertEquals(current.values, store.execute(model.scan(where = MatchesPrefix("lookup" with "ke"))).values)
            assertEquals(historical.values, store.execute(
                model.scan(where = MatchesRegEx("lookup" with Regex("ol.*")), toVersion = added.version),
            ).values)
            assertTrue(store.execute(model.scan(where = Matches("lookup" with "old"))).values.isEmpty())
        } finally {
            store.close()
        }
    }
}

private suspend fun <S> assertNewFallbackBackfill(open: suspend (IsRootDataModel) -> S)
    where S : IsDataStore, S : SecondaryIndexMaintenance {
    val old = open(StartOnly)
    val added = try {
        assertIs<AddSuccess<StartOnly>>(
            old.execute(StartOnly.add(StartOnly.create { start with 1 })).statuses.single(),
        )
    } finally {
        old.close()
    }
    val model = WithEnd
    val key = model.key(added.key.bytes)
    val order = Orders(model.start.ref().ascending(), model.end.ref().ascending())
    repeat(2) {
        val store = open(model)
        try {
            val check = store.verifySecondaryIndexes(1u)
            assertTrue(check.isComplete, check.toString())
            val current = store.execute(model.scan(order = order))
            val historical = store.execute(model.scan(order = order, toVersion = added.version))
            assertIs<FetchByIndexScan>(current.dataFetchType)
            assertIs<FetchByIndexScan>(historical.dataFetchType)
            assertEquals(listOf(key), current.values.map { it.key })
            assertEquals(store.execute(model.get(key)).values, current.values)
            assertEquals(current.values, historical.values)
        } finally {
            store.close()
        }
    }
}

private suspend fun <S> assertWidenedFallbackRebuild(
    open: suspend (IsRootDataModel, (suspend (S) -> Unit)?) -> S,
) where S : IsDataStore, S : SecondaryIndexMaintenance {
    val old = open(ShortPeriod, null)
    val added = try {
        assertIs<AddSuccess<ShortPeriod>>(
            old.execute(ShortPeriod.add(ShortPeriod.create { start with 1 })).statuses.single(),
        )
    } finally {
        old.close()
    }
    val model = LongPeriod
    val key = model.key(added.key.bytes)
    val order = Orders(model.start.ref().ascending(), model.end.ref().ascending())
    assertContentEquals(
        ShortPeriod.Meta.indexes!!.single().referenceStorageByteArray.bytes,
        model.Meta.indexes!!.single().referenceStorageByteArray.bytes,
    )
    var interrupted = false
    assertFails {
        open(model) {
            interrupted = true
            error("Interrupted while publishing replacement index")
        }.close()
    }
    assertTrue(interrupted)
    assertFails {
        val previous = open(ShortPeriod, null)
        try {
            previous.execute(ShortPeriod.scan(order = Orders(ShortPeriod.start.ref().ascending(), ShortPeriod.end.ref().ascending())))
        } finally {
            previous.close()
        }
    }

    val store = open(model, null)
    val closedKey = try {
        val check = store.verifySecondaryIndexes(1u)
        assertTrue(check.isComplete, check.toString())
        assertIs<AddSuccess<LongPeriod>>(store.execute(
            model.add(model.create { start with 1; end with 35 }),
        ).statuses.single()).key
    } finally {
        store.close()
    }
    val reopened = open(model) { error("An unchanged schema must not rebuild the index on reopening") }
    try {
        val check = reopened.verifySecondaryIndexes(1u)
        assertTrue(check.isComplete, check.toString())
        val current = reopened.execute(model.scan(order = order))
        val historical = reopened.execute(model.scan(order = order, toVersion = added.version))
        assertIs<FetchByIndexScan>(current.dataFetchType)
        assertIs<FetchByIndexScan>(historical.dataFetchType)
        assertEquals(listOf(closedKey, key), current.values.map { it.key })
        assertEquals(reopened.execute(model.get(key, toVersion = added.version)).values, historical.values)
        val firstPage = reopened.execute(model.scan(order = order, limit = 1u))
        assertEquals(listOf(closedKey), firstPage.values.map { it.key })
        val secondPage = reopened.execute(model.scan(order = order, limit = 1u, cursor = assertNotNull(firstPage.nextCursor)))
        assertEquals(listOf(key), secondPage.values.map { it.key })
    } finally {
        reopened.close()
    }
}
