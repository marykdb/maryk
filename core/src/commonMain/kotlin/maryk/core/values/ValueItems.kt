
package maryk.core.values

import maryk.core.models.IsDataModel
import maryk.core.models.IsTypedDataModel
import maryk.core.properties.definitions.copyDefaultValue
import maryk.core.properties.definitions.HasDefaultValueDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.FlatProjectionNodes
import maryk.core.properties.graph.IsPropRefGraph
import maryk.core.properties.graph.IsPropRefGraphNode
import maryk.core.properties.graph.selectionReference
import maryk.core.properties.graph.projectSelectionValue
import maryk.core.properties.types.MutableTypedValue
import maryk.core.properties.types.TypedValue
import kotlin.jvm.JvmInline
import kotlin.jvm.JvmName
import kotlin.jvm.JvmStatic
import kotlin.jvm.JvmSynthetic

interface IsValueItems : Iterable<ValueItem> {
    val size: Int
    operator fun get(index: UInt): Any?
    fun getValueItem(index: UInt): ValueItem?
    fun contains(index: UInt): Boolean
    fun copyAdding(toAdd: Iterable<ValueItem>): IsValueItems
    fun copySelecting(select: IsPropRefGraph<*>): IsValueItems
    fun toString(dataModel: IsDataModel): String
}

interface IsValueItemsImpl : IsValueItems {
    val list: List<ValueItem>

    override val size get() = list.size
    override fun contains(index: UInt) = list.searchItemByIndex(index) >= 0
    override operator fun get(index: UInt) = list.itemAtIndex(index)?.value
    override fun getValueItem(index: UInt) = list.itemAtIndex(index)
    override fun iterator() = this.list.iterator()

    override fun copyAdding(toAdd: Iterable<ValueItem>): MutableValueItems {
        if (list.isEmpty() && toAdd is MutableValueItems && toAdd.list.canCopyWithoutMerging()) {
            return MutableValueItems(ArrayList(toAdd.list))
        }
        return MutableValueItems(ArrayList(list)).also { items ->
            for (addition in toAdd) {
                items += addition
            }
        }
    }

    override fun copySelecting(select: IsPropRefGraph<*>): MutableValueItems {
        val nodes = select.properties
        val source = list
        val projected = ArrayList<ValueItem>(minOf(source.size, nodes.size))
        if (source.isEmpty()) return MutableValueItems(projected)

        fun project(item: ValueItem, node: IsPropRefGraphNode<*>) =
            if (node is IsDefinitionWrapper<*, *, *, *>) item
            else ValueItem(item.index, projectSelectionValue(item.value, node.selectionReference(), select))

        // DSL and decoded graphs are sorted. Custom graphs can present nodes in any order.
        // Look up scattered leaves directly instead of scanning the intervening fields.
        val first = nodes.firstOrNull()?.index ?: return MutableValueItems(projected)
        if (source.size >= 32 && nodes.size in 2..8 && nodes is FlatProjectionNodes<*> &&
            nodes.last().index - first >= 24u
        ) {
            var previous = first
            for (i in nodes.indices) {
                val index = nodes[i].index
                if (i == 0 || index != previous) source.itemAtIndex(index)?.let { projected.add(it) }
                previous = index
            }
            return MutableValueItems(projected)
        }
        var valuePosition = if (source.size >= 32 && first > source[15].index) {
            val position = source.searchItemByIndex(first)
            if (position < 0) position.inv() else position
        } else 0
        var previousIndex = 0u
        // Custom graphs may supply a sequential list.
        val sequential = if (nodes is RandomAccess) null else nodes.iterator()
        for (nodeIndex in nodes.indices) {
            val node = sequential?.next() ?: nodes[nodeIndex]
            val index = node.index
            if (index < previousIndex) {
                projected.clear()
                // A stable sort preserves the first branch for each index without
                // boxing every source index in a hash lookup.
                if ((this is MutableValueItems || this is MutableValueItemsView) &&
                    source is RandomAccess && source.size >= 32 && nodes.size >= 16
                ) {
                    val ordered = nodes.sortedWith { a, b -> a.index.compareTo(b.index) }
                    for (i in ordered.indices) {
                        val candidate = ordered[i]
                        if (i > 0 && candidate.index == ordered[i - 1].index) continue
                        source.itemAtIndex(candidate.index)?.let { projected.add(project(it, candidate)) }
                    }
                    return MutableValueItems(projected)
                }
                return MutableValueItems(source.mapNotNullTo(projected) { item ->
                    nodes.firstOrNull { it.index == item.index }?.let { project(item, it) }
                })
            }
            previousIndex = index

            while (valuePosition < source.size && source[valuePosition].index < index) {
                valuePosition++
            }
            val item = source.getOrNull(valuePosition)
            if (item?.index == index) {
                // The projection matcher considers every branch for this field.
                projected.add(project(item, node))
                valuePosition++
            }
        }
        return MutableValueItems(projected)
    }

