@file:OptIn(maryk.refs.GeneratedRefApi::class)

package maryk.core.query

import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsListDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.wrapper.*
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.CanContainListItemReference
import maryk.core.properties.references.CanContainMapItemReference
import maryk.core.properties.references.CanContainSetItemReference
import maryk.core.properties.references.CanHaveComplexChildReference
import maryk.core.values.Values as Row
import maryk.refs.*

/** Only complete objects need conversion. A partial selection never invokes a record constructor. */
open class GraphRef<R : Any, V> @GeneratedRefApi constructor(
    steps: List<Step>, internal val restore: (Any) -> Any, read: (R) -> V
) : Ref<R, V>(steps, read = read)

@GeneratedRefApi
fun Ref<*, *>.restorer(): (Any) -> Any = (this as? GraphRef<*, *>)?.restore ?: { it }

private typealias MapField = IsMapDefinitionWrapper<Any, Row<IsValuesDataModel>, *, *, *>
private typealias MultiField = MultiTypeDefinitionWrapper<TypeEnum<Any>, Any, *, *, *>
internal fun IsValuesDataModel.fieldAt(step: Step) = selectionFieldAt(step)

internal fun <D : IsValuesDataModel> D.nodes(paths: List<List<Step>>) = selectionNodes(paths)

/** Resolve every edge against the original owner, including a key or type in the middle of a path. */
@Suppress("UNCHECKED_CAST")
internal fun IsValuesDataModel.nativeRef(steps: List<Step>): AnyPropertyReference {
    var owner = this
    var parent: AnyPropertyReference? = null
    for ((i, step) in steps.withIndex()) {
        if (step.index == 0u) {
            val current = requireNotNull(parent)
            val definition = current.propertyDefinition
            parent = when (val branch = step.branch) {
                is Branch.Key -> if (definition is IsSetDefinition<*, *>) {
                    (definition as IsSetDefinition<Any, *>).itemRef(branch.key, current as CanContainSetItemReference<*, *, *>)
                } else {
                    (definition as IsMapDefinition<Any, *, *>).valueRef(branch.key, current as CanContainMapItemReference<*, *, *>)
                }
                is Branch.Item -> (definition as IsListDefinition<*, *>)
                    .itemRef(branch.position, current as CanContainListItemReference<*, *, *>)
                is Branch.Case -> (definition as IsMultiTypeDefinition<TypeEnum<Any>, Any, *>)
                    .typedValueRef(branch.type, current as CanHaveComplexChildReference<*, *, *, *>)
                else -> error("Expected one nested value")
            }
            if (i != steps.lastIndex && steps[i + 1].index != 0u) {
                owner = (parent.propertyDefinition as IsEmbeddedValuesDefinition<*, *>).dataModel
            }
            continue
        }
        val field = owner.fieldAt(step)
        parent = when (val branch = step.branch) {
            null -> field.ref(parent)
            is Branch.Key -> if (field is SetDefinitionWrapper<*, *, *>) {
                (field as SetDefinitionWrapper<Any, *, *>).item(branch.key).ref(parent)
            } else (field as MapField).at(branch.key).ref(parent)
            Branch.Each -> error("A selection across all values is not a scalar")
            is Branch.Case -> (field as MultiField).atType(branch.type).ref(parent)
            is Branch.Item -> (field as IsListDefinitionWrapper<*, *, *, *, *>).getItemRef(branch.position, parent)
        }
        if (i != steps.lastIndex && steps[i + 1].index != 0u) {
            val child = when (val branch = step.branch) {
                null -> field.definition
                is Branch.Key -> (field as MapField).definition.valueDefinition
                is Branch.Case -> (field as MultiField).definition(branch.type)
                is Branch.Item -> (field as IsListDefinitionWrapper<*, *, *, *, *>).definition.valueDefinition
                Branch.Each -> error("Expected one value")
            }
            owner = (child as IsEmbeddedValuesDefinition<*, *>).dataModel
        }
    }
    return requireNotNull(parent)
}
