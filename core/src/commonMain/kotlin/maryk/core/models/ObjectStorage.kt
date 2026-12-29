package maryk.core.models

import kotlin.reflect.KProperty1
import maryk.core.models.definitions.DataModelDefinition
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.mapOfPropertyDefWrappers
import maryk.core.properties.definitions.wrapper.AnyDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsSensitiveValueDefinitionWrapper
import maryk.core.values.Values

/** Model-bound row for an embedded object declaration. */
typealias StoredValues<D, M> = Values<ObjectStorage<D, M>>

/** A storage view keeps the DTO and source model in its type. It owns fresh datastore wrappers. */
class ObjectStorage<D : Any, M : IsObjectDataModel<D>> internal constructor(
    source: ObjectDataModel<D, M>, constructor: MappedConstructor<D>?, metadata: DataModelDefinition
) : DataModel<ObjectStorage<D, M>>({ metadata }), MappedModel<ObjectStorage<D, M>, D> {
    override val bindings = ModelBindings(this, constructor, null, source.objectLayout)

    init {
        if (source.objectLayout != null) bindings.prepare()
        else registerNative(source, requireNotNull(constructor))
    }

    private fun registerNative(source: ObjectDataModel<D, M>, constructor: MappedConstructor<D>) {
        require(source.Serializer::class == ObjectDataModelSerializer::class) {
            "Use an explicit storage mapping for a custom serializer on ${source.Meta.name}"
        }
        for (field in source) {
            val getter = field.getter
            require(getter is KProperty1<D, *> && field.toSerializable == null && field.fromSerializable == null &&
                field.shouldSerialize == null && field.capturer == null) {
                "Use an explicit storage mapping for custom field ${source.Meta.name}.${field.name}"
            }
            val definition = field.definition
            val sensitive = (field as? IsSensitiveValueDefinitionWrapper<*, *, *, *>)?.sensitive == true
            fun register(
                native: IsTransportablePropertyDefinitionType<*>,
                store: (Any?) -> Any? = { it },
                read: (Any?) -> Any? = { it }
            ) {
                val wrap = requireNotNull(mapOfPropertyDefWrappers[native.propertyDefinitionType]) {
                    "Unsupported storage field ${source.Meta.name}.${field.name}"
                }
                val wrapper = wrap(field.index, field.name, field.alternativeNames, sensitive, native)
                addSingle(wrapper)
                // The native wrapper was built from this exact definition and its paired conversions.
                @Suppress("UNCHECKED_CAST")
                bindings.register(wrapper as AnyDefinitionWrapper, getter, store, read)
            }
            when (definition) {
                is EmbeddedObjectDefinition<*, *, *, *> -> {
                    require(definition.default == null) { "Map embedded defaults explicitly for ${field.name}" }
                    // Delay the child lookup so recursive object declarations remain possible.
                    val child by lazy {
                        @Suppress("UNCHECKED_CAST")
                        val model = definition.dataModel as? ObjectDataModel<Any, IsObjectDataModel<Any>>
                        requireNotNull(model) { "Expected an object model for ${field.name}" }.storedModel
                    }
                    register(
                        EmbeddedValuesDefinition(definition.required, definition.final, { child }),
                        store = { value -> value?.let { child.encode(it) } },
                        read = { value ->
                            @Suppress("UNCHECKED_CAST")
                            value?.let { child.decode(it as Values<ObjectStorage<Any, IsObjectDataModel<Any>>>) }
                        }
                    )
                }
                is IsTransportablePropertyDefinitionType<*> -> register(definition)
                else -> throw IllegalArgumentException("Use an explicit storage mapping for ${field.name}")
            }
        }
        constructor.check(source.map { (it.getter as KProperty1<*, *>).name }.toSet())
    }
    override fun validate(
        values: Values<ObjectStorage<D, M>>,
        refGetter: () -> IsPropertyReference<Values<ObjectStorage<D, M>>, IsPropertyDefinition<Values<ObjectStorage<D, M>>>, *>?,
        failOnUnknownProperties: Boolean,
        failOnMissingRequiredValues: Boolean
    ) {
        super.validate(values, refGetter, failOnUnknownProperties, failOnMissingRequiredValues)
        bindings.prepare()?.validateExtras(values, refGetter)
    }
}

/** Read one bound field without constructing the parent DTO. */
operator fun <D : Any, M : IsObjectDataModel<D>, V> Values<ObjectStorage<D, M>>.get(
    getter: KProperty1<D, V>
): V {
    val bindings = dataModel.bindings
    val layout = bindings.layout ?: return bindings.readNative(this, getter)
    return layout.read(Values(requireNotNull(bindings.prepare()), values, context), getter)
}
