package maryk.core.query.responses

import maryk.core.aggregations.AggregationsResponse
import maryk.core.models.IsRootDataModel
import maryk.core.models.QueryModel
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.embedObject
import maryk.core.properties.definitions.wrapper.ConstructorArgument
import maryk.core.properties.definitions.wrapper.MultiTypeDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ObjectListDefinitionWrapper
import maryk.core.properties.definitions.wrapper.nullable
import maryk.core.properties.types.TypedValue
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ScanCursor
import maryk.core.values.ObjectValues

/** Response with [values] to an objects (Get/Scan) request to [dataModel].
 *
 * [nextCursor] is set when a Scan page can be continued with the same query.
 */
data class ValuesResponse<DM : IsRootDataModel>(
    override val dataModel: DM,
    val values: List<ValuesWithMetaData<DM>>,
    val aggregations: AggregationsResponse? = null,
    val dataFetchType: DataFetchType? = null,
    val nextCursor: ScanCursor? = null,
) : IsDataResponse<DM> {
    companion object : QueryModel<ValuesResponse<*>, Companion>() {
        val dataModel by addDataModel({ it.dataModel })
        val values = ObjectListDefinitionWrapper(
            2u, "values",
            properties = ValuesWithMetaData.Companion,
            definition = ListDefinition(
                valueDefinition = EmbeddedObjectDefinition(
                    dataModel = { ValuesWithMetaData }
                )
            ),
            getter = ValuesResponse<*>::values
        ).also(::addSingle)

        val aggregations by embedObject(
            index = 3u,
            getter = ValuesResponse<*>::aggregations,
            dataModel = { AggregationsResponse },
            alternativeNames = setOf("aggs")
        )
        val nextCursor by embedObject(
            index = 4u,
            getter = ValuesResponse<*>::nextCursor,
            dataModel = { ScanCursor.Model },
        )
        internal val dataFetchType = MultiTypeDefinitionWrapper(
            5u,
            "dataFetchType",
            MultiTypeDefinition(required = false, typeEnum = DataFetchTypeType),
            getter = ValuesResponse<*>::dataFetchType,
            toSerializable = { value, _ -> value?.let { TypedValue(it.type, it) } },
            fromSerializable = { it?.value },
        ).also(::addSingle)

        // Protobuf omits an empty repeated field.
        private val rows = ConstructorArgument(values) {
            invoke<List<ValuesWithMetaData<IsRootDataModel>>?>(Companion.values.index).orEmpty()
        }

        override fun invoke(values: ObjectValues<ValuesResponse<*>, Companion>) =
            values.construct(
                dataModel, rows, aggregations.nullable(), dataFetchType.nullable(), nextCursor.nullable(),
                ::ValuesResponse,
            )
    }
}
