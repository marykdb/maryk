package maryk.core.properties.graph

import maryk.core.exceptions.TypeException
import maryk.core.models.IsDataModel
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.ValueWithFixedBytesPropertyReference
import maryk.core.properties.references.ValueWithFlexBytesPropertyReference
import maryk.core.values.ObjectValues

/** Defines a graph element */
interface IsPropRefGraph<in DM : IsDataModel> {
    val properties: List<IsPropRefGraphNode<DM>>

    /** Select a node by [index] or return null if not exists */
    fun selectNodeOrNull(index: UInt): IsPropRefGraphNode<DM>? {
        val propertyIndex = this.properties.binarySearch { property -> property.index compareTo index }
        if (propertyIndex < 0) {
            // Not in select so skip!
            return null
        }
        return this.properties[propertyIndex]
    }

    fun renderPropsAsString() = buildString {
        properties.forEach {
            if (isNotBlank()) append(", ")
            when (it) {
                is IsDefinitionWrapper<*, *, *, *> -> append(it.name)
                is PropRefGraph<*, *> -> append(it)
                is GraphMapItem<*, *>, is GraphMapValues -> append(it)
                is TypePropRefGraph<*, *, *> -> append(it)
                else -> throw TypeException("Unknown Graphable type")
            }
        }
    }

    /** Check if select can match [index] */
    fun contains(index: UInt) =
        0 <= this.properties.binarySearch { property -> property.index compareTo index }

    /** Check if select can match [reference] */
    fun contains(reference: IsPropertyReference<*, *, *>): Boolean {
        // Built-in root scalars have a one-element path. Custom references can
        // override unwrap(), so retain the full matcher for every other shape.
        if (reference.isDirectRootScalar()) {
            val index = (reference as IsPropertyReferenceForValues<*, *, *, *>).index
            val nodes = properties
            if (nodes is FlatProjectionNodes<*>) {
                if (nodes.size >= 32) {
                    if (nodes[0].index == index) return true
                    return nodes.binarySearch { it.index.compareTo(index) } >= 0
                }
                for (i in nodes.indices) if (nodes[i].index == index) return true
                return false
            }
            return nodes.any { it.index == index }
        }
        return matchesSelection(properties, reference.unwrap())
    }
}

internal fun IsPropertyReference<*, *, *>.isDirectRootScalar(): Boolean =
    (this::class == ValueWithFixedBytesPropertyReference::class ||
            this::class == ValueWithFlexBytesPropertyReference::class) &&
        (this as IsPropertyReferenceWithParent<*, *, *, *>).parentReference == null

// Protobuf can omit a repeated field. Only a root or a map wildcard accepts that as an empty selection.
internal fun <D : Any, M : IsDataModel> ObjectValues<D, *>.sortedNodes(
    field: ListDefinitionWrapper<*, IsPropRefGraphNode<Nothing>, *, D>,
    allowOmitted: Boolean = false
): List<IsPropRefGraphNode<M>> {
    // Graph fields convert each element independently. An empty list needs no conversion.
    val raw = original(field.index)
    if (raw is List<*> && raw.isEmpty()) return emptyList()

    val definition = requireNotNull(dataModel[field.index])
    val nodes = if (allowOmitted) readField<List<IsPropRefGraphNode<M>>?>(definition, raw).orEmpty()
        else readField<List<IsPropRefGraphNode<M>>>(definition, raw)
    // The element converter already allocated a fresh list. Wire order is normally sorted.
    if (nodes !== raw && field.fromSerializable != null) {
        for (i in 1 until nodes.size) {
            if (nodes[i - 1].index > nodes[i].index) return nodes.sortedBy { it.index }
        }
        return nodes
    }
    return nodes.sortedBy { it.index }
}
