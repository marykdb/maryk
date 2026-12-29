package maryk.core.properties.definitions

import maryk.core.definitions.MarykPrimitive
import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.ContextualDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.contextual.ContextTransformerDefinition
import maryk.core.properties.definitions.contextual.ContextValueTransformDefinition
import maryk.core.properties.definitions.contextual.ContextualValueDefinition
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.enum.IndexedEnum
import maryk.core.properties.enum.IndexedEnumComparable
import maryk.core.properties.enum.IndexedEnumDefinition
import maryk.core.properties.enum.MAX_ENUM_INDEX
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.exceptions.OutOfRangeException
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.MapKeyReference
import maryk.core.properties.references.SetItemReference
import maryk.core.protobuf.WriteCacheReader
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.values.ObjectValues
import maryk.core.values.construct
import maryk.lib.exceptions.ParseException

private typealias DecodedEnum = EnumDefinition<IndexedEnumComparable<Any>>

/** Definition for Enum properties */
data class EnumDefinition<E : IndexedEnumComparable<E>>(
    override val required: Boolean = true,
    override val final: Boolean = false,
    override val unique: Boolean = false,
    override val minValue: E? = null,
    override val maxValue: E? = null,
    override val default: E? = null,
    val enum: IndexedEnumDefinition<E>
) :
    IsComparableDefinition<E, IsPropertyContext>,
    IsSerializableFixedBytesEncodable<E, IsPropertyContext>,
    IsTransportablePropertyDefinitionType<E>,
    HasDefaultValueDefinition<E> {
    override val propertyDefinitionType = PropertyDefinitionType.Enum
    override val wireType = enum.wireType
    override val byteSize = enum.byteSize

    init {
        // Check enum
        enum.check()
    }

    override fun validateWithRef(
        previousValue: E?,
        newValue: E?,
        refGetter: () -> IsPropertyReference<E, IsPropertyDefinition<E>, *>?
    ) {
        if (newValue != null && newValue.index > MAX_ENUM_INDEX) {
            // An invalid key/item cannot itself be encoded in the error's reference.
            val reference = when (val reference = refGetter()) {
                is MapKeyReference<*, *, *> -> reference.parentReference
                is SetItemReference<*, *> -> reference.parentReference
                else -> reference
            }
            throw OutOfRangeException(reference, newValue.index.toString(), "0", MAX_ENUM_INDEX.toString())
        }
        if (newValue != null && enum.resolve(newValue.index) == null) {
            val reference = when (val reference = refGetter()) {
                is MapKeyReference<*, *, *> -> reference.parentReference
                is SetItemReference<*, *> -> reference.parentReference
                else -> reference
            }
            throw InvalidValueException(reference, "Unknown enum index ${newValue.index} for ${enum.name}")
        }
        super<IsComparableDefinition>.validateWithRef(previousValue, newValue, refGetter)
    }

    override fun readStorageBytes(length: Int, reader: () -> Byte) =
        enum.readStorageBytes(length, reader)

    override fun calculateStorageByteLength(value: E) = enum.calculateStorageByteLength(value)

    override fun writeStorageBytes(value: E, writer: (byte: Byte) -> Unit) {
        enum.writeStorageBytes(value, writer)
    }

    override fun readTransportBytes(
        length: Int,
        reader: () -> Byte,
        context: IsPropertyContext?,
        earlierValue: E?
    ) =
        enum.readTransportBytes(length, reader, context, earlierValue)

    override fun calculateTransportByteLength(value: E) =
        enum.calculateTransportByteLength(value)

    override fun writeTransportBytes(
        value: E,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: IsPropertyContext?
    ) =
        enum.writeTransportBytes(value, cacheGetter, writer, context)

    override fun asString(value: E) =
        enum.asString(value)

    override fun fromString(string: String): E =
        enum.resolve(string) ?: throw ParseException(string)

    @Suppress("UNCHECKED_CAST")
    override fun fromNativeType(value: Any): E? = value as? E

    /** Override equals to handle enum cases comparison */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EnumDefinition<*>) return false

        if (required != other.required) return false
        if (final != other.final) return false
        if (unique != other.unique) return false
        if (minValue != other.minValue && minValue?.index != other.minValue?.index) return false
        if (maxValue != other.maxValue && maxValue?.index != other.maxValue?.index) return false
        if (default != other.default && default?.index != other.default?.index) return false
        if (enum.name != other.enum.name) return false
        if (!areEnumsEqual(enum.cases(), other.enum.cases())) return false
        if (wireType != other.wireType) return false
        if (byteSize != other.byteSize) return false

        return true
    }

    /** Override hashCode to handle enum cases comparison */
    override fun hashCode(): Int {
        var result = required.hashCode()
        result = 31 * result + final.hashCode()
        result = 31 * result + unique.hashCode()
        result = 31 * result + (minValue?.index?.hashCode() ?: 0)
        result = 31 * result + (maxValue?.index?.hashCode() ?: 0)
        result = 31 * result + (default?.index?.hashCode() ?: 0)
        result = 31 * result + enum.name.hashCode()
        result = 31 * result + enumsHashCode(enum.cases())
        result = 31 * result + wireType.hashCode()
        result = 31 * result + byteSize
        return result
    }

    override fun compatibleWith(
        definition: IsPropertyDefinition<*>,
        checkedDataModelNames: MutableList<String>?,
        addIncompatibilityReason: ((String) -> Unit)?,
    ): Boolean {
        var compatible = super<IsSerializableFixedBytesEncodable>.compatibleWith(definition, checkedDataModelNames, addIncompatibilityReason)

        if (definition is EnumDefinition) {
            compatible = enum.compatibleWith(definition.enum, checkedDataModelNames, addIncompatibilityReason) && compatible
            for (storedCase in definition.enum.cases()) {
                if (enum.resolve(storedCase.index) == null) {
                    addIncompatibilityReason?.invoke("Stored enum index ${storedCase.index} is no longer readable. Keep a reader for it or migrate its values.")
                    compatible = false
                }
            }
        }

        return compatible
    }

    override fun getAllDependencies(dependencySet: MutableList<MarykPrimitive>) {
        // Case equality can span separately named enums, especially after dynamic decoding.
        // A stored definition is referenced by name and must retain both declarations.
        if (dependencySet.none { it === enum || (it is IndexedEnumDefinition<*> && it.name == enum.name && enum == it) }) {
            dependencySet += enum
        }
    }

    object Model : ContextualDataModel<EnumDefinition<*>, Model, ContainsDefinitionsContext, EnumDefinitionContext>(
        contextTransformer = { EnumDefinitionContext(it) },
    ) {
        val required by boolean(1u, EnumDefinition<*>::required, default = true)
        val final by boolean(2u, EnumDefinition<*>::final, default = false)
        val unique by boolean(3u, EnumDefinition<*>::unique, default = false)
        val enum by contextual(
            index = 4u,
            getter = EnumDefinition<*>::enum,
            definition = ContextValueTransformDefinition(
                definition = ContextTransformerDefinition(
                    definition = EmbeddedObjectDefinition(
                        dataModel = { IndexedEnumDefinition.Model }
                    ),
                    contextTransformer = {
                        it?.definitionsContext
                    }
                ),
                valueTransformer = { context: EnumDefinitionContext?, value ->
                    if (value.optionalCases == null) {
                        context?.let { c ->
                            c.definitionsContext?.let {
                                it.enums[value.name] ?: throw ParseException("Enum ${value.name} is not Defined")
                            }
                        } ?: throw ContextNotFoundException()
                    } else {
                        value
                    }
                }
            ),
            capturer = { context, value ->
                @Suppress("UNCHECKED_CAST")
                context.enumDefinition =
                    EnumDefinition(enum = value as IndexedEnumDefinition<IndexedEnumComparable<Any>>)
            }
        )
        val minValue by contextual(
            index = 5u,
            getter = EnumDefinition<*>::minValue,
            definition = ContextualValueDefinition(
                contextualResolver = { context: EnumDefinitionContext? ->
                    @Suppress("UNCHECKED_CAST")
                    context?.enumDefinition as IsValueDefinition<Any, IsPropertyContext>
                }
            )
        )
        val maxValue by contextual(
            index = 6u,
            getter = EnumDefinition<*>::maxValue,
            definition = ContextualValueDefinition(
                contextualResolver = { context: EnumDefinitionContext? ->
                    @Suppress("UNCHECKED_CAST")
                    context?.enumDefinition as IsValueDefinition<Any, IsPropertyContext>
                }
            )
        )
        val default by contextual(
            index = 7u,
            getter = EnumDefinition<*>::default,
            definition = ContextualValueDefinition(
                contextualResolver = { context: EnumDefinitionContext? ->
                    @Suppress("UNCHECKED_CAST")
                    context?.enumDefinition as IsValueDefinition<Any, IsPropertyContext>
                }
            )
        )

        override fun invoke(values: ObjectValues<EnumDefinition<*>, Model>): EnumDefinition<*> =
            values.construct(
                DecodedEnum::required, DecodedEnum::final, DecodedEnum::unique, DecodedEnum::minValue,
                DecodedEnum::maxValue, DecodedEnum::default, DecodedEnum::enum, ::EnumDefinition,
            )
    }
}

