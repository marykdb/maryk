package maryk.core.values

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.DefNotFoundException
import maryk.core.inject.AnyInject
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsStorableDataModel
import maryk.core.models.IsTypedDataModel
import maryk.core.models.IsTypedObjectDataModel
import maryk.core.models.serializers.IsDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.copyDefaultValue
import maryk.core.properties.definitions.HasDefaultValueDefinition
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.wrapper.AbstractDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.MissingIsNull
import maryk.core.properties.exceptions.PropertyConversionDirection
import maryk.core.properties.exceptions.PropertyConversionException
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.CanContainListItemReference
import maryk.core.properties.references.CanContainMapItemReference
import maryk.core.properties.references.CanContainSetItemReference
import maryk.core.properties.references.CanHaveComplexChildReference
import maryk.core.properties.references.matchesFilterValue
import maryk.core.properties.references.resolvePath
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.TypedValue
import maryk.core.query.RequestContext
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.matchesFilterWithPresence
import maryk.core.properties.definitions.index.matchesNamedSearchIndex
import maryk.core.properties.definitions.index.matchesNamedSearchIndexPrefix
import maryk.core.properties.definitions.index.matchesNamedSearchIndexRegex
import maryk.lib.exceptions.ParseException

typealias AnyAbstractValues = AbstractValues<Any, IsTypedDataModel<Any>>

/**
 * Contains a [values] with all values related to a DataObject of [dataModel]
 */
abstract class AbstractValues<DO : Any, DM : IsTypedDataModel<DO>> : IsValues<DM> {
    abstract val dataModel: DM
    internal abstract val values: IsValueItems
    abstract val context: RequestContext?

    /** Retrieve the values size */
    val size get() = values.size

    override fun iterator() = values.iterator()

    /**
     * Utility method to check and values a value to a constructor property
     */
    inline operator fun <reified T> invoke(index: UInt): T {
        val value = this.original(index)
        val valueDef = this.dataModel[index] ?: throw DefNotFoundException("Value definition of index $index is missing")
        return process(valueDef, value, null is T) { it is T }
    }

    fun <T> process(
        valueDef: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>,
        value: Any?,
        nullAllowed: Boolean,
        isType: (Any?) -> Boolean
    ): T = readChecked(valueDef, value, nullAllowed, isType)

    // Inline only the type checks. Keep conversion and error paths shared across fields.
    internal inline fun <T> readChecked(
        valueDef: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>,
        value: Any?,
        nullAllowed: Boolean,
        isType: (Any?) -> Boolean
    ): T {
        val transformedValue = converted(valueDef, value)
        @Suppress("UNCHECKED_CAST")
        return when {
            isType(transformedValue) -> transformedValue as T
            isType(value) -> value as T
            else -> missingOrInvalid(valueDef, value, nullAllowed) as T
        }
    }

    internal inline fun <reified V> readField(
        definition: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>, raw: Any?
    ): V {
        val value = converted(definition, raw)
        if (value is V) return value
        if (raw is V) return raw
        return missingOrInvalid(definition, raw, null is V) as V
    }

    private fun converted(valueDef: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>, value: Any?): Any? {
        if (value == null && valueDef is AbstractDefinitionWrapper) {
            val source = valueDef.defaultSource
            if (source === MissingIsNull) return null
            if (source != null) return convert(valueDef, source.copyDefaultValue() ?: return null)
        }
        val raw = if (value is AnyInject) value.resolve(context ?: throw ContextNotFoundException()) else value
        return convert(valueDef, raw)
    }

    private fun convert(valueDef: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>, value: Any?): Any? =
        valueDef.convertToCurrentValue(value)

    private fun missingOrInvalid(
        valueDef: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>,
        value: Any?,
        nullAllowed: Boolean
    ): Nothing? {
        return when {
            value == null && nullAllowed -> null
            value == Unit -> {
                if (valueDef.required) {
                    throw ParseException("Property '${valueDef.name}' with value '$value' should be non null because is required")
                } else null
            }
            else -> throw ParseException(
                "Property '${valueDef.name}' with value '$value' should be of type ${(valueDef.definition as? IsTransportablePropertyDefinitionType<*>)?.propertyDefinitionType?.name ?: "unknown"} ${valueDef.definition}"
            )
        }
    }

    /** Mutate Values with [pairToAddCreator]. */
    fun mutate(pairToAddCreator: DM.() -> Array<ValueItem>) {
        val mutableValues = values as MutableValueItems
        pairToAddCreator(this.dataModel).forEach { mutableValues += it }
    }

