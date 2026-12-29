@file:OptIn(ExperimentalSerializationApi::class)

package maryk

import kotlinx.serialization.*
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.*
import kotlinx.serialization.json.*
import kotlinx.serialization.modules.EmptySerializersModule
import maryk.core.properties.definitions.*
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.properties.types.numeric.UInt16
import maryk.core.records.*
import maryk.core.values.Values as NativeValues

@SerialInfo
@Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
annotation class Variant(val index: UInt)

internal typealias Choice = TypedValue<MultiTypeEnum<Any>, Any>

internal class Case(
    val index: UInt, val tag: String, val key: String,
    val payload: IsUsableInMultiType<out Any, *>,
    val child: DataModel<Any>? = null,
    val choices: Set<String>? = null,
    val descriptor: SerialDescriptor? = null
)

internal class Union<M : Any>(
    index: UInt, name: String, required: Boolean,
    val discriminator: String, val cases: List<Case>, typeName: String,
    private val union: MultiTypeDefinition<MultiTypeEnum<Any>, Any> = variantType(
        typeName, cases.map { VariantDefinition(it.index, it.tag, it.payload) }, required
    )
) : Field.Native<M, Choice>(index, name, union) {
    fun case(tag: String) = cases.single { it.tag == tag }
    fun wrap(case: Case, value: Any): Choice = requireNotNull(union.typeEnum.resolve(case.index))(value)

    fun parse(input: JsonObject): Choice {
        val case = case(input.getValue(discriminator).jsonPrimitive.content)
        val body = JsonObject(input - discriminator)
        if (case.child != null) return wrap(case, case.child.parse(body, indexed = false, descriptor = case.descriptor))
        require(body.size == 1)
        val value = body.getValue(case.key).jsonPrimitive
        require(value != JsonNull)
        val decoded = when (val type = case.payload) {
            is EnumDefinition<*> -> requireNotNull(type.enum.resolve(value.content)).also { require(value.isString && it.name == value.content) }
            is NumberDefinition<*> -> value.content.toUShort().also { require(!value.isString) }
            else -> value.content.also { require(value.isString && (case.choices == null || it in case.choices)) }
        }
        return wrap(case, decoded)
    }

    fun json(value: TypedValue<*, *>): JsonObject = buildJsonObject {
        val case = case(value.type.name)
        put(discriminator, case.tag)
        when (val payload = value.value) {
            is RecordOption -> put(case.key, payload.name)
            is UShort -> put(case.key, payload.toInt())
            is String -> put(case.key, payload)
            is NativeValues<*> -> for ((name, item) in payload.json(false, case.descriptor)) put(name, item)
            else -> error("Unsupported payload of ${case.tag}")
        }
    }
}

private fun SerialDescriptor.variantIndex() = requireNotNull(annotations.filterIsInstance<Variant>().singleOrNull()) {
    "Missing @Variant on $serialName"
}.index

internal fun SerialDescriptor.numberedOptions(): EnumDefinition<RecordOption>? {
    val options = elementNames.mapIndexed { pos, label ->
        getElementAnnotations(pos).filterIsInstance<Variant>().singleOrNull()?.index to label
    }
    if (options.all { it.first == null }) return null
    val fixed = options.associate { requireNotNull(it.first) { "Missing @Variant on $serialName.${it.second}" } to it.second }
    require(fixed.size == options.size) { "Duplicate index in $serialName" }
    return indexedOptions(serialName.substringAfterLast('.'), fixed)
}

internal class OptionField<M : Any>(index: UInt, name: String, val options: EnumDefinition<RecordOption>) :
    Field.Native<M, RecordOption>(index, name, options) {
    fun option(label: String) = options.enum.cases().singleOrNull { it.name == label }
}

internal fun <M : Any> union(
    index: UInt, name: String, descriptor: SerialDescriptor, required: Boolean, parents: Set<String>, catalog: LayoutIndex,
    binding: (SerialDescriptor) -> StorageBinding<*>?
): Union<M> {
    val tag = descriptor.annotations.filterIsInstance<JsonClassDiscriminator>().singleOrNull()?.discriminator ?: "type"
    val variants = descriptor.getElementDescriptor(1)
    val cases = (0 until variants.elementsCount).map { i ->
        val variant = variants.getElementDescriptor(i)
        val label = variant.serialName
        require(tag !in variant.elementNames) { "$label uses discriminator '$tag' as a field" }
        val number = variant.variantIndex()
        if (catalog.contains(variant)) {
            val child = schema<Any>(variant, parents, catalog, binding = binding)
            return@map Case(number, label, "", EmbeddedValuesDefinition(dataModel = { child }), child, descriptor = variant)
        }
        require(variant.elementsCount == 1) { "Declare numbered properties on $label" }
        val element = variant.getElementDescriptor(0)
        require(!element.isNullable)
        val payload = when {
            element == serializer<UShort>().descriptor -> NumberDefinition(type = UInt16)
            element == serializer<String>().descriptor -> StringDefinition()
            element.kind == SerialKind.ENUM -> element.numberedOptions() ?: StringDefinition()
            else -> error("Declare numbered properties on $label")
        }
        Case(number, label, variant.getElementName(0), payload,
            choices = element.takeIf { it.kind == SerialKind.ENUM }?.elementNames?.toSet())
    }
    return Union(index, name, required, tag, cases, descriptor.nonNullOriginal.serialName.substringAfterLast('.') + "Type")
}

/** The sealed serializer emits a name followed by the concrete serializer. */
internal class VariantEncoder(
    private val field: Union<*>, private val write: (Choice) -> Unit
) : AbstractEncoder() {
    override val serializersModule = EmptySerializersModule()
    private lateinit var case: Case
    override fun encodeString(value: String) { case = field.case(value) }
    override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) {
        val model = case.child
        if (model != null) {
            write(field.wrap(case, model.encodeRecord(serializer, value)))
            return
        }
        serializer.serialize(object : AbstractEncoder() {
            override val serializersModule = EmptySerializersModule()
            override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int) = true
            override fun encodeString(value: String) = write(field.wrap(case, value))
            override fun encodeShort(value: Short) = write(field.wrap(case, value.toUShort()))
            override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
                val label = enumDescriptor.getElementName(index)
                val options = case.payload as? EnumDefinition<*>
                write(field.wrap(case, options?.enum?.resolve(label) ?: label))
            }
        }, value)
    }
}

internal class VariantDecoder(private val choice: TypedValue<*, *>) : AbstractDecoder() {
    override val serializersModule = EmptySerializersModule()
    private var next = 0
    override fun decodeElementIndex(descriptor: SerialDescriptor) =
        if (next == 2) CompositeDecoder.DECODE_DONE else next++
    override fun decodeString() = choice.type.name
    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        val item = choice.value
        if (item is NativeValues<*>) return RecordDecoder(item)
        return object : AbstractDecoder() {
            override val serializersModule = EmptySerializersModule()
            private var read = false
            override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
                if (read) return CompositeDecoder.DECODE_DONE
                read = true
                return 0
            }
            override fun decodeString() = item as String
            override fun decodeShort() = (item as UShort).toShort()
            override fun decodeEnum(enumDescriptor: SerialDescriptor) =
                enumDescriptor.getElementIndex((item as? RecordOption)?.name ?: item as String)
        }
    }
}
