package maryk.datastore.test

import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.AnyValueSetIndexModel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Lean supplies the original window's first eligible posting for every available anchor. */
suspend fun assertAnchoredIndexPagination(store: IsDataStore, historical: Boolean) {
    val model = AnyValueSetIndexModel
    val postings = leanAnchoredRecordScores.map { scores -> scores.mapTo(mutableSetOf()) { "s$it" } }
    val keys = postings.indices.map { id ->
        model.key(ByteArray(model.Meta.keyByteSize).also { it[it.lastIndex] = id.toByte() })
    }
    val added = store.execute(model.add(*postings.mapIndexed { id, members ->
        keys[id] to model.create {
            name with "row-$id"
            setValues with members
        }
    }.toTypedArray())).statuses.map { assertIs<AddSuccess<AnyValueSetIndexModel>>(it) }
    val version = added.maxOf { it.version }.takeIf { historical }
    if (historical) {
        val moved = store.execute(model.change(keys.first().change(Change(model.setValues.ref() with setOf("s0")))))
        assertIs<ChangeSuccess<AnyValueSetIndexModel>>(moved.statuses.single())
    }

    for ((anchor, forward, includeStart, keyIndices) in leanAnchoredViews) {
        val order = model.ref { setValues.any() }.let { if (forward) it.ascending() else it.descending() }
        val expected = keyIndices.map(keys::get)
        val context = "anchor=$anchor forward=$forward includeStart=$includeStart historical=$historical"
        val oneShot = store.execute(model.scan(
            order = order, toVersion = version, startKey = keys[anchor], includeStart = includeStart,
        ))
        assertIs<FetchByIndexScan>(oneShot.dataFetchType, context)
        assertEquals(expected, oneShot.values.map { it.key }, context)

        for (sizes in listOf(listOf(1u), listOf(2u), listOf(3u, 1u, 2u))) {
            var cursor: ScanCursor? = null
            var page = 0
            var consumed = 0
            do {
                val size = sizes[page % sizes.size]
                val response = store.execute(model.scan(
                    order = order, toVersion = version, limit = size, cursor = cursor,
                    startKey = keys[anchor].takeIf { page == 0 }, includeStart = if (page == 0) includeStart else true,
                ))
                assertIs<FetchByIndexScan>(response.dataFetchType)
                assertEquals(expected.drop(consumed).take(size.toInt()), response.values.map { it.key },
                    "$context sizes=$sizes page=$page")
                consumed += response.values.size
                cursor = response.nextCursor
                assertTrue(++page <= expected.size + 1, "Cursor failed to make progress")
            } while (cursor != null)
            assertEquals(expected.size, consumed, context)
        }
    }
}
