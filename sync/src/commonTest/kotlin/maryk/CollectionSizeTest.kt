package maryk

import maryk.core.models.ObjectDataModel
import kotlinx.datetime.LocalTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import maryk.contract.recordSchema
import maryk.core.properties.definitions.HasSizeDefinition
import maryk.sync.DeviceCodec
import kotlin.test.*

@Serializable private enum class BatchChoice { @SerialName("a.b") First, @SerialName("x|y") Second }

@Serializable
private data class BatchEntry(val key: String) {
    object Storage : ObjectDataModel<BatchEntry, Storage>(mappedLayout("BatchEntry")) {
        val key by string(index = 1u, getter = BatchEntry::key)
    }
}

@Serializable
private data class Batch(
    val tags: List<String>,
    val counts: List<Int>,
    val times: List<LocalTime>,
    val categories: List<BatchChoice>,
    val unique: Set<String>,
    val codes: Map<BatchChoice, String>,
    val items: List<BatchEntry>,
    val notes: Map<String, String>?
) {
    object Storage : ObjectDataModel<Batch, Storage>(mappedLayout("Batch")) {
        init { include(BatchEntry.Storage) }
        val tags by list(index = 1u, getter = Batch::tags, minSize = 2, maxSize = 3)
        val counts by list(index = 2u, getter = Batch::counts, minSize = 1)
        val times by list(index = 3u, getter = Batch::times, minSize = 1)
        val categories by list(index = 4u, getter = Batch::categories, minSize = 1, maxSize = 2)
        val unique by list(index = 5u, getter = Batch::unique, minSize = 2, maxSize = 2)
        val codes by map(index = 6u, getter = Batch::codes, minSize = 1, maxSize = 2)
        val items by list(index = 7u, getter = Batch::items, minSize = 1, maxSize = 2)
        val notes by map(index = 8u, getter = Batch::notes, minSize = 1)
    }
}

@Serializable
private data class BadListBounds(val tags: List<Int>) {
    object Storage : ObjectDataModel<BadListBounds, Storage>(mappedLayout("BadListBounds")) {
        val tags by list(index = 1u, getter = BadListBounds::tags, minSize = 4, maxSize = 3)
    }
}

class CollectionSizeTest {
    private val sample = Batch(listOf("abc", "abc"), listOf(1), listOf(LocalTime(8, 15)),
        listOf(BatchChoice.First, BatchChoice.Second), setOf("a", "b"), mapOf(BatchChoice.Second to "second"),
        listOf(BatchEntry("hello")), mapOf("a" to ""))
    private val mapping = Batch.Storage.mapping()
    private val device = DeviceCodec(Batch.Storage)

    @Test fun collectionsRetainTheirNativeLayoutAndWireTypes() {
        for (item in listOf(sample, sample.copy(tags = sample.tags + "d", notes = null))) {
            val encoded = mapping.encode(item)
            mapping.model.validate(encoded)
            assertEquals(item, mapping.decode(encoded))
            assertEquals(item, device.unpack(mapping.packValue(item)))
            assertEquals(item, mapping.unpack(device.packValue(item)))
        }
        val fields = recordSchema(mapping.model).getValue("properties").jsonObject
        for ((i, field) in mapping.model.fields.withIndex()) {
            val definition = mapping.model[field.index]!!.definition as HasSizeDefinition
            assertEquals(if (i == 0 || i == 4) 2u else 1u, definition.minSize, field.name)
            val bounds = if (i == 5 || i == 7) "Properties" else "Items"
            val schema = fields.getValue(field.name).jsonObject
            val shape = schema["anyOf"]?.jsonArray?.first()?.jsonObject ?: schema
            assertEquals(definition.minSize!!.toInt(), shape.getValue("min$bounds").jsonPrimitive.int)
            if (i in listOf(0, 3, 4, 5, 6)) {
                assertEquals(definition.maxSize!!.toInt(), shape.getValue("max$bounds").jsonPrimitive.int)
            }
        }
        assertFailsWith<IllegalArgumentException> { BadListBounds.Storage.mapping() }
        assertFailsWith<IllegalArgumentException> { DeviceCodec(BadListBounds.Storage) }
    }

    @Test fun limitsApplyToActualSizesAndBothInputDirections() {
        for (bad in listOf(sample.copy(tags = listOf("two")), sample.copy(tags = List(4) { "a" }),
            sample.copy(counts = emptyList()), sample.copy(times = emptyList()),
            sample.copy(categories = emptyList()), sample.copy(unique = setOf("d")),
            sample.copy(codes = emptyMap()), sample.copy(items = emptyList()), sample.copy(notes = emptyMap()))) {
            val deviceError = assertFailsWith<InvalidRecord> { device.packValue(bad) }
            val modelError = assertFailsWith<InvalidRecord> { mapping.encode(bad) }
            assertEquals(deviceError.issues.map { it.path }, modelError.issues.map { it.path })
        }
        val raw = mapping.packValue(sample)
        for ((from, to) in listOf("[1]" to "[\"1\"]", "a.b" to "axb", "x|y" to "x",
            "[\"abc\",\"abc\"]" to "[]", "[\"a\",\"b\"]" to "[\"a\",\"a\"]")) {
            assertContains(raw, from)
            assertFailsWith<InvalidRecord> { mapping.unpack(raw.replace(from, to)) }
        }
        assertFailsWith<InvalidRecord> { device.unpack(raw.replace("[\"abc\",\"abc\"]", "[]")) }
        assertFailsWith<InvalidRecord> { device.unpack(raw.replace("[\"a\",\"b\"]", "[\"a\",\"a\"]")) }
    }
}
