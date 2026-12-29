package maryk.core.aggregations.metric

import maryk.core.aggregations.AggregationRequestType.StatsType
import maryk.core.aggregations.IsAggregationRequest
import maryk.core.models.SimpleQueryModel
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsPropertyReference
import maryk.core.query.addReference
import maryk.core.values.SimpleObjectValues
import maryk.core.values.construct

/**
 * Creates a stats overview for [reference] which is a combination of Value Count,
 * SumType, MinType, Max and Average values
 */
data class Stats<T: Comparable<T>>(
    override val reference: IsPropertyReference<out T, IsPropertyDefinition<T>, *>
) : IsAggregationRequest<T, IsPropertyReference<out T, IsPropertyDefinition<T>, *>, StatsResponse<T>> {
    override val aggregationType = StatsType

    override fun createAggregator() =
        StatsAggregator(this)

    companion object : SimpleQueryModel<Stats<*>>() {
        val of by addReference(Stats<*>::reference)

        override fun invoke(values: SimpleObjectValues<Stats<*>>): Stats<Comparable<Any>> =
            values.construct(Stats<Comparable<Any>>::reference, ::Stats)
    }
}
