@file:OptIn(ExperimentalSerializationApi::class)

package maryk

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.serializer
import kotlinx.serialization.DeserializationStrategy
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.modules.EmptySerializersModule
import maryk.core.records.Field
import maryk.core.records.RecordOption
import maryk.core.properties.types.TypedValue
import maryk.core.records.RecordBuilder
import maryk.core.values.Values as NativeValues

/** Serialization positions belong to the Kotlin class. Storage indices belong to Maryk. */
internal fun <M : Any, T> DataModel<M>.encodeRecord(serializer: SerializationStrategy<T>, value: T): Values<M> =
    record {
        val marker = this@encodeRecord.field("present")
        if (marker is PresenceField<M>) this[marker] = true
        serializer.serialize(RecordEncoder(this@encodeRecord, this), value)
    }

private class RecordEncoder<M : Any>(
    private val model: DataModel<M>,
    private val builder: RecordBuilder<M>
) : AbstractEncoder() {
    override val serializersModule = EmptySerializersModule()
    private lateinit var current: Field<M, *>
    private var inlineType: SerialDescriptor? = null

    override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int) =
        descriptor.getElementName(index) !in model.omittedDefaults &&
            (model.field(descriptor.getElementName(index)) as? BoundField<*, *>)?.omitDefault != true

    override fun encodeElement(descriptor: SerialDescriptor, index: Int): Boolean {
        if (model.field(descriptor.getElementName(index)) == null) return false
        inlineType = null
        current = requireNotNull(model.field(descriptor.getElementName(index)))
        return true
    }

    override fun encodeInline(descriptor: SerialDescriptor): RecordEncoder<M> {
        inlineType = descriptor
        return this
    }

    override fun encodeNull() = Unit

    override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) =
        encodeString(enumDescriptor.getElementName(index))

    override fun encodeValue(value: Any) {
        when (val field = current) {
            is BoundField<M, *> -> putNative(field, field.store(when (inlineType) {
                serializer<UByte>().descriptor -> (value as Byte).toUByte()
                serializer<UShort>().descriptor -> (value as Short).toUShort()
                serializer<UInt>().descriptor -> (value as Int).toUInt()
                serializer<ULong>().descriptor -> (value as Long).toULong()
                else -> value
            }))
            is NumericField<M, *> -> putNative(field, field.stored(value))
            is OptionField<M> -> builder[field] = requireNotNull(field.option(value as String))
            is Field.Native<M, *> -> putNative(field, value)
            is Field.Text -> builder[field] = value as String
            is Field.Date -> builder[field] = LocalDate.parse(value as String)
            is Field.Flag -> builder[field] = value as Boolean
            is Field.Count -> builder[field] = value as Int
            is Field.Number -> builder[field] = value as Double
            else -> error("Expected structured value at ${field.name}")
        }
    }

    override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) {
        val field = current
        if (field is InstantField<M>) builder[field] = field.store(value as Instant)
        else if (field is BoundField<M, *>) putNative(field, field.store(requireNotNull(value)))
        else if (field is OptionField<M>) serializer.serialize(this, value)
        else if (field is Union<M>) try {
            serializer.serialize(VariantEncoder(field) { builder[field] = it }, value)
        } catch (error: InvalidRecord) {
            for (issue in error.issues) builder.issue(field.name + "." + issue.path, issue.code)
        }
        else if (field is EmbeddedListField<M, *> || field is SizedCollection<M, *>) serializer.serialize(this, value)
        else if (field is Field.Native<M, *>) putNative(field, requireNotNull(value))
        else if (field is Field.Embedded<M, *>) encodeChild(field, serializer, value)
        else super.encodeSerializableValue(serializer, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> putNative(field: Field.Native<M, T>, value: Any) {
        val fallback = (field as? BoundField<*, *>)?.missingValue
        if (fallback?.omitIfEqual == true && fallback.stored == value) return
        builder[field] = value as T
    }

    private fun <C : Any, T> encodeChild(field: Field.Embedded<M, C>, serializer: SerializationStrategy<T>, value: T) {
        try {
            builder[field] = field.child.encodeRecord(serializer, value)
        } catch (error: InvalidRecord) {
            for (issue in error.issues) builder.issue(field.name + "." + issue.path, issue.code)
        }
    }

    override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder {
        val field = current
        if (field is EmbeddedListField<M, *>) return recordList(field, collectionSize)
        return object : AbstractEncoder() {
            override val serializersModule = EmptySerializersModule()
            private val parts = ArrayList<Any>(collectionSize)
            override fun encodeValue(value: Any) { parts.add(value) }
            override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) =
                encodeString(enumDescriptor.getElementName(index))
            override fun endStructure(descriptor: SerialDescriptor) {
                when (field) {
                    is Field.Labels -> builder[field] = labels.assemble(parts)
                    is Field.Counts -> builder[field] = counts.assemble(parts)
                    is Field.Times -> builder[field] = times.assemble(parts)
                    is Field.Dictionary -> builder[field] = dictionary.assemble(parts)
                    is SizedCollection<M, *> -> assemble(field, parts)
                    else -> error("Unexpected collection at ${field.name}")
                }
            }
        }
    }

    private fun <T : Any> assemble(field: SizedCollection<M, T>, parts: List<Any>) {
        builder[field] = field.codec.assemble(parts)
    }

    private fun <C : Any> recordList(field: EmbeddedListField<M, C>, size: Int) = object : AbstractEncoder() {
        override val serializersModule = EmptySerializersModule()
        private val entries = ArrayList<Values<C>>(size)
        private var position = 0

        override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) {
            val index = position++
            try {
                entries.add(field.child.encodeRecord(serializer, value))
            } catch (error: InvalidRecord) {
                for (issue in error.issues) builder.issue("${field.name}[$index].${issue.path}", issue.code)
            }
        }

        override fun endStructure(descriptor: SerialDescriptor) {
            builder[field] = entries
        }
    }
}

