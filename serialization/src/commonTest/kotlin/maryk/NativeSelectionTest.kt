@file:OptIn(GeneratedRefApi::class)

package maryk

import maryk.core.models.ObjectDataModel
import maryk.string as dtoString
import maryk.core.properties.types.numeric.SInt32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.properties.graph.PropRefGraph
import maryk.core.properties.graph.graph as nativeGraph
import maryk.core.values.Values as NativeValues
import maryk.refs.FieldValue
import maryk.refs.GeneratedRefApi
import maryk.refs.Ref
import maryk.refs.Step
import maryk.refs.bind
import maryk.refs.ref
import maryk.refs.path
import maryk.refs.optionalPath
import maryk.refs.graph
import maryk.refs.read
import maryk.refs.select

@Serializable
private enum class Review {
    @SerialName("ready-for-review") Ready, Done
}

@Serializable
private data class DetailRow(
    @SerialName("display") val title: String,
    val state: Review,
    val hidden: Boolean
) {
    object Storage : ObjectDataModel<DetailRow, Storage>(mappedLayout("DetailRow")) {
        val title by dtoString(index = 9u, getter = DetailRow::title, wireName = "display")
        val state by embed(index = 3u, getter = DetailRow::state)
        val hidden by boolean(index = 1u, getter = DetailRow::hidden)
    }
}

@Serializable
private data class SummaryRow(
    val required: Int,
    @SerialName("review") val detail: DetailRow?,
    val time: Instant,
    val author: String,
    val labels: List<String>
) {
    object Storage : ObjectDataModel<SummaryRow, Storage>(mappedLayout("SummaryRow")) {
        init { include(DetailRow.Storage) }
        val required by number(index = 2u, type = SInt32, getter = SummaryRow::required)
        val detail by embed(index = 7u, getter = SummaryRow::detail, wireName = "review")
        val time by embed(index = 5u, getter = SummaryRow::time)
        val author by dtoString(index = 6u, getter = SummaryRow::author)
        val labels by list(index = 12u, getter = SummaryRow::labels)
    }
}

@Serializable
private data class SummaryContainer(val row: SummaryRow) {
    object Storage : ObjectDataModel<SummaryContainer, Storage>(mappedLayout("SummaryContainer")) {
        init { include(SummaryRow.Storage) }
        val row by embed(index = 1u, getter = SummaryContainer::row)
    }
}

private object AuthorRoot : RootDataModel<AuthorRoot>() {
    val name by string(1u)
}

class NativeSelectionTest {
    private val authorId = AuthorRoot.key(ByteArray(AuthorRoot.Meta.keyByteSize) { it.toByte() }).toString()
    private val mapping = SummaryRow.Storage.mapping(referenceStorage { AuthorRoot }.on(SummaryRow::author))
    private val row = SummaryRow(
        12, DetailRow("Hello", Review.Ready, true), Instant.parse("2026-04-04T06:00:00Z"),
        authorId, listOf("private")
    )
    private val branch = Step(7u, "review")
    private val title = Ref<SummaryRow, String?>(listOf(branch, Step(9u, "display"))) { it.detail?.title }
    private val state = Ref<SummaryRow, Review?>(
        listOf(branch, Step(3u, "state")), serializer<Review?>()
    ) { it.detail?.state }
    private val time = Ref<SummaryRow, Instant>(listOf(Step(5u, "time"))) { it.time }
    private val author = Ref<SummaryRow, String>(listOf(Step(6u, "author"))) { it.author }

    @Test
    fun boundPropertiesKeepWireNamesAndNullableEnumPaths() {
        val detail = SummaryRow.Storage.ref(SummaryRow::detail)
        val label: Ref<SummaryRow, String?> = detail optionalPath DetailRow.Storage.ref(DetailRow::title)
        val review: Ref<SummaryRow, Review?> = detail optionalPath DetailRow.Storage.ref(DetailRow::state)
        val required: Ref<SummaryContainer, Int> =
            SummaryContainer.Storage.ref(SummaryContainer::row) path SummaryRow.Storage.ref(SummaryRow::required)
        assertEquals(12, required.read(SummaryContainer(row)))
        assertEquals(title.path, label.path)
        val binding = mapping.bind(select(label, review))
        val parent = SummaryContainer.Storage.mapping(mapping.embedded()).model
        val graph = parent.nativeGraph(parent.embeddedProperty(SummaryContainer::row)) { binding.graph }
        val partial = binding.from(mapping.encode(row).filterWithSelect(graph))
        assertEquals("Hello", partial[label])
        assertEquals(Review.Ready, partial[review])
        assertEquals(FieldValue.NotSelected, partial.read(time))
        val missing = binding.from(mapping.encode(row.copy(detail = null)).filterWithSelect(graph))
        assertEquals(FieldValue.Present(null), missing.read(review))
    }

