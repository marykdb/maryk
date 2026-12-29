package maryk

import kotlin.reflect.KProperty1
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.definitions.wrapper.MapDefinitionWrapper
import maryk.core.properties.definitions.wrapper.MultiTypeDefinitionWrapper
import maryk.core.properties.definitions.wrapper.SetDefinitionWrapper
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.UInt16
import maryk.core.query.ContainsDefinitionsContext

/** Bind a selection to the very definition used for conversion, including its key and child types. */
internal inline fun <M : Any, V : Any, S : Any, reified W : Any> DataModel<M>.boundProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, S>
): W {
    val wrapper = requireNotNull(this[property.name]) { "Missing field ${Meta.name}.${property.name}" }
    require(wrapper is W && wrapper.definition === storage.definition) {
        "Unexpected storage binding for ${Meta.name}.${property.name}"
    }
    return wrapper
}

fun <M : Any, V : Any, K : Any, T : Any> DataModel<M>.mapProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, Map<K, T>>
): MapDefinitionWrapper<K, T, Map<K, T>, IsPropertyContext, Any> = boundProperty(property, storage)

/** Select an automatically derived list of bound records without repeating the child schema. */
fun <M : Any, C : Any> DataModel<M>.embeddedListProperty(
    property: KProperty1<M, List<C>?>
): ListDefinitionWrapper<Values<C>, Values<C>, IsPropertyContext, Any> {
    val field = field(property.name)
    require(field is EmbeddedListField<*, *>) {
        "Expected an embedded list at ${Meta.name}.${property.name}"
    }
    // Only EmbeddedListField registers a list of the bound property's child record.
    @Suppress("UNCHECKED_CAST")
    return this[field.index] as ListDefinitionWrapper<Values<C>, Values<C>, IsPropertyContext, Any>
}

fun <M : Any, V : Any, T : Any> DataModel<M>.listProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, List<T>>
): ListDefinitionWrapper<T, T, IsPropertyContext, Any> = boundProperty(property, storage)

/** A native Set<String> needs no additional binding. */
fun <M : Any> DataModel<M>.setProperty(
    property: KProperty1<M, Set<String>?>
): SetDefinitionWrapper<String, IsPropertyContext, Any> {
    val wrapper = this[property.name]
    require(wrapper is SetDefinitionWrapper<*, *, *> && wrapper.valueDefinition is StringDefinition) {
        "Expected a set of strings at ${Meta.name}.${property.name}"
    }
    @Suppress("UNCHECKED_CAST")
    return wrapper as SetDefinitionWrapper<String, IsPropertyContext, Any>
}

/** Reuse the exact element definition for bound sets, including a list stored as a set. */
fun <M : Any, V : Any, T : Any> DataModel<M>.setProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, Set<T>>
): SetDefinitionWrapper<T, IsPropertyContext, Any> = boundProperty(property, storage)

fun <M : Any, V : Any, T : Any, E : MultiTypeEnum<out T>> DataModel<M>.multiTypeProperty(
    property: KProperty1<M, V?>, storage: StorageType<V, TypedValue<E, T>>
): MultiTypeDefinitionWrapper<E, T, TypedValue<E, T>, ContainsDefinitionsContext, Any> =
    boundProperty(property, storage)

/** Select an incrementing map with the stable UInt16 keys used by [incrementingMap]. */
fun <M : Any, C : Any> DataModel<M>.incrementingMapProperty(
    property: KProperty1<M, Map<UShort, C>?>, child: Mapping<C>
) = incrementingMapProperty(property, child.model)
