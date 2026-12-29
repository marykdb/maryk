@file:OptIn(maryk.refs.GeneratedRefApi::class, ExperimentalUnsignedTypes::class)

package maryk.mappingtests

import maryk.MappedRoot
import maryk.core.query.*
import maryk.datastore.shared.execute

import maryk.property
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.models.RootDataModel
import maryk.core.models.ObjectDataModel
import maryk.core.properties.types.numeric.Float64
import maryk.mappedLayout
import maryk.serializedConstructor
import maryk.mapping
import maryk.string as dtoString
import maryk.number as dtoNumber
import maryk.refs.ref
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.records.RecordRoot
import maryk.datastore.memory.InMemoryDataStore
import maryk.refs.FieldValue
import maryk.refs.Ref
import maryk.refs.Step
import maryk.refs.project
import maryk.refs.select
import maryk.refs.rowDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

private object Existing : RootDataModel<Existing>() {
    val name by string(1u)
}

@Serializable
private data class Measurement(
    val label: String,
    val amount: Double,
    val note: String? = null,
) {
    object Storage : ObjectDataModel<Measurement, Storage>(mappedLayout("Measured", reservedIndices = listOf(2u))) {
        val label by dtoString(index = 1u, getter = Measurement::label)
        val amount by property(index = 3u, getter = Measurement::amount, minValue = 0.0, maxValue = 300.0)
        val note by dtoString(index = 4u, getter = Measurement::note)
    }
}

private object MeasurementObject : ObjectDataModel<Measurement, MeasurementObject>(
    Measurement::class, serializedConstructor()
) {
    val label by dtoString(1u, Measurement::label)
    val amount by dtoNumber(3u, Float64, Measurement::amount)
    val note by dtoString(4u, Measurement::note)
}

private object MeasurementRows : ObjectDataModel<Measurement, MeasurementRows>(mappedLayout()) {
    val label by dtoString(1u, Measurement::label)
    val amount by dtoNumber(3u, Float64, Measurement::amount)
    val note by dtoString(4u, Measurement::note)
}

class MappedRootTest {
    @Test fun objectReferencesWorkAgainstTheMappedStore() = runTest {
        val mapping = MeasurementRows.mapping()
        val root = MappedRoot(mapping, RecordRoot(mapping.model, indexes = {
            listOf(mapping.model[3u]!!.ref() as IsIndexable)
        }))
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to root.model))
        try {
            val value = Measurement("first", 120.0)
            val row = root.encode(value)
            val key = root.model.key(row)
            assertIs<AddSuccess<*>>(store.execute(root.model.add(key to row)).statuses.single())
            val amountRef = MeasurementObject.ref(Measurement::amount)
            val query = root.get(key, select = amountRef, where = MeasurementObject.label eq "first")
            assertEquals(listOf(3u), store.execute(query.request).values.single().values.map { it.index })
            val page = store.execute(query)
            val amounts: List<Double> = page.values
            assertEquals(120.0, amounts.single())
            assertEquals(amounts.single(), page.rows.single().value)
            assertEquals(key, page.rows.single().key)
            val second = root.encode(Measurement("second", 140.0))
            assertIs<AddSuccess<*>>(store.execute(root.model.add(root.model.key(second) to second)).statuses.single())
            val scan = root.scan(select = MeasurementRows.label, where = amountRef gt 100.0,
                order = MeasurementObject.amount.descending(), allowTableScan = true)
            assertEquals(listOf("second", "first"), store.execute(scan).rows.map { it.value })
        } finally {
            store.close()
        }
    }

    private val label = Ref<Measurement, String>(listOf(Step(1u, "label")), serializer()) { it.label }
    private val amount = Ref<Measurement, Double>(listOf(Step(3u, "amount")), serializer()) { it.amount }
    private val note = Ref<Measurement, String?>(listOf(Step(4u, "note")), serializer()) { it.note }

    @Test
    fun mapsTheOriginalFieldNumbersAndSelectsWithoutLoadingSiblings() = runTest {
        val mapping = Measurement.Storage.mapping()
        val readings = MappedRoot(mapping)
        val model = readings.model
        assertEquals("Measured", model.Meta.name)
        assertEquals(listOf(2u), model.Meta.reservedIndices)
        assertSame(mapping.model[3u], model[3u])
        val value = Measurement("first", 120.0)
        val row = readings.encode(value)
        assertEquals(listOf(1u, 3u), row.map { it.index })
        val other = RecordRoot(mapping.model)
        assertFailsWith<IllegalArgumentException> { other.recordValues(row) }
        assertFailsWith<IllegalArgumentException> { MappedRoot(Measurement.Storage.mapping("Measured"), model) }
        val direct = mapping.rowDecoder(model, amount)
        assertEquals(120.0, direct(row))
        assertFailsWith<IllegalArgumentException> { direct(other.rootValues(mapping.encode(value))) }
        assertFailsWith<IllegalArgumentException> { mapping.rowDecoder(RecordRoot(Measurement.Storage.mapping("Measured").model), amount) }
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to Existing, 2u to model))
        try {
            val previous = Existing.create { name with "old" }
            val existingKey = Existing.key(previous)
            assertIs<AddSuccess<*>>(store.execute(Existing.add(existingKey to previous)).statuses.single())
            val key = model.key(row)
            assertIs<AddSuccess<*>>(store.execute(model.add(key to row)).statuses.single())
            assertEquals(previous, store.execute(Existing.get(existingKey)).values.single().values)
            assertEquals(value, readings.decode(store.execute(model.get(key)).values.single().values))
            val request = readings.get(key, select = select(amount, note))
            val partial = store.execute(request.request).values.single().values
            assertEquals(listOf(3u), partial.map { it.index })
            val result = store.execute(request).rows.single().value
            assertEquals(value.amount, result[amount])
            assertEquals(FieldValue.Present(null), result.read(note))
            assertEquals(FieldValue.NotSelected, result.read(label))
            val pairs = readings.scan(select = project(label, amount, ::Pair), where = amount gt 100.0,
                allowTableScan = true)
            assertEquals("first" to 120.0, store.execute(pairs).rows.single().value)
            assertEquals(emptyList(), store.execute(readings.get(key, select = amount, where = amount lt 10.0)).rows)
        } finally {
            store.close()
        }
    }
}
