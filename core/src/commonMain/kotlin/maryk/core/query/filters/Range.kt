package maryk.core.query.filters

import maryk.core.models.ReferenceValuePairsDataModel
import maryk.core.query.ValueRange
import maryk.core.query.pairs.ReferenceValueRangePair
import maryk.core.values.ObjectValues
import maryk.core.values.construct

/**
 * Compares [referenceValuePairs] if referred values are within given ranges.
 */
data class Range internal constructor(
    override val referenceValuePairs: List<ReferenceValueRangePair<*>>
) : IsReferenceAnyPairsFilter<ReferenceValueRangePair<*>> {
    override val filterType = FilterType.Range

    constructor(vararg range: ReferenceValueRangePair<*>) : this(range.toList())

    companion object : ReferenceValuePairsDataModel<Range, Companion, ReferenceValueRangePair<*>, ValueRange<*>, ValueRange<*>>(
        pairGetter = Range::referenceValuePairs,
        pairModel = ReferenceValueRangePair,
    ) {
        override fun invoke(values: ObjectValues<Range, Companion>) =
            values.construct(referenceValuePairs, ::Range)
    }
}
