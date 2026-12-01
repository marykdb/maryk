package maryk.core.aggregations

import maryk.core.exceptions.RequestException
import maryk.core.models.SingleValueDataModel
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.types.TypedValue
import maryk.core.query.RequestContext
import maryk.core.values.ObjectValues

/**
 * For defining aggregations to run on Scan or Get.
 * They are each defined as a pair with a String and the aggregation definition. This way the output can be referred to.
 */
data class Aggregations internal constructor(
    val namedAggregations: Map<String, IsAggregationRequest<*, *, *>>
) {
    constructor(
        vararg aggregationPair: Pair<String, IsAggregationRequest<*, *, *>>
    ) : this(aggregationPair.toMap())

    companion object : SingleValueDataModel<Map<String, TypedValue<AggregationRequestType, IsAggregationRequest<*, *, *>>>, Map<String, IsAggregationRequest<*, *, *>>, Aggregations, Companion, RequestContext>(
        singlePropertyDefinitionGetter = { Companion.namedAggregations }
    ) {
        val namedAggregations by map(
            index = 1u,
            getter = Aggregations::namedAggregations,
            keyDefinition = StringDefinition(),
            valueDefinition = MultiTypeDefinition(
                typeEnum = AggregationRequestType
            ),
            toSerializable = { value, _ ->
                value?.mapValues { (_, value) ->
                    TypedValue(value.aggregationType, value)
                }
            },
            fromSerializable = { values ->
                values?.mapValues { (_, value) ->
                    value.value
                }
            }
        )

        override fun invoke(values: ObjectValues<Aggregations, Companion>) = Aggregations(
            namedAggregations = values(1u)
        )
    }
}

/** Separate branches may reuse an aggregation, but a branch cannot contain itself. */
internal inline fun <T> Aggregations.visitBranch(ancestors: MutableList<Aggregations>, visit: () -> T): T {
    if (ancestors.any { it === this }) throw RequestException("Aggregations cannot contain themselves")
    ancestors.add(this)
    return try {
        visit()
    } finally {
        ancestors.removeAt(ancestors.lastIndex)
    }
}