    override fun toString(dataModel: IsDataModel) = list.joinToString(
        separator = ", ",
        prefix = "{",
        postfix = "}"
    ) { "${dataModel[it.index]?.name ?: it.index}=${it.value}" }
}

private fun List<ValueItem>.canCopyWithoutMerging(): Boolean {
    for (index in indices) {
        val item = this[index]
        if (index > 0 && this[index - 1].index >= item.index) return false
        if (item.value is Unit || (item.value as? TypedValue<*, *>)?.value is Unit) return false
    }
    return true
}

// Read dense rows in one access. Keep the insertion-point search for mutations.
private fun List<ValueItem>.itemAtIndex(index: UInt): ValueItem? {
    val slot = index.toInt() - 1
    val item = getOrNull(slot)
    if (item != null && item.index == index) return item
    return findSparseItem(index)
}

private fun List<ValueItem>.findSparseItem(index: UInt): ValueItem? {
    var high = lastIndex
    if (high < 0) return null
    val tail = this[high]
    if (index >= tail.index) return if (index == tail.index) tail else null
    high--
    var low = 0
    while (low <= high) {
        val mid = (low + high) ushr 1
        val item = this[mid]
        when {
            item.index < index -> low = mid + 1
            item.index > index -> high = mid - 1
            else -> return item
        }
    }
    return null
}

internal fun List<ValueItem>.searchItemByIndex(index: UInt): Int {
    // Most complete rows use consecutive field numbers starting at one.
    // Always check the stored number, as projections and custom schemas have gaps.
    val slot = index.toInt() - 1
    if (slot >= 0 && slot < size && this[slot].index == index) return slot
    if (isEmpty() || last().index < index) return size.inv()
    return binarySearch { it.index compareTo index }
}

val EmptyValueItems: IsValueItems get() = MutableValueItems()
@Suppress("FunctionName")
fun ValueItems(vararg item: ValueItem): IsValueItems = MutableValueItems(*item)

// The JVM compatibility entry points receive the same sorted backing list.
private class MutableValueItemsView(override val list: MutableList<ValueItem>) : IsValueItemsImpl

