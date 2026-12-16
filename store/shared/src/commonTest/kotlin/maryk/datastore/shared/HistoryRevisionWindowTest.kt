package maryk.datastore.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HistoryRevisionWindowTest {
    @Test fun deepDescendingHistoryNeedsOnlyOneReplay() {
        fun read(offer: (ULong) -> Unit) {
            offer(0uL)
            for (version in 100_000 downTo 1) {
                offer(version.toULong())
                if (version % 5 == 0) offer(0uL)
                offer(version.toULong())
            }
        }
        var replays = 0
        val visited = BooleanArray(100_001)
        val window = HistoryRevisionWindow<Int>(
            replay = { _, offer -> replays++; read(offer) },
            visit = { _, version ->
                val index = version.toInt()
                check(!visited[index])
                visited[index] = true
            },
            pageSize = 128,
        )
        read { window.add(1, it) }
        window.finish()
        assertTrue(visited.all { it })
        assertEquals(1, replays)
    }

    @Test fun distinctAcrossQualifiersAndPagesIncludingUnsignedBoundaries() {
        val random = Random(23)
        val revisions = List(107) { random.nextLong().toULong() } + listOf(0uL, 1uL, ULong.MAX_VALUE)
        val records = listOf(
            listOf(0uL, 0uL),
            revisions.reversed() + revisions.shuffled(random) + revisions,
            listOf(ULong.MAX_VALUE),
            revisions.sorted() + revisions.sortedDescending(),
        )
        for (size in listOf(1, 2, 7, 32, 128)) {
            val actual = mutableListOf<Pair<Int, ULong>>()
            val replays = mutableSetOf<Int>()
            lateinit var window: HistoryRevisionWindow<Int>
            window = HistoryRevisionWindow(
                replay = { key, offer ->
                    replays += key
                    for (version in records[key]) {
                        offer(version)
                        assertTrue(window.retainedCount < size * 2)
                    }
                },
                visit = { key, version -> actual += key to version },
                pageSize = size,
            )
            for ((key, changes) in records.withIndex()) for (version in changes) {
                window.add(key, version)
                assertTrue(window.retainedCount < size * 2)
            }
            window.finish()
            window.finish()
            assertEquals(0, window.retainedCount)
            assertEquals(if (size == 128) emptySet() else setOf(1, 3), replays)
            assertEquals(records.indices.flatMap { key -> records[key].distinct().sorted().map { key to it } },
                actual.sortedWith(compareBy({ it.first }, { it.second })))
        }
    }
}
