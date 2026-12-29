package maryk.core.properties.definitions

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.DefNotFoundException
import maryk.core.models.DefinitionModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.contextual.ContextualModelReferenceDefinition
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.properties.definitions.wrapper.ConstructorArgument
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.ReferenceDefinitionWrapper
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.exceptions.InvalidSizeException
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.values.SimpleObjectValues
import maryk.lib.exceptions.ParseException

/** Definition for a reference to another DataObject*/
class ReferenceDefinition<DM : IsRootDataModel>(
    override val required: Boolean = true,
    override val final: Boolean = false,
    override val unique: Boolean = false,
    override val minValue: Key<DM>? = null,
    override val maxValue: Key<DM>? = null,
    override val default: Key<DM>? = null,
    internal val dataModelReference: () -> IsDataModelReference<DM>,
) : IsReferenceDefinition<DM, IsPropertyContext> {
    constructor(
        required: Boolean = true,
        final: Boolean = false,
        unique: Boolean = false,
        dataModel: () -> DM,
        minValue: Key<DM>? = null,
        maxValue: Key<DM>? = null,
        default: Key<DM>? = null,
    ) : this(required, final, unique, minValue, maxValue, default, dataModelReference = {
        DataModelReference(dataModel())
    })

    override val propertyDefinitionType = PropertyDefinitionType.Reference
    override val wireType = LENGTH_DELIMITED
    override val byteSize get() = internalDataModelReference.keyLength ?: dataModel.Meta.keyByteSize

    override val internalDataModelReference by lazy {
        dataModelReference.invoke()
    }
    override val dataModel: DM by lazy {
        internalDataModelReference.get()
    }

    override fun calculateStorageByteLength(value: Key<DM>): Int {
        validateByteSize(value)
        return this.byteSize
    }

    override fun writeStorageBytes(value: Key<DM>, writer: (byte: Byte) -> Unit) {
        validateByteSize(value)
        value.writeBytes(writer)
    }

    override fun readStorageBytes(length: Int, reader: () -> Byte): Key<DM> {
        if (length != byteSize) {
            throw ParseException("Invalid storage byte length for Reference: $length != $byteSize")
        }

        return Key<DM>(ByteArray(byteSize) { reader() })
    }

    override fun calculateTransportByteLength(value: Key<DM>) = calculateStorageByteLength(value)

    override fun validateWithRef(
        previousValue: Key<DM>?,
        newValue: Key<DM>?,
        refGetter: () -> IsPropertyReference<Key<DM>, IsPropertyDefinition<Key<DM>>, *>?
    ) {
        if (newValue != null && newValue.size != byteSize) {
            throw InvalidSizeException(
                refGetter(), newValue.toHex(), byteSize.toUInt(), byteSize.toUInt()
            )
        }

        super<IsReferenceDefinition>.validateWithRef(previousValue, newValue, refGetter)
    }

    override fun fromString(string: String) = try {
        Key<DM>(string).also(::validateByteSize)
    } catch (e: IllegalArgumentException) {
        throw ParseException(string, e)
    }

    override fun fromNativeType(value: Any) =
        if (value is ByteArray && value.size == this.byteSize) {
            Key<DM>(value)
        } else {
            null
        }

    private fun validateByteSize(value: Key<DM>) {
        if (value.size != byteSize) {
            throw ParseException("Invalid storage byte length for Reference: ${value.size} != $byteSize")
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReferenceDefinition<*>) return false

        if (required != other.required) return false
        if (final != other.final) return false
        if (unique != other.unique) return false
        if (minValue != other.minValue) return false
        if (maxValue != other.maxValue) return false
        if (default != other.default) return false
        if (internalDataModelReference.name != other.internalDataModelReference.name) return false

        return true
    }

    override fun hashCode(): Int {
        var result = required.hashCode()
        result = 31 * result + final.hashCode()
        result = 31 * result + unique.hashCode()
        result = 31 * result + (minValue?.hashCode() ?: 0)
        result = 31 * result + (maxValue?.hashCode() ?: 0)
        result = 31 * result + (default?.hashCode() ?: 0)
        result = 31 * result + internalDataModelReference.name.hashCode()
        return result
    }

    object Model : DefinitionModel<ReferenceDefinition<*>>() {
        val required by boolean(1u, ReferenceDefinition<*>::required, default = true)
        val final by boolean(2u, ReferenceDefinition<*>::final, default = false)
        val unique by boolean(3u, ReferenceDefinition<*>::unique, default = false)
        val minValue by flexBytes(4u, ReferenceDefinition<*>::minValue)
        val maxValue by flexBytes(5u, ReferenceDefinition<*>::maxValue)
        val default by flexBytes(6u, ReferenceDefinition<*>::default)
        val dataModel by contextual(
            index = 7u,
            definition = ContextualModelReferenceDefinition(
                contextualResolver = { context: ContainsDefinitionsContext?, name ->
                    context?.let {
                        @Suppress("UNCHECKED_CAST")
                        it.dataModels[name] as? IsDataModelReference<IsRootDataModel>
                            ?: throw DefNotFoundException("ObjectDataModel of name $name not found on dataModels")
                    } ?: throw ContextNotFoundException()
                }
            ),
            getter = {
                @Suppress("UNCHECKED_CAST")
                it.dataModelReference as () -> IsDataModelReference<IsRootDataModel>
            },
            toSerializable = { value, _ ->
                value?.invoke()
            },
            fromSerializable = {
                { it!! }
            },
            capturer = { context, dataModelRef ->
                if (!context.dataModels.containsKey(dataModelRef.name)) {
                    context.dataModels[dataModelRef.name] = dataModelRef
                }
            }
        )

        // The wire representation is Bytes even when the Kotlin getter returns a Key.
        private fun IsDefinitionWrapper<Bytes, *, *, ReferenceDefinition<*>>.keyArgument() =
            ConstructorArgument(this) { invoke<Bytes?>(this@keyArgument.index)?.let { Key<IsRootDataModel>(it.bytes) } }

        private val minimum = minValue.keyArgument()
        private val maximum = maxValue.keyArgument()
        private val initial = default.keyArgument()

        override fun invoke(values: SimpleObjectValues<ReferenceDefinition<*>>) =
            values.construct(required, final, unique, minimum, maximum, initial, dataModel, ::ReferenceDefinition)
    }
}

