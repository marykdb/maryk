package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IncrementingMapDefinition
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.index.Multiple
import maryk.core.properties.definitions.index.isStorageOrderReversed
import maryk.core.properties.definitions.index.Split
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
    return when (order) {
        null -> TableScan(ASC)
        is Order -> singleOrderToScanType(order)
        is Orders -> {
            // Skip out all simple cases or crash on not allowed values
            when (order.orders.size) {
                0 -> return TableScan()
                1 -> return this.singleOrderToScanType(order.orders[0])
            }

            val orders = order.orders
            val keyOrder = orders.last().takeIf { it.propertyReference == null }?.direction
            val propertyCount = if (keyOrder == null) orders.size else orders.size - 1
            if (orders.take(propertyCount).any { it.propertyReference == null }) {
                if (orders.all { it.propertyReference == null && it.direction == keyOrder }) return TableScan(keyOrder!!)
                throw RequestException("A primary-key tie-break must be the last order")
            }

            matchOrder(Meta.keyDefinition, orders, propertyCount, keyOrder, equalPairs, primary = true)?.let {
                return TableScan(it)
            }
            for (index in Meta.indexes.orEmpty()) {
                matchOrder(index, orders, propertyCount, keyOrder, equalPairs, primary = false)?.let {
                    return IndexScan(index, it)
                }
            }
            throw RequestException("No index match found on model ${Meta.name} for order $order")
        }
        else -> throw TypeException("Order type of $order is not supported")
    }
}

/** Convert Single [order] to ScanType */
private fun IsRootDataModel.singleOrderToScanType(
    order: Order
): ScanType {
    return if (order.propertyReference == null) {
        TableScan(order.direction)
    } else {
        singleIndexableToScan(this.Meta.keyDefinition, order) { direction ->
            TableScan(direction)
        }?.let {
            return it
        }

        this.Meta.indexes?.let { indexes ->
            for (indexable in indexes) {
                singleIndexableToScan(indexable, order) { direction ->
                    IndexScan(indexable, direction)
                }?.let {
                    return it
                }
            }
        }

        throw RequestException("$order cannot be used as Order because there is no fitting index")
    }
}

/** Convert a single [indexable] to a scan using [createScan] matching [order] */
private fun singleIndexableToScan(
    indexable: IsIndexable,
    order: Order,
    createScan: (Direction) -> ScanType
) = when (indexable) {
    is Multiple ->
        when (val subIndexable = indexable.references[0]) {
            is Split,
            is AnyOf -> null
            is IsIndexablePropertyReference<*> -> createSingleScan(subIndexable, order, createScan)
            else -> null
        }
    is Split,
    is AnyOf,
    is GeoHash -> null
    is IsIndexablePropertyReference<*> -> createSingleScan(indexable, order, createScan)
    else -> throw TypeException("Indexable type of $indexable is not supported")
}

/** Match a requested property order to the physical direction of its index component. */
private fun createSingleScan(
    subIndexable: IsIndexablePropertyReference<*>,
    order: Order,
    createScan: (Direction) -> ScanType
): ScanType? {
    val propertyReference = order.propertyReference ?: return null
    if (!subIndexable.isForPropertyReference(propertyReference)) return null
    return createScan(subIndexable.scanDirection(order.direction))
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
): Direction? {
    val components = if (indexable is Multiple) indexable.references else listOf(indexable)
    var direction = keyOrder
    var matched = 0
    for (component in components) {
        // Once the requested prefix matches, a primary scan already supplies native key order.
        // A secondary index still compares every remaining component before the primary key.
        if (matched == propertyCount && (keyOrder == null || primary)) break
        if (component !is IsIndexablePropertyReference<*> || component is Split) return null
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