@JvmInline
value class MutableValueItems(
    override val list: MutableList<ValueItem>
) : IsValueItemsImpl {
    init {
        if ((1 until list.size).any { list[it - 1].index >= list[it].index }) {
            require(list.distinctBy { it.index }.size == list.size) { "Duplicate value item index" }
            list.sortBy { it.index }
        }
    }

    override val size get() = list.size

    constructor() : this(mutableListOf())

    constructor(vararg item: ValueItem) : this(mutableListOf(*item))

    /**
     * Adds ValueItem to ValueItems.
     * If ValueItem contains Values object then it is merging it with existing data.
     */
    operator fun plusAssign(valueItem: ValueItem) {
        val index = list.searchItemByIndex(valueItem.index)
        val value = valueItem.value
        when {
            value is Unit || (value as? TypedValue<*, *>)?.value is Unit -> if (index >= 0) list.removeAt(index)
            index < 0 -> list.add(-index - 1, valueItem)
            value is Values<*> -> list[index] = ValueItem(valueItem.index, (list[index].value as Values<*>).copy(value.values))
            else -> list[index] = valueItem
        }
    }

    operator fun set(index: UInt, value: Any) {
        val searchIndex = list.searchItemByIndex(index)
        val valueItem = ValueItem(index, value)
        if (searchIndex < 0) list.add(-searchIndex - 1, valueItem) else list[searchIndex] = valueItem
    }

    fun remove(index: UInt) = this.list.searchItemByIndex(index).let {
        when {
            it < 0 -> null
            else -> list.removeAt(it)
        }
    }

    /**
     * Changes valueItem at [referenceIndex] with [valueChanger]
     * If [referenceIndex] is not yet contained in this valueItems then fetch it from [sourceValueItems]
     */
    fun copyFromOriginalAndChange(
        sourceValueItems: IsValueItems?,
        referenceIndex: UInt,
        valueChanger: (Any?, Any?) -> Any?
    ) {
        val index = list.searchItemByIndex(referenceIndex)
        val originalValue = sourceValueItems?.getValueItem(referenceIndex)?.value
        when {
            index < 0 -> {
                val newValue = mutableValueCreator(originalValue, preserveValues = true)
                when (val changedValue = valueChanger(originalValue, newValue)) {
                    Unit -> list.add(-index - 1, ValueItem(referenceIndex, Unit))
                    null -> newValue?.let { list.add(-index - 1, ValueItem(referenceIndex, it)) }
                    else -> list.add(-index - 1, ValueItem(referenceIndex, mutableValueCreator(changedValue, preserveValues = true) ?: changedValue))
                }
            }
            else -> {
                // A staged deletion masks the original slot and is absent to later edits.
                val currentValue = list[index].value.takeUnless { it is Unit }
                when (val changedValue = valueChanger(originalValue, currentValue)) {
                    Unit -> list[index] = ValueItem(referenceIndex, Unit)
                    null -> Unit
                    else -> list[index] = ValueItem(referenceIndex, mutableValueCreator(changedValue, preserveValues = true) ?: changedValue)
                }
            }
        }
    }

    fun fillWithPairs(dataModel: IsTypedDataModel<*>, pairs: Array<out ValueItem?>, setDefaults: Boolean) {
        for (item in pairs) if (item != null) this += item
        if (setDefaults) {
            setWithDefaults(dataModel)
        }
    }

    fun fillWithPairs(dataModel: IsTypedDataModel<*>, pairs: IsValueItems, setDefaults: Boolean) {
        pairs.forEach { this += it }
        if (setDefaults) {
            setWithDefaults(dataModel)
        }
    }

    private fun setWithDefaults(dataModel: IsTypedDataModel<*>) {
        for (field in dataModel.allWithDefaults) {
            if (this[field.index] == null) this[field.index] = (field.definition as HasDefaultValueDefinition<*>).copyDefaultValue()!!
        }
    }

    companion object {
        // Kotlin/JVM 2.4.21 can link concrete calls from a separate module to these names.
        // Delegate to the same implementations as the existing interface methods.
        @JvmStatic
        @JvmSynthetic
        @JvmName("copyAdding-FehYPOA")
        internal fun copyAddingFromJvm(list: MutableList<ValueItem>, toAdd: Iterable<ValueItem>): MutableList<ValueItem> =
            MutableValueItemsView(list).copyAdding(toAdd).list

        @JvmStatic
        @JvmSynthetic
        @JvmName("copySelecting-FehYPOA")
        internal fun copySelectingFromJvm(list: MutableList<ValueItem>, select: IsPropRefGraph<*>): MutableList<ValueItem> =
            MutableValueItemsView(list).copySelecting(select).list
    }

    override fun toString() = list.joinToString(separator = ", ", prefix = "{", postfix = "}")
}