private fun areEnumsEqual(enumValues: List<IndexedEnum>, otherValues: List<IndexedEnum>): Boolean {
    if (enumValues === otherValues) {
        return true
    }
    if (otherValues.size != enumValues.size) {
        return false
    }
    enumValues.forEachIndexed { index, item ->
        if (item.index != otherValues[index].index) {
            return false
        }
    }
    return true
}

private fun enumsHashCode(enumValues: List<IndexedEnum>): Int {
    var result = 1
    for (it in enumValues) {
        result = 31 * result + it.index.hashCode()
    }
    return result
}

class EnumDefinitionContext(
    val definitionsContext: ContainsDefinitionsContext?
) : IsPropertyContext {
    var enumDefinition: EnumDefinition<IndexedEnumComparable<Any>>? = null
}

fun <E : IndexedEnumComparable<E>> IsValuesDataModel.enum(
    index: UInt,
    enum: IndexedEnumDefinition<E>,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: E? = null,
    maxValue: E? = null,
    default: E? = null,
    alternativeNames: Set<String>? = null,
) = DefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper<E, E, IsPropertyContext, EnumDefinition<E>, Any>(
        index,
        name ?: propName,
        EnumDefinition(required, final, unique, minValue, maxValue, default, enum),
        alternativeNames,
        sensitive,
    )
}