    /** Get property from values with wrapper in [getProperty] and convert it to native usage */
    fun <TI : Any, TO : Any> get(getProperty: DM.() -> IsDefinitionWrapper<TI, TO, *, DO>): TO? {
        @Suppress("UNCHECKED_CAST")
        return this.invoke(getProperty as DM.() -> IsDefinitionWrapper<TI, Any, *, DO>) as TO?
    }

    /** Get property from values with wrapper in [getProperty] and convert it to native usage */
    @OptIn(kotlin.experimental.ExperimentalTypeInference::class)
    @OverloadResolutionByLambdaReturnType
    inline operator fun <TI : Any, reified TO : Any> invoke(getProperty: DM.() -> IsDefinitionWrapper<TI, TO, *, DO>): TO? {
        val index = getProperty(this.dataModel).index
        val value = this.original(index)
        val valueDef = this.dataModel[index]
            ?: throw DefNotFoundException("Value definition of index $index is missing")
        return process(valueDef, value, true) { it is TO? }
    }

    /** Get property from values with wrapper in [getProperty] and convert it to native usage */
    fun <T : Any> original(getProperty: DM.() -> IsDefinitionWrapper<T, *, *, DO>): T? {
        val index = getProperty(this.dataModel).index
        @Suppress("UNCHECKED_CAST")
        return this.values[index] as T?
    }

    /** Retrieve the raw stored value for [getProperty] without casting */
    fun originalAny(getProperty: DM.() -> IsDefinitionWrapper<*, *, *, DO>): Any? {
        val index = getProperty(this.dataModel).index
        return this.values[index]
    }

    /** Get ValueItem at [index] from internal list */
    fun getByInternalListIndex(index: Int) = (this.values as IsValueItemsImpl).list[index]

    /** Get the original value by [index] */
    override fun original(index: UInt) = this.values[index]

    override fun toString(): String {
        val name = (dataModel as? IsStorableDataModel<*>)?.Meta?.name ?: "ObjectValues"
        return "$name $values"
    }

    /** Test if values matches given [filter] */
    fun matches(filter: IsFilter?): Boolean = matches(filter) { _, value -> value }

    /** Match local predicates with a transform applied to property comparison values. */
    fun matches(
        filter: IsFilter?,
        normalizer: (AnyPropertyReference, Any?) -> Any?,
    ): Boolean = matchesFilterWithPresence(
        filter,
        valueMatcher = { reference, match -> reference.matchesFilterValue(this, match) },
        presenceMatcher = { reference -> reference.matchesFilterValue(this) { it != null } },
        normalizer = normalizer,
        searchMatcher = { name, value ->
            (dataModel as? IsRootDataModel)?.matchesNamedSearchIndex(name, value) { propertyReference, valueMatcher ->
                propertyReference.matchesFilterValue(this, valueMatcher)
            } ?: false
        },
        searchPrefixMatcher = { name, value ->
            (dataModel as? IsRootDataModel)?.matchesNamedSearchIndexPrefix(name, value) { propertyReference, valueMatcher ->
                propertyReference.matchesFilterValue(this, valueMatcher)
            } ?: false
        },
        searchRegexMatcher = { name, regex ->
            (dataModel as? IsRootDataModel)?.matchesNamedSearchIndexRegex(name, regex) { propertyReference, valueMatcher ->
                propertyReference.matchesFilterValue(this, valueMatcher)
            } ?: false
        }
    )

    @Suppress("UNCHECKED_CAST")
    override operator fun <T : Any, D : IsPropertyDefinition<T>, C : Any> get(
        propertyReference: IsPropertyReference<T, D, C>
    ): T? = propertyReference.resolvePath(this) as T?

    /** Add to internal values with [index] and [value] */
    internal fun add(index: UInt, value: Any) {
        (this.values as MutableValueItems)[index] = value
    }

    /** Remove from internal values by [index] */
    internal fun remove(index: UInt): Any? = (this.values as MutableValueItems).remove(index)?.value

    /**
     * Method to walk to any value and process it with the reference
     * Pass [parentReference] to process within context of parent
     */
    fun processAllValues(parentReference: IsPropertyReference<*, *, *>? = null, processor: (IsPropertyReference<out Any, IsPropertyDefinition<out Any>, IsValues<*>>, Any) -> Unit) {
        for ((index, value) in this.values) {
            this.dataModel[index]?.let { definition ->
                processDefinitionForProcessor(
                    definition.definition as IsPropertyDefinition<out Any>,
                    value,
                    definition.ref(parentReference),
                    processor
                )
            }
        }
    }