fun <DM: IsRootDataModel, TO, DO: Any> IsObjectDataModel<DO>.reference(
    index: UInt,
    getter: (DO) -> TO?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Key<DM>? = null,
    maxValue: Key<DM>? = null,
    default: Key<DM>? = null,
    dataModel: () -> DM,
    alternativeNames: Set<String>? = null,
): ObjectDefinitionWrapperDelegateLoader<FixedBytesDefinitionWrapper<Key<DM>, TO, IsPropertyContext, ReferenceDefinition<DM>, DO>, DO, IsPropertyContext> =
    reference(index, getter, name, required, final, sensitive,  unique, minValue, maxValue, default, dataModel, alternativeNames, toSerializable = null)

fun <DM: IsRootDataModel> IsValuesDataModel.reference(
    index: UInt,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Key<DM>? = null,
    maxValue: Key<DM>? = null,
    default: Key<DM>? = null,
    dataModel: () -> DM,
    alternativeNames: Set<String>? = null,
) = DefinitionWrapperDelegateLoader(this) { propName ->
    ReferenceDefinitionWrapper<Key<DM>, DM, IsReferenceDefinition<DM, IsPropertyContext>, Any>(
        index,
        name ?: propName,
        ReferenceDefinition(required, final, unique, dataModel, minValue, maxValue, default) as IsReferenceDefinition<DM, IsPropertyContext>,
        alternativeNames,
        sensitive,
    )
}

fun <DM: IsRootDataModel, TO, DO: Any, CX: IsPropertyContext> IsObjectDataModel<DO>.reference(
    index: UInt,
    getter: (DO) -> TO?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    sensitive: Boolean = false,
    unique: Boolean = false,
    minValue: Key<DM>? = null,
    maxValue: Key<DM>? = null,
    default: Key<DM>? = null,
    dataModel: () -> DM,
    alternativeNames: Set<String>? = null,
    toSerializable: ((TO?, CX?) -> Key<DM>?)? = null,
    fromSerializable: ((Key<DM>?) -> TO?)? = null,
    shouldSerialize: ((Any) -> Boolean)? = null,
    capturer: ((CX, Key<DM>) -> Unit)? = null,
) = ObjectDefinitionWrapperDelegateLoader(this) { propName ->
    FixedBytesDefinitionWrapper(
        index,
        name ?: propName,
        ReferenceDefinition(required, final, unique, dataModel, minValue, maxValue, default),
        alternativeNames,
        sensitive,
        getter = getter,
        capturer = capturer,
        toSerializable = toSerializable,
        fromSerializable = fromSerializable,
        shouldSerialize = shouldSerialize
    )
}
