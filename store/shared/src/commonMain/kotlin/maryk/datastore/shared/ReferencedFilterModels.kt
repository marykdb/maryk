package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.ListAnyValuePropertyReference
import maryk.core.properties.references.ObjectReferencePropertyReference
import maryk.core.query.filters.singleReferenceInFilter
import maryk.core.query.requests.IsFetchRequest

/** Models whose records are read when a filter follows one or more reference properties. */
fun IsFetchRequest<*, *>.referencedFilterModels(): Set<IsRootDataModel> {
    val filter = where ?: return emptySet()
    return buildSet {
        dataModel.singleReferenceInFilter(filter) { reference ->
            // Decoded list wildcards wrap the physical path, including its reference parents.
            val leaf = if (reference is ListAnyValuePropertyReference<*>) reference.unwrap().last() else reference
            var parent = (leaf as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
            while (parent != null) {
                if (parent is ObjectReferencePropertyReference<*, *, *, *>) add(parent.propertyDefinition.dataModel)
                parent = (parent as? IsPropertyReferenceWithParent<*, *, *, *>)?.parentReference
            }
            // Visit every filter branch instead of stopping when a dependency is found.
            false
        }
    }
}
