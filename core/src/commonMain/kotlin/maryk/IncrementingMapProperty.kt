package maryk

import kotlin.reflect.KProperty1
import maryk.core.records.FieldLayout
import maryk.core.records.RecordValues
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IncrementingMapDefinition
import maryk.core.properties.definitions.wrapper.IncMapDefinitionWrapper
import maryk.core.properties.types.numeric.UInt16

/** Select an incrementing map with the stable UInt16 keys used by the storage layout. */
fun <M : Any, C : Any> FieldLayout<M>.incrementingMapProperty(
    property: KProperty1<M, Map<UShort, C>?>, child: FieldLayout<C>
): IncMapDefinitionWrapper<UShort, RecordValues<C>, Map<UShort, RecordValues<C>>, IsPropertyContext, Any> {
    val wrapper = requireNotNull(this[property.name])
    val definition = wrapper.definition
    require(definition is IncrementingMapDefinition<*, *, *> &&
        definition.keyNumberDescriptor === UInt16 &&
        (definition.valueDefinition as? EmbeddedValuesDefinition<*>)?.dataModel === child
    ) { "Unexpected incrementing map for ${Meta.name}.${property.name}" }
    @Suppress("UNCHECKED_CAST")
    return wrapper as IncMapDefinitionWrapper<UShort, RecordValues<C>, Map<UShort, RecordValues<C>>, IsPropertyContext, Any>
}
