package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IncrementingMapDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.isStorageOrderReversed
import maryk.core.properties.definitions.index.hasSplitComponent
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import maryk.core.query.orders.IsOrder
import maryk.core.query.orders.Order
import maryk.core.query.orders.Orders
import maryk.core.query.pairs.ReferenceValuePair
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan

/** Converts an [order] to a ScanIndexType */
fun IsRootDataModel.orderToScanType(
    order: IsOrder?,
    equalPairs: List<ReferenceValuePair<*>>
): ScanType {
    val orders = when (order) {
        null -> return TableScan(ASC)
        is Order -> listOf(order)
        is Orders -> order.orders
        else -> throw TypeException("Order type of $order is not supported")
    }
    if (orders.isEmpty()) return TableScan()
    val keyOrder = orders.last().takeIf { it.propertyReference == null }?.direction
    val propertyCount = if (keyOrder == null) orders.size else orders.size - 1
    if (propertyCount == 0) return TableScan(checkNotNull(keyOrder))
    if ((0 until propertyCount).any { orders[it].propertyReference == null }) {
        if (orders.all { it.propertyReference == null && it.direction == keyOrder }) return TableScan(checkNotNull(keyOrder))
        throw RequestException("A primary-key tie-break must be the last order")
    }

    fun findScan(fixed: List<ReferenceValuePair<*>>): ScanType? {
        matchOrder(Meta.keyDefinition, orders, propertyCount, keyOrder, fixed, primary = true)?.let {
            return TableScan(it)
        }
        for (index in Meta.indexes.orEmpty()) {
            matchOrder(index, orders, propertyCount, keyOrder, fixed, primary = false, tokenPairs = equalPairs)?.let {
                return IndexScan(index, it)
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
