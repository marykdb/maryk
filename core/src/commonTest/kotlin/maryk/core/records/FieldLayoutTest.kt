package maryk.core.records

import maryk.embeddedField
import maryk.numberProperty
import maryk.textProperty
import maryk.core.properties.types.numeric.Float64
import maryk.core.models.RootDataModel
import maryk.core.models.validate
import maryk.core.properties.definitions.embed
import maryk.core.properties.exceptions.ValidationUmbrellaException
import maryk.core.protobuf.WriteCache
import maryk.core.values.Values
import maryk.test.ByteCollector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

private class Details(val state: String)
private class Sample(val details: Details, val score: Double?)

private val state = Field.Text<Details>(5u, "state", choices = setOf("draft", "ready"))
private val details = FieldLayout("Details", state)
private val child = Field.Embedded<Sample, Details>(1u, "details", details)
private val score = Field.Number<Sample>(3u, "score", required = false, min = 0.0, max = 10.0)
private val tags = Field.Labels<Sample>(7u, "tags", required = false, max = 3)
private val sample = FieldLayout("Sample", tags, child, score)

private object Envelope : RootDataModel<Envelope>() {
    val body by embed(3u, { sample })
}

class FieldLayoutTest {
    @Test
    fun kotlinGettersSelectNativeWrappersWithoutASerializer() {
        assertSame<Any?>(details[5u], details.textProperty(Details::state))
        assertSame<Any?>(sample[3u], sample.numberProperty(Sample::score, Float64))
        assertSame<Any?>(sample[1u], sample.embeddedField(Sample::details, details))
        val other = FieldLayout("OtherDetails", Field.Text<Details>(5u, "state"))
        assertFailsWith<IllegalArgumentException> { sample.embeddedField(Sample::details, other) }
    }

    @Test
    fun storedAndTypedTextHaveTheSameLengthBounds() {
        val title = Field.Text<Details>(1u, "title", min = 1, max = 3)
        val model = FieldLayout("Caption", title)
        for (value in listOf("x", "abc")) {
            val row = model.record { this[title] = value }
            model.validate(row)
            assertEquals(value, model.checked(row)[title])
        }
        for ((value, code) in listOf("" to "minSize", "abcd" to "maxSize")) {
            val row = model.create {}.copyWithValue(1u, value)
            assertFailsWith<ValidationUmbrellaException> { model.validate(row) }
            assertEquals(
                listOf(RecordIssue("title", code)),
                assertFailsWith<InvalidRecord> { model.checked(row) }.issues
            )
        }
        assertFailsWith<IllegalArgumentException> { Field.Text<Details>(1u, "title", min = 4, max = 3) }
    }

    @Test
    fun nativeEmbeddingAndProtoBufUseTheRegisteredModel() {
        val nested = details.record { this[state] = "ready" }
        val payload: Values<FieldLayout<Sample>> = sample.record {
            this[child] = nested
            this[score] = 4.5
        }
        val row = Envelope.create { body with payload }
        Envelope.validate(row)
        assertSame(payload, row { body })
        assertSame(nested, payload[child])
        assertEquals(listOf(1u, 3u, 7u), sample.map { it.index })
        assertEquals("details", sample[1u]?.name)
        val cache = WriteCache()
        val bytes = ByteCollector()
        bytes.reserve(Envelope.Serializer.calculateProtoBufLength(row, cache))
        Envelope.Serializer.writeProtoBuf(row, cache, bytes::write)
        val restored = Envelope.Serializer.readProtoBuf(bytes.size, bytes::read)
        val body = sample.checked(requireNotNull(restored { body }))
        assertSame(sample, body.dataModel)
        assertEquals("ready", body[child]?.get(state))
        assertEquals(4.5, body[score])
        assertNull(body[tags])
    }

    @Test
    fun checkNativeValuesBeforeAcceptingACompleteRecord() {
        val invalid = details.create {}.copyWithValue(5u, "unknown")
        assertFailsWith<ValidationUmbrellaException> { details.validate(invalid) }
        assertFailsWith<ValidationUmbrellaException> {
            sample.validate(sample.create {}.copyWithValue(1u, invalid))
        }
        val record = sample.create {}.copyWithValue(1u, invalid).copyWithValue(3u, Double.NaN)
        assertEquals(
            listOf(RecordIssue("details.state", "choice"), RecordIssue("score", "finite")),
            assertFailsWith<InvalidRecord> { sample.checked(record) }.issues
        )
        assertFailsWith<InvalidRecord> { sample.checked(sample.create {}) }
        assertFailsWith<InvalidRecord> { sample.checked(record.copyWithValue(1u, sample.create {})) }
        assertFailsWith<IllegalArgumentException> { FieldLayout("Other", child).checked(record) }
    }

    @Test
    fun builderCannotMutateCompletedValues() {
        val source = mutableListOf("first")
        lateinit var captured: RecordBuilder<Sample>
        val record = sample.record {
            captured = this
            this[child] = details.record { this[state] = "draft" }
            this[tags] = source
        }
        source.clear()
        assertEquals(listOf("first"), record[tags])
        assertFailsWith<IllegalStateException> { captured[tags] = null }
        assertFailsWith<IllegalArgumentException> { record[Field.Number<Sample>(3u, "score")] }
    }
}