/** Visit nullable positions even when absent so null cannot turn into a Kotlin default. */
internal class RecordDecoder(private val record: NativeValues<*>) : AbstractDecoder() {
    override val serializersModule = EmptySerializersModule()
    private var next = 0
    init {
        val marker = (record.dataModel as? DataModel<*>)?.field("present")
        if (marker is PresenceField<*> && record.original(marker.index) != true) {
            throw InvalidRecord(listOf(Issue(marker.name, "presence")))
        }
    }

    private var current: Any? = record
    private var bound: BoundField<*, *>? = null

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        if (current === record) return this
        if (current is TypedValue<*, *>) return VariantDecoder(current as TypedValue<*, *>)
        if (descriptor.kind == StructureKind.LIST) return ItemsDecoder((current as Collection<*>).toList())
        if (descriptor.kind == StructureKind.MAP) {
            val entries = current as Map<*, *>
            val parts = ArrayList<Any?>(entries.size * 2)
            for ((key, value) in entries) {
                parts.add(key)
                parts.add(value)
            }
            return ItemsDecoder(parts)
        }
        return RecordDecoder(current as NativeValues<*>)
    }

    private fun storedValue(name: String): Any? {
        val index = requireNotNull(record.dataModel[name]).index
        record.original(index)?.let { return it }
        val field = (record.dataModel as? DataModel<*>)?.field(index) as? Field.Native<*, *>
        return (field as? BoundField<*, *>)?.missingValue?.stored ?: field?.requiredDefault
    }

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        // Only a non-null optional field can opt into a Kotlin default on missing storage.
        // Missing nullable fields still decode as null, even when their Kotlin default differs.
        while (next < descriptor.elementsCount && (record.dataModel[descriptor.getElementName(next)] == null ||
            descriptor.isElementOptional(next) &&
            !descriptor.getElementDescriptor(next).isNullable &&
            storedValue(descriptor.getElementName(next)) == null
        )) next++
        if (next == descriptor.elementsCount) return CompositeDecoder.DECODE_DONE
        select(descriptor.getElementName(next))
        return next++
    }

    /** Read a single declared field, sharing the full decoder's wire conversions. */
    internal fun <V> readField(name: String, serializer: DeserializationStrategy<V>, missing: () -> V): V {
        select(name)
        if (current == null) {
            if (!serializer.descriptor.isNullable) return missing()
            return serializer.deserialize(this)
        }
        return decodeSerializableValue(serializer)
    }

    private fun select(name: String) {
        val field = requireNotNull(record.dataModel[name])
        val raw = storedValue(field.name)
        val spec = (record.dataModel as? DataModel<*>)?.field(field.index)
        if (spec is Field.Embedded<*, *> && raw != null && (raw as? NativeValues<*>)?.dataModel !== spec.child) {
            throw InvalidRecord(listOf(Issue(spec.name, "wrongModel")))
        }
        if (spec is EmbeddedListField<*, *> && raw is List<*>) {
            raw.forEachIndexed { index, item ->
                if ((item as? NativeValues<*>)?.dataModel !== spec.child) {
                    throw InvalidRecord(listOf(Issue("${spec.name}[$index]", "wrongModel")))
                }
            }
        }
        bound = spec as? BoundField<*, *>
        current = when {
            spec is InstantField<*> && raw is LocalDateTime -> spec.restore(raw).toString()
            spec is NumericField<*, *> && raw != null -> spec.bits(raw)
            spec is OptionField<*> && raw is RecordOption -> raw.name
            else -> raw
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> decodeSerializableValue(deserializer: DeserializationStrategy<T>): T {
        val mapped = bound ?: return super.decodeSerializableValue(deserializer)
        return mapped.restore(requireNotNull(current)) as T
    }

    internal fun nativeValue() = requireNotNull(current)

    override fun decodeNotNullMark() = current != null
    override fun decodeValue(): Any = when (val item = bound?.restore(current!!) ?: current) {
        is UByte -> item.toByte()
        is UShort -> item.toShort()
        is UInt -> item.toInt()
        is ULong -> item.toLong()
        else -> scalarValue(item)
    }
    private fun scalarValue(item: Any?): Any = when (item) {
        is LocalDate, is LocalDateTime, is LocalTime -> item.toString()
        else -> requireNotNull(item)
    }
    override fun decodeEnum(enumDescriptor: SerialDescriptor) = enumDescriptor.getElementIndex(decodeString())
}

private class ItemsDecoder(private val items: List<*>) : AbstractDecoder() {
    override val serializersModule = EmptySerializersModule()
    private var next = 0
    override fun decodeElementIndex(descriptor: SerialDescriptor) =
        if (next == items.size) CompositeDecoder.DECODE_DONE else next++
    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder =
        RecordDecoder(items[next - 1] as NativeValues<*>)
    override fun decodeValue(): Any = when (val item = items[next - 1]) {
        is LocalTime -> item.toString()
        else -> requireNotNull(item)
    }
    override fun decodeEnum(enumDescriptor: SerialDescriptor) = enumDescriptor.getElementIndex(decodeString())
}
