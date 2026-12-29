@file:OptIn(GeneratedRefApi::class)

package maryk

import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import maryk.refs.FieldValue
import maryk.refs.GeneratedRefApi
import maryk.refs.Projection
import maryk.refs.Ref
import maryk.refs.Select
import maryk.refs.Step
import maryk.refs.project
import maryk.refs.select
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ReferencesTest {
    private data class Visit(val title: String, val note: String?, val count: Int, val active: Boolean)

    private class VisitRefs : Ref<Visit, Visit>(emptyList(), read = { it }) {
        val title get() = Ref<Visit, String>(path + Step(1u, "title"), String.serializer()) { it.title }
        val note get() = Ref<Visit, String?>(path + Step(2u, "note"), String.serializer().nullable) { it.note }
        val count get() = Ref<Visit, Int>(path + Step(3u, "count"), Int.serializer()) { it.count }
        val active get() = Ref<Visit, Boolean>(path + Step(4u, "active"), Boolean.serializer()) { it.active }
    }

    private val refs = VisitRefs()
    private val visit = Visit("Morning", null, 2, true)

    @Test
    fun selectedNullIsDistinctFromAnUnselectedNullableField() {
        val values = select(refs.note).from(visit)
        assertEquals(FieldValue.Present(null), values.read(refs.note))
        assertNull(values[refs.note])
        assertSame(FieldValue.NotSelected, values.read(refs.title))
        assertSame(FieldValue.NotSelected, select(refs.title).from(visit).read(refs.note))
        assertFailsWith<IllegalStateException> { values[refs.title] }
        assertFailsWith<IllegalStateException> { select<Visit>().from(visit)[refs.note] }
    }

    @Test
    fun equalPathsAreLoadedOnceAndLookupsNeverEvaluateNewGetters() {
        val first = refs.title
        val another = Ref<Visit, String>(first.path) { error("Repeated getter") }
        val selection = select(first, refs.count, another)
        assertEquals(listOf(first.path, refs.count.path), selection.refs.map { it.path })
        val values = selection.from(visit)
        assertEquals("Morning", values[another])
        assertEquals(2, values[refs.count])
        assertSame(visit, select(refs).from(visit)[VisitRefs()])
        assertSame(FieldValue.NotSelected, values.read(refs))
    }

    @Test
    fun pathsAndLoadedSnapshotsAreIndependentOfMutableInput() {
        val path = mutableListOf(Step(5u, "parent"), Step(1u, "title"))
        val nested = Ref<Visit, String>(path, String.serializer()) { error("Storage only") }
        path.clear()
        val source = mutableMapOf(nested.path to "Stored", refs.title.path to "Other")
        val selected = select(nested)
        val before = selected.fromStorage { source[it.path] }
        source[nested.path] = "Updated"
        val after = selected.fromStorage { source[it.path] }
        assertEquals(2, nested.path.size)
        assertEquals("Stored", before[nested])
        assertEquals("Updated", after[nested])
        assertSame(FieldValue.NotSelected, before.read(refs.title))
        assertFailsWith<IllegalStateException> { selected.fromStorage { null } }
        assertNull(select(refs.note).fromStorage { null }[refs.note])
    }

    @Test
    fun typedStorageReadsEachPathOnceAndPreservesNullability() {
        val single: Select<Visit, String?> = refs.note
        assertNull(single.fromStorage { null })
        assertFailsWith<IllegalStateException> { refs.title.fromStorage { null } }
        val nullable = project(refs.title, refs.note, ::Pair)
        assertEquals("Morning" to null, nullable.fromStorage { it.read(visit) })
        assertFailsWith<IllegalStateException> { nullable.fromStorage { null } }
        val names = mutableListOf<String>()
        val duplicate: Select<Visit, String> = project(refs.title, refs.count, refs.title) { a, n, b -> "$a $n $b" }
        assertEquals("Morning 2 Morning", duplicate.fromStorage {
            names += it.path.single().name
            it.read(visit)
        })
        assertEquals(listOf("title", "count"), names)
        val all = project(refs.title, refs.note, refs.count, refs.active, ::Visit)
        assertEquals(visit, all.fromStorage { it.read(visit) })
    }

    @Test
    fun repeatedModelAndStorageArgumentsUseTheSameSnapshot() {
        var calls = 0
        val first = Ref<Visit, Any>(listOf(Step(1u, "value"))) { calls++; Any() }
        val again = Ref<Visit, Any>(first.path) { error("Repeated getter") }
        val projection = project(first, again) { a, b -> assertSame(a, b); a }
        val original = projection.from(visit)
        val next = projection.project(visit)
        assertTrue(original !== next)
        projection.fromStorage { it.read(visit) }
        assertEquals(3, calls)
    }

    @Test
    fun pathsWithCollidingHashesAndDuplicateArgumentsKeepTheirOrderAndValues() {
        fun ref(key: String) = Ref<Visit, String?>(listOf(Step(1u, "labels", maryk.refs.Branch.Key(key)))) {
            key.takeUnless { it.isEmpty() }
        }
        val keys = listOf("Aa", "BB", "*", "", "a.b", "last")
        for (size in 1..keys.size) {
            val selected = keys.take(size)
            val arguments = (selected + selected.first()).map(::ref)
            val selection = select(*arguments.toTypedArray())
            assertEquals(arguments.dropLast(1), selection.refs)
            val row = selection.from(visit)
            for (key in selected.reversed()) {
                val expected = key.ifEmpty { null }
                assertEquals(expected, row[ref(key)])
                assertEquals(FieldValue.Present(expected), row.read(ref(key)))
            }
            assertSame(FieldValue.NotSelected, row.read(ref("missing")))
            assertFailsWith<IllegalStateException> { row[ref("missing")] }
        }
    }

    @Test
    fun projectionsReadOnlyTheirDeclaredFieldsAndAcceptSupersets() {
        val label: Projection<Visit, Int> = project(refs.title) { it.length }
        val pair = project(refs.title, refs.note) { name, note -> name to note }
        val summary = project(refs.title, refs.count, refs.active) { name, count, active ->
            if (active) "$name $count" else ""
        }
        val complete = project(refs.title, refs.note, refs.count, refs.active, ::Visit)
        val values = complete.selection.from(visit)
        assertEquals(7, label.from(visit))
        assertEquals("Morning" to null, pair.from(values))
        assertEquals("Morning 2", summary.from(values))
        assertEquals(visit, complete.from(visit))
        assertEquals(visit, complete.from(values))
        assertTrue(summary.selection.refs.none { it.path == refs.note.path })
        assertFailsWith<IllegalStateException> { complete.from(summary.selection.from(visit)) }
    }
}
