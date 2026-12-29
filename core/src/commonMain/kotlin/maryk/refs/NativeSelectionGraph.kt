@file:OptIn(GeneratedRefApi::class)

package maryk.refs

import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.graph.*
import maryk.core.properties.types.TypedValue
import maryk.core.query.dsl.requestedFields
import maryk.core.query.dsl.SelectedField
import maryk.core.values.Values as Row

private val nativeAdapter = RootPropRefGraph.Adapter<Selection<*>>()

/** Convert only the local readers. The native request reuses the already assembled graph. */
@Suppress("UNCHECKED_CAST")
fun <D : IsRootDataModel> RootPropRefGraph<D>.asSelection(
    owner: D = requireNotNull(model) { "A decoded graph needs a model" }
): Selection<Row<D>> {
    require(model == null || model === owner) { "Foreign selection" }
    fun build() = Selection(owner.readers(requestedFields(owner)).toTypedArray()).also { selection ->
        selection.bindingFor(owner) { _, _ -> this }
    }
    return if (model == null) build() else prepared(nativeAdapter, ::build) as Selection<Row<D>>
}

fun <D : IsRootDataModel> RootPropRefGraph<D>.from(row: Row<D>): Values<Row<D>> =
    asSelection(row.dataModel).from(row)

private typealias AnyRow = Row<IsValuesDataModel>

/** A native branch carries the concrete child definition, including the selected union case. */
@Suppress("UNCHECKED_CAST")
internal fun <D : IsValuesDataModel> D.readers(parts: List<SelectedField>): List<NativeRef<D, *>> = buildList {
    for (part in parts) {
        if (part is SelectedField.Path) {
            val native = part.field
            require(native is NativeRef<*, *> && native.owner === this@readers) { "Foreign selection field" }
            add(native as NativeRef<D, *>)
            continue
        }
        part as SelectedField.Node
        val node = part.node
        val field = requireNotNull(this@readers[node.index])
        val parent = ref(field as IsDefinitionWrapper<Any, *, *, *>)
        if (node is IsDefinitionWrapper<*, *, *, *>) {
            add(parent)
            continue
        }
        val nested = part.children ?: (node as IsPropRefGraph<*>).properties.map { SelectedField.Node(it) }
        when (node) {
            is GraphMapValues -> {
                val map = parent as NativeRef<D, Map<Any, AnyRow>?>
                val value = (field.definition as IsMapDefinition<*, *, *>).valueDefinition
                val child = (value as IsEmbeddedValuesDefinition<*, *>).dataModel
                for (reader in child.readers(nested)) add(map.each { reader })
            }
            else -> {
                val branch = when (node) {
                    is PropRefGraph<*, *> -> parent
                    is GraphMapItem<*, *> -> (parent as NativeRef<D, Map<Any, Any>?>).atKey(node.key)
                    is TypePropRefGraph<*, *, *> -> (parent as NativeRef<D, TypedValue<TypeEnum<Any>, Any>?>).case(node.type)
                    else -> error("Unsupported selection node")
                }
                if (nested.isEmpty()) add(branch) else {
                    val child = (branch.definition as IsEmbeddedValuesDefinition<*, *>).dataModel
                    val embedded = branch as NativeRef<D, AnyRow?>
                    for (reader in child.readers(nested)) add(embedded.child { reader })
                }
            }
        }
    }
}