fun <E : IndexedEnumComparable<E>, TO, DO: Any> IsObjectDataModel<DO>.enum(
    index: UInt,
    getter: (DO) -> TO?,
    enum: IndexedEnumDefinition<E>,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: E? = null,
    maxValue: E? = null,
    default: E? = null,
    alternativeNames: Set<String>? = null,
): ObjectDefinitionWrapperDelegateLoader<FixedBytesDefinitionWrapper<E, TO, IsPropertyContext, EnumDefinition<E>, DO>, DO, IsPropertyContext> =
    enum(index, getter, enum, name, required, final, sensitive,  unique, minValue, maxValue, default, alternativeNames, toSerializable = null)

fun <E : IndexedEnumComparable<E>, TO, DO: Any, CX: IsPropertyContext> IsObjectDataModel<DO>.enum(
    index: UInt,
    getter: (DO) -> TO?,
    enum: IndexedEnumDefinition<E>,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: E? = null,
    maxValue: E? = null,
    default: E? = null,
    alternativeNames: Set<String>? = null,
    toSerializable: ((TO?, CX?) -> E?)? = null,
    fromSerializable: ((E?) -> TO?)? = null,
    shouldSerialize: ((Any) -> Boolean)? = null,
    capturer: ((CX, E) -> Unit)? = null,
) = ObjectDefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper(
        index,
        name ?: propName,
        EnumDefinition(required, final, unique, minValue, maxValue, default, enum),
        alternativeNames,
        sensitive,
        getter = getter,
        capturer = capturer,
        toSerializable = toSerializable,
        fromSerializable = fromSerializable,
        shouldSerialize = shouldSerialize
    )
}