internal fun mutableValueCreator(valueToChange: Any?, preserveValues: Boolean = false): Any? = when (valueToChange) {
    null -> null
    is List<*> -> valueToChange.mapTo(ArrayList(valueToChange.size)) {
        mutableValueCreator(it, preserveValues = true) ?: it
    }
    is Set<*> -> valueToChange.mapTo(LinkedHashSet(valueToChange.size)) {
        mutableValueCreator(it, preserveValues = true) ?: it
    }
    is Map<*, *> -> valueToChange.entries.associateTo(LinkedHashMap(valueToChange.size)) { (key, value) ->
        key to (mutableValueCreator(value, preserveValues = true) ?: value)
    }
    is Values<*> -> if (preserveValues) {
        Values(valueToChange.dataModel, MutableValueItems(valueToChange.values.mapTo(ArrayList()) { (index, value) ->
            ValueItem(index, mutableValueCreator(value, preserveValues = true) ?: value)
        }), valueToChange.context)
    } else {
        Values(valueToChange.dataModel, MutableValueItems(), valueToChange.context)
    }
    is TypedValue<*, *> -> MutableTypedValue(valueToChange.type, mutableValueCreator(valueToChange.value, preserveValues = true) as Any)
    else -> valueToChange
}

internal fun IsValueItems.mutableCopy() =
    MutableValueItems(if (this is MutableValueItems) ArrayList(list) else toMutableList())

/** Staged roots replace their previous contents, even when the value is an embedded model. */
internal fun MutableValueItems.applyReplacements(staged: MutableValueItems) {
    for (i in staged.list.indices) {
        val item = staged.list[i]
        val value = item.value
        val slot = list.searchItemByIndex(item.index)
        if (value is Unit || (value as? TypedValue<*, *>)?.value is Unit) {
            if (slot >= 0) list.removeAt(slot)
        } else {
            val immutable = value.toImmutableValue()
            val replacement = if (immutable === value) item else ValueItem(item.index, immutable)
            if (slot < 0) list.add(-slot - 1, replacement) else list[slot] = replacement
        }
    }
}

/** Mutable typed wrappers belong to a change's working copy, not its returned values. */
internal fun IsValueItems.toImmutableValueItems(): IsValueItems {
    var result: MutableValueItems? = null
    for ((index, value) in this) {
        if (value is Unit || (value as? TypedValue<*, *>)?.value is Unit) {
            if (result == null) result = mutableCopy()
            result.remove(index)
            continue
        }
        val immutable = value.toImmutableValue()
        if (immutable !== value) {
            if (result == null) result = mutableCopy()
            result[index] = immutable
        }
    }
    return result ?: this
}

private fun Any.toImmutableValue(): Any = when (this) {
    is TypedValue<*, *> -> {
        val immutable = value.toImmutableValue()
        if (this is MutableTypedValue<*, *> || immutable !== value) TypedValue(type, immutable) else this
    }
    is Values<*> -> {
        val immutable = values.toImmutableValueItems()
        if (immutable === values) this else Values(dataModel, immutable, context)
    }
    is List<*> -> {
        val immutable = map { it?.toImmutableValue() }
        if (indices.all { this[it] === immutable[it] }) this else immutable
    }
    is Set<*> -> {
        var changed = false
        val immutable = mapTo(LinkedHashSet(size)) {
            val value = it?.toImmutableValue()
            if (value !== it) changed = true
            value
        }
        if (changed) immutable else this
    }
    is Map<*, *> -> {
        var changed = false
        val immutable = mapValues { (_, value) ->
            value?.toImmutableValue().also { if (it !== value) changed = true }
        }
        if (changed) immutable else this
    }
    else -> this
}
