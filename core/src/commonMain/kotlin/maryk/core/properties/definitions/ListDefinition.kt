package maryk.core.properties.definitions

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.models.ContextualDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.contextual.ContextTransformerDefinition
import maryk.core.properties.definitions.contextual.ContextualCollectionDefinition
import maryk.core.properties.definitions.wrapper.DefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectDefinitionWrapperDelegateLoader
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.definitions.wrapper.nullable
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.values.ObjectValues

/** Definition for List property */
data class ListDefinition<T : Any, CX : IsPropertyContext> internal constructor(
    override val required: Boolean = true,
    override val final: Boolean = false,
    override val minSize: UInt? = null,
    override val maxSize: UInt? = null,
    override val valueDefinition: IsValueDefinition<T, CX>,
    override val default: List<T>? = null
) : IsListDefinition<T, CX>,
    IsUsableInMapValue<List<T>, CX>,
    IsUsableInMultiType<List<T>, CX>,
    IsTransportablePropertyDefinitionType<List<T>> {
    override val propertyDefinitionType = PropertyDefinitionType.List

    init {
        require(valueDefinition.required) { "Definition for value should have required=true on List" }
    }

    constructor(
        required: Boolean = true,
        final: Boolean = false,
        minSize: UInt? = null,
        maxSize: UInt? = null,
        valueDefinition: IsUsableInCollection<T, CX>,
        default: List<T>? = null
    ) : this(required, final, minSize, maxSize, valueDefinition as IsValueDefinition<T, CX>, default)

    object Model : ContextualDataModel<ListDefinition<*, *>, Model, ContainsDefinitionsContext, ListDefinitionContext>(
        contextTransformer = { ListDefinitionContext(it) },
    ) {
        val required by boolean(1u, ListDefinition<*, *>::required, default = true)
        val final by boolean(2u, ListDefinition<*, *>::final, default = false)
        val minSize by number(3u, ListDefinition<*, *>::minSize, type = UInt32)
        val maxSize by number(4u, ListDefinition<*, *>::maxSize, type = UInt32)
        val valueDefinition by contextual(
            index = 5u,
            getter = ListDefinition<*, *>::valueDefinition,
            definition = ContextTransformerDefinition(
                contextTransformer = { it?.definitionsContext },
                definition = InternalMultiTypeDefinition(
                    typeEnum = PropertyDefinitionType,
                    definitionMap = mapOfPropertyDefEmbeddedObjectDefinitions
                )
            ),
            toSerializable = { value, _ ->
                val defType = value as? IsTransportablePropertyDefinitionType<*> ?: throw RequestException("$value is not transportable")
                TypedValue(defType.propertyDefinitionType, defType)
            },
            fromSerializable = {
                it?.value as IsValueDefinition<*, *>?
            },
            capturer = { context: ListDefinitionContext?, value ->
                context?.apply {
                    @Suppress("UNCHECKED_CAST")
                    valueDefinition = value.value as IsValueDefinition<Any, IsPropertyContext>
                } ?: throw ContextNotFoundException()
            }
        )
        val default by contextual(
            index = 6u,
            getter = ListDefinition<*, *>::default,
            definition = ContextualCollectionDefinition(
                required = false,
                contextualResolver = { context: ListDefinitionContext? ->
                    @Suppress("UNCHECKED_CAST")
                    context?.listDefinition?.let {
                        it as IsSerializablePropertyDefinition<Collection<Any>, ListDefinitionContext>
                    } ?: throw ContextNotFoundException()
                }
            )
        )
        override fun invoke(values: ObjectValues<ListDefinition<*, *>, Model>) =
            values.construct(required, final, minSize.nullable(), maxSize.nullable(), valueDefinition) {
                required, final, min, max, element ->
                ListDefinition(required, final, min, max, element, values(default.index))
            }
    }
}

class ListDefinitionContext(
    val definitionsContext: ContainsDefinitionsContext?,
    var valueDefinition: IsValueDefinition<Any, IsPropertyContext>? = null
) : IsPropertyContext {
    val listDefinition by lazy {
        ListDefinition(valueDefinition = this.valueDefinition ?: throw ContextNotFoundException())
    }
}

/**
 * Declare a list of embedded records without a delegated property. This uses the same native
 * definition as [IsValuesDataModel.list] while keeping the element model lazy and required.
 */
fun <DM : IsValuesDataModel> embeddedListDefinition(
    dataModel: () -> DM,
    required: Boolean = true,
    maxSize: UInt? = null,
    minSize: UInt? = null,
    final: Boolean = false
) = ListDefinition(
    required = required,
    final = final,
    minSize = minSize,
    maxSize = maxSize,
    valueDefinition = EmbeddedValuesDefinition(dataModel = dataModel)
)

fun <T: Any, CX: IsPropertyContext> IsValuesDataModel.list(
    index: UInt,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    valueDefinition: IsValueDefinition<T, CX>,
    default: List<T>? = null,
    alternativeNames: Set<String>? = null
) = DefinitionWrapperDelegateLoader(this) { propName ->
    ListDefinitionWrapper<T, T, CX, Any>(
        index,
        name ?: propName,
        ListDefinition(required, final, minSize, maxSize, valueDefinition, default),
        alternativeNames
    )
}

fun <T: Any, TO: Any, DO: Any, CX: IsPropertyContext> IsObjectDataModel<DO>.list(
    index: UInt,
    getter: (DO) -> List<TO>?,
    name: String? = null,
    required: Boolean = true,
    final: Boolean = false,
    minSize: UInt? = null,
    maxSize: UInt? = null,
    valueDefinition: IsValueDefinition<T, CX>,
    default: List<T>? = null,
    alternativeNames: Set<String>? = null,
    toSerializable: ((TO) -> T)? = null,
    fromSerializable: ((T) -> TO)? = null,
    shouldSerialize: ((Any) -> Boolean)? = null,
    capturer: ((CX, List<T>) -> Unit)? = null
) = ObjectDefinitionWrapperDelegateLoader(this) { propName ->
    ListDefinitionWrapper(
        index,
        name ?: propName,
        ListDefinition(required, final, minSize, maxSize, valueDefinition, default),
        alternativeNames,
        getter = getter,
        capturer = capturer,
        toSerializable = toSerializable?.let { toSerializable ->
            val toSerializableList: (List<TO>?, CX?) -> List<T>? = { value: List<TO>?, _: CX? ->
                value?.map { toSerializable(it) }
            }
            toSerializableList
        },
        fromSerializable = fromSerializable?.let { fromSerializable ->
            val fromSerializableList: (List<T>?) -> List<TO>? = { value: List<T>? ->
                value?.map { fromSerializable(it) }
            }
            fromSerializableList
        },
        shouldSerialize = shouldSerialize
    )
}