    @Test
    fun partialNativeGraphMergesPathsAndRestoresApplicationTypes() {
        val selection = select(title, time, state, title, author)
        val bound = mapping.bind(selection)
        val parent = SummaryContainer.Storage.mapping(mapping.embedded()).model
        val graph = parent.nativeGraph(parent.embeddedProperty(SummaryContainer::row)) {
            bound.graph
        }
        assertEquals(listOf(5u, 6u, 7u), graph.properties.map { it.index })
        val nested = graph.properties.last() as PropRefGraph<*, *>
        assertEquals(listOf(3u, 9u), nested.properties.map { it.index })
        val partial = mapping.encode(row).filterWithSelect(graph)
        assertNull(partial.original(2u))
        assertNull((partial.original(7u) as NativeValues<*>).original(1u))
        val fields = bound.from(partial)
        assertEquals(mapping.read(partial, selection)[title], fields[title])
        assertNull(bound.from(mapping.encode(row.copy(detail = null)))[title])
        assertEquals("Hello", fields[title])
        assertEquals(Review.Ready, fields[state])
        assertEquals(row.time, fields[time])
        assertEquals(authorId, fields[author])
        assertFailsWith<InvalidRecord> { mapping.decode(partial) }
    }

    @Test
    fun nullAncestorIsDistinctFromMissingRequiredDataOrAnUnselectedLeaf() {
        val empty = mapping.encode(row.copy(detail = null))
        val fields = mapping.read(empty, select(title))
        assertEquals(FieldValue.Present(null), fields.read(title))
        assertEquals(FieldValue.NotSelected, fields.read(state))
        assertFailsWith<IllegalArgumentException> { mapping.read(empty.copyWithValue(5u, Unit), select(time)) }
        val invalid = Ref<SummaryRow, String?>(listOf(branch, Step(9u, "title"))) { it.detail?.title }
        assertFailsWith<IllegalArgumentException> { mapping.read(empty, select(invalid)) }
    }

    @Test
    fun boundScalarReadsOnlyItsPathAndKeepsTheOriginalLayout() {
        val reviewState = mapping.bind(state)
        val branch = reviewState.graph.single() as PropRefGraph<*, *>
        assertEquals(7u, branch.index)
        assertEquals(listOf(3u), branch.properties.map { it.index })
        assertEquals(Review.Ready, reviewState.from(mapping.encode(row).copyWithValue(2u, Unit)))
        assertNull(reviewState.from(mapping.encode(row.copy(detail = null))))
        val other = SummaryRow.Storage.mapping("Other", referenceStorage { AuthorRoot }.on(SummaryRow::author))
        assertFailsWith<IllegalArgumentException> { reviewState.from(other.encode(row)) }
    }

    @Test
    fun rejectsForeignLayoutsAndUnsafeSelections() {
        val other = SummaryRow.Storage.mapping("Other", referenceStorage { AuthorRoot }.on(SummaryRow::author))
        assertFailsWith<IllegalArgumentException> { mapping.read(other.encode(row), select(title)) }
        assertFailsWith<IllegalArgumentException> { mapping.bind(select(title)).from(other.encode(row)) }
        val foreign = DetailRow.Storage.mapping("OtherDetail").encode(requireNotNull(row.detail))
        val altered = mapping.encode(row).copyWithValue(7u, foreign)
        assertFailsWith<IllegalArgumentException> { mapping.read(altered, select(title)) }
        val wrongType = Ref<SummaryRow, Int?>(title.path, serializer<Int?>()) { null }
        val list = Ref<SummaryRow, List<String>>(listOf(Step(12u, "labels"))) { it.labels }
        val objectRef = Ref<SummaryRow, DetailRow?>(listOf(branch)) { it.detail }
        for (ref in listOf(wrongType, list, objectRef)) {
            assertFailsWith<IllegalArgumentException> { mapping.graph(select(ref)) }
        }
        val explicit = Mapping(mapping.model, mapping::encode, mapping::decode)
        assertFailsWith<IllegalArgumentException> { explicit.graph(select(title)) }
    }
}
