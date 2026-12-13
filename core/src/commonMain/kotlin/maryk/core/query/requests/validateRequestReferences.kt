package maryk.core.query.requests

import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.bucket.DateHistogram
import maryk.core.aggregations.bucket.EnumValues
import maryk.core.aggregations.bucket.Types
import maryk.core.aggregations.visitBranch
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.IsDefinitionWithDataModel
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsReferenceDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.GraphMapItem
import maryk.core.properties.graph.GraphMapValues
import maryk.core.properties.graph.IsPropRefGraph
import maryk.core.properties.graph.PropRefGraph
import maryk.core.properties.graph.TypePropRefGraph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsFuzzyReference
import maryk.core.properties.references.IsPropertyReferenceForValues
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.ListAnyValuePropertyReference
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.MultiTypeChange
import maryk.core.query.changes.SetChange
import maryk.core.query.orders.Order
import maryk.core.query.orders.Orders

/** Filters, orders, aggregations and changes can carry property references from any Kotlin model. */
internal fun IsStoreRequest<*, *>.validateRequestReferences() {
    when (this) {
        is ChangeRequest<*> -> objects.forEach { dataModel.validateChangeReferences(it.changes) }
        is IsFetchRequest<*, *> -> {
            // The filter visitor already walks the ancestors of each reference.
            where?.singleReference {
                dataModel.validateReferencePart(it)
                false
            }
            when (val order = (this as? IsScanRequest<*, *>)?.order) {
                is Order -> order.propertyReference?.let(dataModel::requireOwnReference)
                is Orders -> order.orders.forEach { it.propertyReference?.let(dataModel::requireOwnReference) }
            }
            select?.validateProjection(dataModel, this is GetRequest<*> || this is ScanRequest<*>)
            aggregations?.validateReferences(dataModel)
        }
    }
}

internal fun IsRootDataModel.validateChangeReferences(changes: List<IsChange>) {
    for (change in changes) {
        when (change) {
            is Change -> change.referenceValuePairs.forEach { requireOwnReference(it.reference) }
            is Check -> change.referenceValuePairs.forEach { requireOwnReference(it.reference) }
            is ListChange -> change.listValueChanges.forEach { requireOwnReference(it.reference) }
            is SetChange -> change.setValueChanges.forEach { requireOwnReference(it.reference) }
            is MultiTypeChange -> change.referenceTypePairs.forEach { requireOwnReference(it.reference) }
            is IncMapChange -> change.valueChanges.forEach { requireOwnReference(it.reference) }
            is IncMapAddition -> change.additions.forEach { requireOwnReference(it.reference) }
        }
    }
}

private fun IsRootDataModel.requireOwnReference(reference: AnyPropertyReference) {
    var part: AnyPropertyReference? = reference
    while (part != null) {
        validateReferencePart(part)
        part = (part as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
    }
}

private fun IsRootDataModel.validateReferencePart(part: AnyPropertyReference) {
    if (part is ListAnyValuePropertyReference<*>) {
        part.unwrap().forEach { validateReferencePart(it) }
        return
    }
    if (part !is IsPropertyReferenceForValues<*, *, *, *>) return
    val parent = part.parentReference
    val parentField = parent?.propertyDefinition
    // Wildcards return a list, but a following named field belongs to one matched member.
    val container = when {
        parent is IsFuzzyReference && parentField is IsListDefinition<*, *> -> parentField.valueDefinition
        parentField is IsDefinitionWrapper<*, *, *, *> -> parentField.definition
        else -> parentField
    }
    val owner = when (container) {
        null -> this
        is IsDefinitionWithDataModel<*> -> container.dataModel
        is IsReferenceDefinition<*, *> -> container.dataModel
        else -> throw RequestException("Property ${part.completeName} has no parent model")
    }
    if (owner[part.index] !== part.propertyDefinition) {
        throw RequestException("Property ${part.completeName} does not belong to its model in ${Meta.name}")
    }
}

private fun Aggregations.validateReferences(model: IsRootDataModel, ancestors: MutableList<Aggregations> = mutableListOf()): Unit =
    visitBranch(ancestors) {
        for (aggregation in namedAggregations.values) {
            model.requireOwnReference(aggregation.reference)
            val children = when (aggregation) {
                is DateHistogram<*> -> aggregation.aggregations
                is EnumValues<*> -> aggregation.aggregations
                is Types<*> -> aggregation.aggregations
                else -> null
            }
            children?.validateReferences(model, ancestors)
        }
    }

private fun IsPropRefGraph<*>.validateProjection(model: IsValuesDataModel, allowMapValues: Boolean) {
    for (node in properties) {
        val field = when (node) {
            is IsDefinitionWrapper<*, *, *, *> -> node
            is PropRefGraph<*, *> -> node.parent
            is TypePropRefGraph<*, *, *> -> node.parent
            is GraphMapItem<*, *> -> node.mapReference.propertyDefinition
            is GraphMapValues -> {
                if (!allowMapValues) throw RequestException("eachValueGraph is only supported for finite Get and Scan")
                node.mapReference.propertyDefinition
            }
            else -> continue
        }
        if (model[node.index] !== field) {
            throw RequestException("Selected property ${field.name} does not belong to model ${model.Meta.name}")
        }
        if (node is IsPropRefGraph<*> && node.properties.isNotEmpty()) {
            val nested = when (node) {
                is PropRefGraph<*, *> -> node.parent.definition
                is TypePropRefGraph<*, *, *> -> node.parent.definition.definition(node.type.index)
                is GraphMapValues -> node.mapReference.propertyDefinition.definition.valueDefinition
                is GraphMapItem<*, *> -> node.mapReference.propertyDefinition.definition.valueDefinition
                else -> null
            } as? IsEmbeddedValuesDefinition<*, *> ?: throw RequestException("Selected property ${field.name} has no embedded model")
            node.validateProjection(nested.dataModel, allowMapValues)
        }
    }
}