    private fun processDefinitionForProcessor(
        definition: IsPropertyDefinition<out Any>,
        value: Any,
        parentReference: IsPropertyReference<*, *, *>?,
        processor: (IsPropertyReference<out Any, IsPropertyDefinition<out Any>, IsValues<*>>, Any) -> Unit
    ) {
        @Suppress("UNCHECKED_CAST")
        when (definition) {
            is IsEmbeddedValuesDefinition<*, *> -> (value as AbstractValues<*, *>).processAllValues(parentReference, processor)
            is IsListDefinition<*, *> -> (value as List<Any>).forEachIndexed { listIndex, item ->
                val itemRef = definition.itemRef(
                    listIndex.toUInt(),
                    parentReference as CanContainListItemReference<*, *, *>
                ) as IsPropertyReference<out Any, IsPropertyDefinition<out Any>, IsValues<*>>
                processor(itemRef, item)
            }
            is IsSetDefinition<*, *> -> (value as Set<Any>).forEach { item ->
                val itemRef = (definition as IsSetDefinition<Any, *>).itemRef(
                    item,
                    parentReference as CanContainSetItemReference<*, *, *>
                )
                processor(itemRef as IsPropertyReference<out Any, IsPropertyDefinition<out Any>, IsValues<*>>, item)
            }
            is IsMapDefinition<out Any, out Any, *> -> (value as Map<Any, Any>).forEach { (key, item) ->
                val itemRef = (definition as IsMapDefinition<Any, out Any, *>).valueRef(
                    key,
                    parentReference as CanContainMapItemReference<*, *, *>
                ) as IsPropertyReference<out Any, IsPropertyDefinition<out Any>, IsValues<*>>
                processDefinitionForProcessor(definition.valueDefinition, item, itemRef, processor)
            }
            is IsMultiTypeDefinition<out TypeEnum<Any>, out Any, *> -> {
                val multiType = value as TypedValue<TypeEnum<Any>, Any>
                val typeReference = (definition as IsMultiTypeDefinition<TypeEnum<Any>, Any, *>).typedValueRef(
                    multiType.type,
                    parentReference as CanHaveComplexChildReference<*, *, *, *>
                )
                processDefinitionForProcessor(
                    definition.definition(multiType.type) as IsPropertyDefinition<out Any>,
                    multiType.value,
                    typeReference,
                    processor
                )
            }
            else -> processor(
                parentReference as IsPropertyReference<out Any, IsPropertyDefinition<out Any>, IsValues<*>>,
                value
            )
        }
    }
}

/**
 * Transforms the serialized [value] to current value.
 * Returns default value if unset
 */
@Suppress("UNCHECKED_CAST")
inline fun <reified T : Any, TO : Any> IsDefinitionWrapper<T, TO, *, *>.convertToCurrentValue(value: Any?): TO? {
    val serialized = if (value == null) {
        val source = definition
        if (source is HasDefaultValueDefinition<*>) source.copyDefaultValue() ?: return null else null
    } else value
    if (serialized is ObjectValues<*, *>) return serialized.toDataObject() as TO?
    val convert = fromSerializable ?: return serialized as? TO?
    return try {
        convert(serialized as T?)
    } catch (error: ClassCastException) {
        throw PropertyConversionException(
            propertyName = name,
            direction = PropertyConversionDirection.FROM_SERIALIZABLE,
            inputType = serialized?.let { it::class.simpleName }.orEmpty().ifEmpty { "unknown" },
            cause = error,
        )
    }
}

/** Output values to a json string with possible [context] provided */
@Suppress("UNCHECKED_CAST", "unused")
fun <V: AbstractValues<DO, DM>, DO: Any, DM: IsTypedObjectDataModel<DO, *, *, CX>, CX: IsPropertyContext> V.toJson(
    context: CX? = null,
    pretty: Boolean = false
): String = (this.dataModel.Serializer as IsDataModelSerializer<V, DM, CX>).writeJson(this, context = context, pretty = pretty)

/** Get property from values with wrapper in [getProperty] and convert it to native usage */
inline operator fun <DO : Any, DM : IsTypedDataModel<DO>, TI : Any, reified TO : Any> AbstractValues<DO, DM>?.div(getProperty: DM.() -> IsDefinitionWrapper<TI, TO, *, DO>): TO? {
    return this?.invoke(getProperty)
}
