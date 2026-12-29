package maryk.core.query.requests

import maryk.core.aggregations.Aggregations
import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.QueryModel
import maryk.core.models.getters.boolean
import maryk.core.models.getters.number
import maryk.core.properties.definitions.contextual.ContextualReferenceDefinition
import maryk.core.properties.definitions.embedObject
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.wrapper.listArgument
import maryk.core.properties.definitions.wrapper.nullable
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.UInt64
import maryk.core.properties.types.validateKeys
import maryk.core.query.RequestContext
import maryk.core.query.filters.IsFilter
import maryk.core.query.requests.RequestType.Get
import maryk.core.query.responses.ValuesResponse
import maryk.core.values.ObjectValues

/**
 * Creates a Request to get [select] values of DataObjects by [keys] and [where] filter for the DataModel of type [DM].
 * Optional: the data can be requested as it was at [toVersion]
 * If [filterSoftDeleted] (default true) is set to false it will not where away all soft deleted results.
 */
fun <DM : IsRootDataModel> DM.get(
    vararg keys: Key<DM>,
    select: RootPropRefGraph<DM>? = null,
    where: IsFilter? = null,
    toVersion: ULong? = null,
    filterSoftDeleted: Boolean = true,
    aggregations: Aggregations? = null
) = GetRequest(
    dataModel = this,
    keys = if (keys.size == 1) SingleGetKey(keys[0]) else keys.toList(),
    select = select,
    where = where,
    toVersion = toVersion,
    filterSoftDeleted = filterSoftDeleted,
    aggregations = aggregations,
)

/** A key is immutable and the request owns this list. */
internal class SingleGetKey<DM : IsRootDataModel>(private val key: Key<DM>) : AbstractList<Key<DM>>(), RandomAccess {
    override val size get() = 1
    override fun get(index: Int): Key<DM> {
        if (index != 0) throw IndexOutOfBoundsException("Get key index: $index")
        return key
    }
}

/**
 * A Request to get [select] values of DataObjects by [keys] and [where] filter for specific DataModel of type [DM].
 * Optional: the data can be requested as it was at [toVersion]
 * If [filterSoftDeleted] (default true) is set to false it will not filter away all soft deleted results.
 */
data class GetRequest<DM : IsRootDataModel> internal constructor(
    override val dataModel: DM,
    override val keys: List<Key<DM>>,
    override val select: RootPropRefGraph<DM>? = null,
    override val where: IsFilter?,
    override val toVersion: ULong?,
    override val filterSoftDeleted: Boolean,
    override val aggregations: Aggregations? = null
) : IsGetRequest<DM, ValuesResponse<DM>>, IsTransportableRequest<ValuesResponse<DM>> {
    override val requestType = Get
    override val responseModel = ValuesResponse

    init {
        if (keys.size.toUInt() > MAX_REQUEST_BATCH_SIZE) {
            throw RequestException("Get key count ${keys.size} exceeds maximum $MAX_REQUEST_BATCH_SIZE")
        }
        dataModel.validateKeys(keys)
    }

    companion object : QueryModel<GetRequest<*>, Companion>() {
        val from by addDataModel { it.dataModel }
        val keys by list(
            index = 2u,
            getter = GetRequest<*>::keys,
            maxSize = MAX_REQUEST_BATCH_SIZE,
            valueDefinition = ContextualReferenceDefinition<RequestContext>(
                contextualResolver = {
                    it?.dataModel as? IsRootDataModel ?: throw ContextNotFoundException()
                }
            )
        )
        val select by embedObject(3u, GetRequest<*>::select, dataModel = { RootPropRefGraph })
        val where by addFilter(GetRequest<*>::where)
        val toVersion by number(5u, UInt64, GetRequest<*>::toVersion)
        val filterSoftDeleted by boolean(6u, GetRequest<*>::filterSoftDeleted, default = true)
        val aggregations by embedObject(7u, GetRequest<*>::aggregations, dataModel = { Aggregations }, alternativeNames = setOf("aggs"))

        private val selection = select.selectionArgument()
        private val requestedKeys = keys.listArgument()

        override fun invoke(values: ObjectValues<GetRequest<*>, Companion>) =
            values.construct(
                from, requestedKeys, selection, where.nullable(), toVersion, filterSoftDeleted,
                aggregations.nullable(), ::GetRequest,
            )
    }
}
