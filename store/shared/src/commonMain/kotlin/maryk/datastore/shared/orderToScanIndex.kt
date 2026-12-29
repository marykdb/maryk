package maryk.datastore.shared

import maryk.core.models.IsRootDataModel
import maryk.core.query.orders.IsOrder
import maryk.core.query.orders.resolveScanOrder
import maryk.core.query.pairs.ReferenceValuePair

/** Use the same order resolution as schema tests without allocating an intermediate plan. */
fun IsRootDataModel.orderToScanType(
    order: IsOrder?,
    equalPairs: List<ReferenceValuePair<*>>
): ScanType = resolveScanOrder(order, equalPairs, { ScanType.TableScan(it) }, { index, direction ->
    ScanType.IndexScan(index, direction)
})
