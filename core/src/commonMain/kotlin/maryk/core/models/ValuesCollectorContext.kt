package maryk.core.models

import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.values.MutableValueItems
import maryk.core.values.ValueItem

internal class ValuesCollectorFrame(
    val items: MutableValueItems,
    val setDefaults: Boolean,
    val model: IsDataModel?,
)

internal expect val valuesCollectorFrames: MutableList<ValuesCollectorFrame>

// Public context used by DSL-capable members in wrappers and models
object ValuesCollectorContext {
    private val stack get() = valuesCollectorFrames
    fun push(setDefaults: Boolean): MutableValueItems = push(null, setDefaults)

    private fun push(model: IsDataModel?, setDefaults: Boolean): MutableValueItems = MutableValueItems().also {
        stack.add(ValuesCollectorFrame(it, setDefaults, model))
    }

    internal inline fun collect(model: IsDataModel, setDefaults: Boolean, block: (MutableValueItems) -> Unit): MutableValueItems {
        val items = push(model, setDefaults)
        try {
            block(items)
            return items
        } finally {
            pop()
        }
    }

    /** Both object and value models apply defaults after closing the active collection frame. */
    internal inline fun <DM : IsTypedDataModel<*>> build(
        model: DM, setDefaults: Boolean, block: DM.() -> Unit
    ): MutableValueItems {
        val items = collect(model, setDefaults) { model.block() }
        items.fillWithPairs(model, emptyArray(), setDefaults)
        return items
    }

    fun currentItems(): MutableValueItems? = stack.lastOrNull()?.items
    fun currentSetDefaults(): Boolean = stack.lastOrNull()?.setDefaults ?: true
    fun pop(): MutableValueItems = stack.removeAt(stack.lastIndex).items

    internal fun add(field: IsDefinitionWrapper<*, *, *, *>, item: ValueItem?) {
        if (item == null) return
        val frame = stack.lastOrNull() ?: return
        val model = frame.model
        require(model == null || model[field.index] === field) {
            "Field ${field.name} does not belong to the model being built"
        }
        frame.items += item
    }

    fun add(item: ValueItem?) { item?.let { currentItems()?.plusAssign(it) } }
}
