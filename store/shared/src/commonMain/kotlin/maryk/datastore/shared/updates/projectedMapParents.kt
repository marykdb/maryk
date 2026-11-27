package maryk.datastore.shared.updates

import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.types.TypedValue
import maryk.core.query.changes.Change
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IsChange
import maryk.core.values.Values

/** Hidden entries that can create a selected map despite being omitted by the projection. */
fun List<IsChange>.projectedMapParents(select: RootPropRefGraph<*>?): Sequence<AnyPropertyReference> {
    if (select == null) return emptySequence()
    return sequence {
        for (change in this@projectedMapParents) {
            when (change) {
                is Change -> for (pair in change.referenceValuePairs) {
                    val reference = pair.reference
                    if (reference !is MapValueReference<*, *, *> || select.contains(reference)) continue
                    val parent = reference.parentReference ?: continue
                    val value = pair.value
                    val canInitialize = value is Map<*, *> || value is List<*> || value is Set<*> ||
                        value is Values<*> || value is TypedValue<*, *>
                    if (canInitialize && select.contains(parent)) yield(parent)
                }
                is IncMapAddition -> for (addition in change.additions) {
                    if (!addition.addedKeys.isNullOrEmpty() && select.contains(addition.reference) &&
                        IncMapAddition(addition).filterWithSelect(select) == null
                    ) yield(addition.reference)
                }
            }
        }
    }
}
