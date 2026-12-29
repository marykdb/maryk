package maryk.core.query.filters

import maryk.core.models.ReferenceValuePairsDataModel
import maryk.core.query.pairs.ReferenceValueRegexPair
import maryk.core.values.ObjectValues
import maryk.core.values.construct

/** Referenced values in [referenceValuePairs] should match with regular expressions */
data class RegEx internal constructor(
    override val referenceValuePairs: List<ReferenceValueRegexPair>
) : IsReferenceAnyPairsFilter<ReferenceValueRegexPair> {
    override val filterType = FilterType.RegEx

    constructor(vararg referenceValuePair: ReferenceValueRegexPair) : this(referenceValuePair.toList())

    companion object : ReferenceValuePairsDataModel<RegEx, Companion, ReferenceValueRegexPair, String, Regex>(
        pairGetter = RegEx::referenceValuePairs,
        pairModel = ReferenceValueRegexPair,
    ) {
        override fun invoke(values: ObjectValues<RegEx, Companion>) =
            values.construct(referenceValuePairs, ::RegEx)
    }
}
