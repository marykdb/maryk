package maryk.datastore.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertSame

class IndexValueDiffTest {
    @Test
    fun matchingPrefixesHandleOddTailsAndUnequalLengths() {
        for (size in listOf(5, 6, 9, 10, 511, 512)) {
            val old = List(size) { byteArrayOf((it shr 8).toByte(), it.toByte()) }
            val copy = old.map { it.copyOf() }
            val extra = byteArrayOf(-1, -1)
            assertContentEquals(emptyList(), diffIndexValues(old, copy).removed)
            assertContentEquals(emptyList(), diffIndexValues(old, copy).added)
            assertContentEquals(listOf(extra), diffIndexValues(old, copy + listOf(extra)).added)
            assertContentEquals(listOf(extra), diffIndexValues(copy + listOf(extra), old).removed)
            for (index in size - 2 until size) {
                val changed = copy.toMutableList().apply { this[index] = extra }
                val diff = diffIndexValues(old, changed)
                assertSame(old[index], diff.removed.single())
                assertSame(extra, diff.added.single())
            }
        }
    }

    @Test
    fun permutationsAndSparseEditsKeepAllUnmatchedOccurrencesInOrder() {
        for (size in listOf(5, 8, 9, 128)) {
            val old = List(size) { byteArrayOf(it.toByte()) }
            fun check(new: List<ByteArray>) {
                for ((before, after) in listOf(old to new, new to old)) {
                    val diff = diffIndexValues(before, after)
                    assertContentEquals(before.filter { a -> after.none { it.contentEquals(a) } }, diff.removed)
                    assertContentEquals(after.filter { b -> before.none { it.contentEquals(b) } }, diff.added)
                }
            }
            check(old.reversed().map { it.copyOf() })
            for (edits in 3..5) {
                val new = old.map { it.copyOf() }.toMutableList()
                for (i in 0 until edits) {
                    val index = i * (size - 1) / (edits - 1)
                    new[index] = if (i == 1) old.last().copyOf() else byteArrayOf(-1)
                }
                check(new)
            }
        }
    }

    @Test
    fun membershipMatchesPairwiseComparisonWithDuplicatesAndHashCollisions() {
        val samples = listOf(byteArrayOf(0, 31), byteArrayOf(1, 0), byteArrayOf(), byteArrayOf(3))
        val random = kotlin.random.Random(189)
        repeat(250) {
            fun row() = List(random.nextInt(1, 40)) { samples.random(random).copyOf() }
            val old = row()
            val new = if (it % 4 == 0) old.map { bytes -> bytes.copyOf() } else row()
            val actual = diffIndexValues(old, new)
            assertContentEquals(old.filter { a -> new.none { it.contentEquals(a) } }, actual.removed)
            assertContentEquals(new.filter { b -> old.none { it.contentEquals(b) } }, actual.added)
        }
    }

    @Test
    fun alignedChangesCheckMembershipAcrossBothUnchangedEnds() {
        val old = List(12) { byteArrayOf(it.toByte()) }
        fun checkChange(new: List<ByteArray>) {
            for ((before, after) in listOf(old to new, new to old)) {
                val result = diffIndexValues(before, after)
                // ByteArray equality in these lists also checks ownership and encounter order.
                assertContentEquals(before.filter { a -> after.none { it.contentEquals(a) } }, result.removed)
                assertContentEquals(after.filter { b -> before.none { it.contentEquals(b) } }, result.added)
            }
        }
        fun copy() = old.map { it.copyOf() }.toMutableList()
        for (i in old.indices) {
            checkChange(copy().apply { removeAt(i) })
            checkChange(copy().apply { add(i, old.last().copyOf()) })
            checkChange(copy().apply { this[i] = byteArrayOf(90) })
            for (j in i + 1 until old.size) {
                checkChange(copy().apply { this[i] = old[j].copyOf(); this[j] = old[i].copyOf() })
                checkChange(copy().apply { this[i] = old.last().copyOf(); this[j] = old.first().copyOf() })
                checkChange(copy().apply { this[i] = byteArrayOf(90); this[j] = byteArrayOf(90) })
            }
        }
        checkChange(copy().apply { add(byteArrayOf(99)) })
        checkChange(copy().apply { this[0] = byteArrayOf(90); this[4] = byteArrayOf(91); this[11] = byteArrayOf(92) })
    }

    @Test
    fun tinyDifferencesPreserveOrderDuplicatesAndArrayOwnership() {
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        val third = byteArrayOf(3)
        val result = diffIndexValues(listOf(first, first.copyOf(), second), listOf(first.copyOf(), third, third.copyOf()))
        assertContentEquals(listOf(second.toList()), result.removed.map(ByteArray::toList))
        assertContentEquals(listOf(third.toList(), third.toList()), result.added.map(ByteArray::toList))
        assertSame(second, result.removed.single())
        assertSame(third, result.added.first())
    }

    @Test
    fun emptySideResultsDoNotAliasMutableInputLists() {
        val values = mutableListOf(byteArrayOf(1), byteArrayOf(1))
        val added = diffIndexValues(emptyList(), values)
        val removed = diffIndexValues(values, emptyList())
        values.clear()
        assertContentEquals(listOf(listOf<Byte>(1), listOf<Byte>(1)), added.added.map(ByteArray::toList))
        assertContentEquals(listOf(listOf<Byte>(1), listOf<Byte>(1)), removed.removed.map(ByteArray::toList))
        assertContentEquals(emptyList(), diffIndexValues(emptyList(), emptyList()).added)
    }
    @Test
    fun findsContentBasedDifferencesForLargeIndexValueLists() {
        val oldValues = List(2_000) { index -> byteArrayOf(0, (index % 127).toByte(), (index / 127).toByte()) }
        val newValues = oldValues.drop(1_000).map(ByteArray::copyOf) +
            List(1_000) { index -> byteArrayOf(1, (index % 127).toByte(), (index / 127).toByte()) }

        val diff = diffIndexValues(oldValues, newValues)

        assertContentEquals(oldValues.take(1_000).map(ByteArray::toList), diff.removed.map(ByteArray::toList))
        assertContentEquals(newValues.takeLast(1_000).map(ByteArray::toList), diff.added.map(ByteArray::toList))
    }

    @Test
    fun preservesExistingDuplicateMembershipSemantics() {
        val value = byteArrayOf(1)

        val diff = diffIndexValues(listOf(value, value.copyOf()), listOf(value.copyOf()))

        assertContentEquals(emptyList(), diff.removed)
        assertContentEquals(emptyList(), diff.added)
    }
}
