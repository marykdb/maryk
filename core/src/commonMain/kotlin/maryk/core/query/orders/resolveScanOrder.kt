package maryk.core.query.orders

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IncrementingMapDefinition
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.definitions.index.splitStringForIndex
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.isStorageOrderReversed
import maryk.core.properties.definitions.index.hasSplitComponent
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.pairs.ReferenceValuePair
import maryk.core.query.requests.IsScanRequest

/** Check an actual scan, including any index prefix fixed by its filter. */
fun IsScanRequest<*, *>.checkOrder() {
    val ranges = dataModel.createScanRange(where, startKey?.bytes, includeStart)
    dataModel.checkOrder(order, ranges.equalPairs)
}

/** Fail with the same diagnostic as a store when no key or index can serve this order.
 * Supply the equality constraints guaranteed by the query, excluding disjunctions.
 */
fun IsRootDataModel.checkOrder(order: IsOrder?, equalPairs: List<ReferenceValuePair<*>> = emptyList()) =
    resolveScanOrder(order, equalPairs, { Unit }, { _, _ -> Unit })

/** Resolve a physical order without depending on a particular store's scan representation. */
fun <R : Any> IsRootDataModel.resolveScanOrder(
    order: IsOrder?,
    equalPairs: List<ReferenceValuePair<*>>,
    tableScan: (Direction) -> R,
    indexScan: (IsIndexable, Direction) -> R
): R {
    val orders = when (order) {
        null -> return tableScan(ASC)
        is Order -> listOf(order)
        is Orders -> order.orders
        else -> throw TypeException("Order type of $order is not supported")
    }
    if (orders.isEmpty()) return tableScan(ASC)
    val keyOrder = orders.last().takeIf { it.propertyReference == null }?.direction
    val propertyCount = if (keyOrder == null) orders.size else orders.size - 1
    if (propertyCount == 0) return tableScan(checkNotNull(keyOrder))
    if ((0 until propertyCount).any { orders[it].propertyReference == null }) {
        if (orders.all { it.propertyReference == null && it.direction == keyOrder }) return tableScan(checkNotNull(keyOrder))
        throw RequestException("A primary-key tie-break must be the last order")
    }

    fun findScan(fixed: List<ReferenceValuePair<*>>): R? {
        matchOrder(Meta.keyDefinition, orders, propertyCount, keyOrder, fixed, primary = true)?.let {
            return tableScan(it)
        }
        for (index in Meta.indexes.orEmpty()) {
            matchOrder(index, orders, propertyCount, keyOrder, fixed, primary = false, tokenPairs = equalPairs)?.let {
                return indexScan(index, it)
            }
        }
        return null
    }

    // Preserve existing single-property plans and their cursor ordering. Only
    // consider skipping equality-bound components if no direct index matched.
    if (orders.size == 1 && equalPairs.isNotEmpty()) findScan(emptyList())?.let { return it }
    return findScan(equalPairs) ?: throw RequestException("No index match found on model ${Meta.name} for order $order")
}

private fun IsIndexablePropertyReference<*>.scanDirection(propertyDirection: Direction): Direction {
    // Incrementing map wildcard scans expose the allocator's native order (newest keys first).
    if (this is MapAnyKeyReference<*, *, *> && mapDefinition is IncrementingMapDefinition<*, *, *>) return propertyDirection
    return if ((propertyDirection == ASC) != isStorageOrderReversed()) ASC else DESC
}

/** Resolve one physical scan direction for every requested property and the optional primary-key tie-break. */
private fun matchOrder(
    indexable: IsIndexable,
    orders: List<Order>,
    propertyCount: Int,
    keyOrder: Direction?,
    equalPairs: List<ReferenceValuePair<*>>,
    primary: Boolean,
    tokenPairs: List<ReferenceValuePair<*>> = emptyList(),
): Direction? {
    val components = if (indexable is Multiple) indexable.references else listOf(indexable)
    var direction = keyOrder
    var matched = 0
    for (component in components) {
        // A trailing split can omit rows unless the query itself requires a token.
        if (!primary && component.hasSplitComponent()) {
            if (matched != propertyCount || keyOrder != null ||
                component !is Split || !component.hasTokenEquality(tokenPairs)) return null
            continue
        }
        if (matched == propertyCount && primary) break
        if (matched == propertyCount && keyOrder == null) continue
        if (component !is IsIndexablePropertyReference<*>) return null
        val next = orders.getOrNull(matched)?.propertyReference
        if (next != null && component.isForPropertyReference(next)) {
            val required = component.scanDirection(orders[matched++].direction)
            if (direction != null && direction != required) return null
            direction = required
        } else {
            // Membership does not pin a fan-out component to a single value per record.
            if (component is MapAnyKeyReference<*, *, *> || component is SetAnyValueReference<*, *>) return null
            if (equalPairs.none { component.isForPropertyReference(it.reference) }) return null
        }
    }
    return direction.takeIf { matched == propertyCount }
}

/** Only an exact token predicate requires a posting. Whole strings can produce zero or many tokens. */
fun Split.hasTokenEquality(pairs: List<ReferenceValuePair<*>>): Boolean {
    val value = pairs.firstOrNull { isForPropertyReference(it.reference) }?.value as? String ?: return false
    return splitStringForIndex(value, on).singleOrNull() == value
}
