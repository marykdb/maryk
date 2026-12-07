package maryk.datastore.test

import kotlinx.datetime.LocalDate
import maryk.core.models.key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThanEquals
import maryk.core.query.filters.LessThan
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private data class IndexedImage(
    val id: UInt,
    val anchor: UInt,
    val text: String,
    val kind: UInt,
    val deleted: Boolean = false,
)

private data class VersionedImage(val image: IndexedImage, val first: ULong, val last: ULong)

internal suspend fun assertHistoricalQuery(store: IsDataStore, seed: Int) {
    val model = ModelContractModel
    val random = Random(seed)
    val ids = (1u..6u).toList()
    val keyById = ids.associateWith { id -> model.key(ByteArray(4).also { it[3] = id.toByte() }) }
    val current = mutableMapOf<UInt, VersionedImage>()
    val history = mutableMapOf<ULong, Map<UInt, VersionedImage>>()
    val commandLog = mutableListOf<String>()
    val textRef = model.ref { text }
    val anchorRef = model.ref { anchor }
    val kindRef = model.ref { kind }

    fun record(revision: ULong, command: String) {
        commandLog += command
        history[revision] = current.toMap()
    }

    suspend fun add(image: IndexedImage): ULong {
        val result = assertIs<AddSuccess<ModelContractModel>>(store.execute(model.add(
            keyById.getValue(image.id) to model.create {
                id with image.id
                anchor with image.anchor
                text with image.text
                kind with image.kind
                date with LocalDate(2026, 10, 13)
            },
        )).statuses.single())
        current[image.id] = VersionedImage(image, result.version, result.version)
        record(result.version, "add $image")
        return result.version
    }

    fun images(rows: List<ValuesWithMetaData<ModelContractModel>>) = rows.map { row ->
        val image = IndexedImage(
            requireNotNull(row.values { id }),
            requireNotNull(row.values[anchorRef]),
            requireNotNull(row.values[textRef]),
            requireNotNull(row.values[kindRef]),
            row.isDeleted,
        )
        VersionedImage(image, row.firstVersion, row.lastVersion)
    }

    suspend fun verify(cutoff: ULong) {
        val bounds = listOf("a" to "b", "aa" to "c")
        val ascending = Orders(anchorRef.ascending(), textRef.ascending(), kindRef.ascending())
        val descending = Orders(anchorRef.descending(), textRef.descending(), kindRef.descending())
        for ((lower, upper) in bounds) for (reverse in listOf(false, true)) {
            val context = "seed=$seed cutoff=$cutoff bounds=[$lower,$upper) reverse=$reverse commands=$commandLog"
            val expected = history.getValue(cutoff).values
                .filter { it.image.anchor == 1u && !it.image.deleted && it.image.text >= lower && it.image.text < upper }
                .sortedWith(compareBy({ it.image.text }, { it.image.kind }, { it.image.id }))
                .let { if (reverse) it.reversed() else it }
            fun query(limit: UInt = 100u, cursor: ScanCursor? = null) = model.scan(
                where = And(Equals(anchorRef with 1u), GreaterThanEquals(textRef with lower), LessThan(textRef with upper)),
                order = if (reverse) descending else ascending,
                toVersion = cutoff,
                limit = limit,
                cursor = cursor,
            )
            val full = store.execute(query())
            assertIs<FetchByIndexScan>(full.dataFetchType, context)
            assertEquals(expected, images(full.values), context)
            val limit = if (reverse) 2u else 1u
            var page = store.execute(query(limit))
            val paged = mutableListOf<VersionedImage>()
            val seenCursors = mutableSetOf<ScanCursor>()
            while (true) {
                val rows = images(page.values)
                assertTrue(rows.size <= limit.toInt(), context)
                paged += rows
                assertTrue(paged.size <= expected.size, context)
                val cursor = page.nextCursor ?: break
                assertTrue(seenCursors.add(cursor) && seenCursors.size <= expected.size, "$context cursor did not terminate")
                page = store.execute(query(limit, cursor))
            }
            assertEquals(expected, paged, context)
        }
    }

    for (id in ids.shuffled(random)) {
        add(IndexedImage(id, if (id == 6u) 2u else 1u, if (id >= 4u) "ab" else "aa", 1u))
    }
    val initial = history.keys.last()
    val deleted = assertIs<DeleteSuccess<ModelContractModel>>(
        store.execute(model.delete(keyById.getValue(2u), hardDelete = false)).statuses.single(),
    )
    val softDeleted = current.getValue(2u)
    current[2u] = softDeleted.copy(image = softDeleted.image.copy(deleted = true), last = deleted.version)
    record(deleted.version, "soft delete 2")

    repeat(5) {
        val id = listOf(1u, 3u, 4u, 5u, 6u).random(random)
        val old = current.getValue(id)
        val image = old.image.copy(text = listOf("a", "aa", "ab", "b", "ba").random(random), kind = random.nextInt(2, 5).toUInt())
        val response = store.execute(model.change(keyById.getValue(id).change(Change(textRef with image.text, kindRef with image.kind))))
        val revision = assertIs<ChangeSuccess<ModelContractModel>>(response.statuses.single()).version
        current[id] = old.copy(image = image, last = revision)
        record(revision, "change $image")
    }
    val restored = assertIs<ChangeSuccess<ModelContractModel>>(store.execute(model.change(
        keyById.getValue(2u).change(ObjectSoftDeleteChange(false)),
    )).statuses.single())
    current[2u] = softDeleted.copy(last = restored.version)
    record(restored.version, "restore 2")

    for (cutoff in listOf(initial, deleted.version, restored.version)) verify(cutoff)
    val erased = assertIs<DeleteSuccess<ModelContractModel>>(
        store.execute(model.delete(keyById.getValue(3u), hardDelete = true)).statuses.single(),
    )
    current.remove(3u)
    record(erased.version, "erase 3")
    val reincarnated = add(IndexedImage(3u, 1u, "b", 1u))
    verify(erased.version)
    verify(reincarnated)
}
