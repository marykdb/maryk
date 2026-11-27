package maryk.core.query.changes

import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.DateTimeDefinition
import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.normalizeStoredOperand
import maryk.core.properties.definitions.resolveCollectionMember
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.core.values.MutableValueItems
import maryk.core.values.Values

/** Represent collection identities and precision-limited values as they are read from storage. */
fun <DM : IsValuesDataModel> Values<DM>.withStoredValues(): Values<DM> {
    var normalized: MutableValueItems? = null
    for ((index, item) in values) {
        val definition = dataModel[index] ?: continue
        val stored = definition.withStoredValues(item)
        if (stored !== item) {
            val items = normalized ?: MutableValueItems(values.toMutableList()).also { normalized = it }
            items[index] = stored
        }
    }
    return normalized?.let { Values(dataModel, it, context) } ?: this
}

internal fun IsPropertyDefinition<*>.withStoredValues(value: Any): Any {
    val definition = if (this is IsDefinitionWrapper<*, *, *, *>) this.definition else this
    return when {
        value is Map<*, *> && definition is IsMapDefinition<*, *, *> -> buildMap {
            for ((key, item) in value) {
                if (key != null && item != null) {
                    put(definition.keyDefinition.resolveCollectionMember(key, emptySet()),
                        definition.valueDefinition.withStoredValues(item))
                }
            }
        }
        value is Set<*> && definition is IsSetDefinition<*, *> -> buildSet {
            for (member in value) {
                if (member != null) add(definition.valueDefinition.resolveCollectionMember(member, emptySet()))
            }
        }
        value is List<*> && definition is IsListDefinition<*, *> ->
            value.map { item -> item?.let(definition.valueDefinition::withStoredValues) }
        value is Values<*> -> value.withStoredValues()
        value is TypedValue<*, *> && definition is IsMultiTypeDefinition<*, *, *> -> {
            val case = definition.definition(value.type.index) ?: return value
            value.type(case.withStoredValues(value.value))
        }
        definition is GeoPointDefinition || definition is DecimalDefinition ||
            definition is TimeDefinition || definition is DateTimeDefinition -> {
            @Suppress("UNCHECKED_CAST")
            val codec = definition as IsStorageBytesEncodable<Any>
            normalizeStoredOperand(value) {
                val bytes = codec.toStorageBytes(value)
                var offset = 0
                codec.readStorageBytes(bytes.size) { bytes[offset++] }
            }
        }
        else -> value
    }
}
