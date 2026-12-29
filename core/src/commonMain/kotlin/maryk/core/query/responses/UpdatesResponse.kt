package maryk.core.query.responses

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.SimpleQueryModel
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.MultiTypeDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.embedObject
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.wrapper.EmbeddedObjectDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.MultiTypeDefinitionWrapper
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.UpdateHistoryCursor
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.UpdateResponseType
import maryk.core.query.responses.updates.mapOfUpdateResponses
import maryk.core.query.responses.updates.toRow
import maryk.core.values.AbstractValues
import maryk.core.values.SimpleObjectValues
import maryk.core.values.ValueItem
import maryk.core.values.copyWithOwnedValues
import maryk.core.values.construct
import maryk.lib.exceptions.ParseException
import kotlin.time.Instant

/** Response with [updates] to [dataModel] */
class UpdatesResponse<DM : IsRootDataModel>(
    override val dataModel: DM,
    val updates: List<IsUpdateResponse<DM>>,
    val dataFetchType: DataFetchType? = null,
) : IsDataResponse<DM> {
    private var continuationCursor: UpdateHistoryCursor? = null
    val nextCursor: UpdateHistoryCursor? get() = continuationCursor
    private var viewSnapshot: InitialValuesUpdate<DM>? = null
    /** Complete projected rows for an ordered view, captured with the chronological updates. */
    val orderedView: InitialValuesUpdate<DM>? get() = viewSnapshot
    private val sharedView get() = shareOrderedView()

    constructor(
        dataModel: DM,
        updates: List<IsUpdateResponse<DM>>,
        dataFetchType: DataFetchType?,
        nextCursor: UpdateHistoryCursor?,
    ) : this(dataModel, updates, dataFetchType) {
        continuationCursor = nextCursor
    }

    constructor(
        dataModel: DM,
        updates: List<IsUpdateResponse<DM>>,
        dataFetchType: DataFetchType?,
        nextCursor: UpdateHistoryCursor? = null,
        orderedView: InitialValuesUpdate<DM>?,
    ) : this(dataModel, updates, dataFetchType, nextCursor) {
        viewSnapshot = orderedView
    }

    // Preserve the existing JVM data-class signatures while copying the new cursor too.
    fun copy(
        dataModel: DM = this.dataModel,
        updates: List<IsUpdateResponse<DM>> = this.updates,
        dataFetchType: DataFetchType? = this.dataFetchType,
    ) = UpdatesResponse(dataModel, updates, dataFetchType, nextCursor, orderedView)

    fun copy(
        nextCursor: UpdateHistoryCursor?,
        dataModel: DM = this.dataModel,
        updates: List<IsUpdateResponse<DM>> = this.updates,
        dataFetchType: DataFetchType? = this.dataFetchType,
    ) = UpdatesResponse(dataModel, updates, dataFetchType, nextCursor, orderedView)

    operator fun component1() = dataModel
    operator fun component2() = updates
    operator fun component3() = dataFetchType

    override fun equals(other: Any?) = other is UpdatesResponse<*> &&
        dataModel == other.dataModel && updates == other.updates &&
        dataFetchType == other.dataFetchType && nextCursor == other.nextCursor && orderedView == other.orderedView

    override fun hashCode(): Int {
        var result = dataModel.hashCode()
        result = 31 * result + updates.hashCode()
        result = 31 * result + (dataFetchType?.hashCode() ?: 0)
        result = 31 * result + (nextCursor?.hashCode() ?: 0)
        return 31 * result + (orderedView?.hashCode() ?: 0)
    }

    override fun toString() =
        "UpdatesResponse(dataModel=$dataModel, updates=$updates, dataFetchType=$dataFetchType, nextCursor=$nextCursor, orderedView=$orderedView)"

    private data class SharedView<DM : IsRootDataModel>(
        val remainder: InitialValuesUpdate<DM>,
        // Zero consumes an inline row. Other positions are one-based indices into updates.
        val positions: List<UInt>,
    ) {
        companion object : SimpleQueryModel<SharedView<*>>() {
            val remainder = EmbeddedObjectDefinitionWrapper(
                1u, "remainder",
                EmbeddedObjectDefinition(dataModel = { InitialValuesUpdate }),
                getter = SharedView<*>::remainder,
            ).also(::addSingle)
            val positions by list(2u, SharedView<*>::positions, valueDefinition = NumberDefinition(type = UInt32))

            override fun invoke(values: SimpleObjectValues<SharedView<*>>): SharedView<IsRootDataModel> =
                values.construct(SharedView<IsRootDataModel>::remainder, SharedView<IsRootDataModel>::positions, ::SharedView)
        }
    }

    private fun shareOrderedView(): SharedView<DM>? {
        val view = orderedView ?: return null
        if (view.values.isEmpty()) return null
        val additions = updates.withIndex()
            .mapNotNull { (index, update) -> (update as? AdditionUpdate<DM>)?.let { it.key to index } }
            .toMap()
        if (additions.isEmpty()) return null
        val remainder = ArrayList<ValuesWithMetaData<DM>>()
        val positions = view.values.map { row ->
            val index = additions[row.key]
            if (index != null && (updates[index] as AdditionUpdate<DM>).toRow().sameWireRow(row)) {
                index.toUInt() + 1u
            } else {
                remainder += row
                0u
            }
        }
        return if (remainder.size == positions.size) null else SharedView(view.copy(values = remainder), positions)
    }

    companion object : SimpleQueryModel<UpdatesResponse<*>>() {
        val dataModel by addDataModel({ it.dataModel })
        val updates by list(
            index = 2u,
            getter = UpdatesResponse<*>::updates,
            default = emptyList(),
            valueDefinition = InternalMultiTypeDefinition(
                typeEnum = UpdateResponseType,
                definitionMap = mapOfUpdateResponses
            ),
            toSerializable = { TypedValue(it.type, it) },
            fromSerializable = { it.value }
        )
        internal val dataFetchType = MultiTypeDefinitionWrapper(
            3u,
            "dataFetchType",
            MultiTypeDefinition(required = false, typeEnum = DataFetchTypeType),
            getter = UpdatesResponse<*>::dataFetchType,
            toSerializable = { value, _ -> value?.let { TypedValue(it.type, it) } },
            fromSerializable = { it?.value },
        ).also(::addSingle)

        val nextCursor by embedObject(4u, UpdatesResponse<*>::nextCursor, dataModel = { UpdateHistoryCursor.Model })
        val orderedView = EmbeddedObjectDefinitionWrapper(
            5u, "orderedView",
            EmbeddedObjectDefinition(required = false, dataModel = { InitialValuesUpdate }),
            getter = { response: UpdatesResponse<*> -> response.orderedView.takeIf { response.sharedView == null } },
        ).also(::addSingle)
        private val sharedOrderedView = EmbeddedObjectDefinitionWrapper(
            6u, "sharedOrderedView",
            EmbeddedObjectDefinition(required = false, dataModel = { SharedView }),
            getter = UpdatesResponse<*>::sharedView,
        ).also(::addSingle)

        override val Serializer = object :
            ObjectDataModelSerializer<UpdatesResponse<*>, IsObjectDataModel<UpdatesResponse<*>>, RequestContext, RequestContext>(this) {
            override fun getValueWithDefinition(
                definition: IsDefinitionWrapper<Any, Any, IsPropertyContext, UpdatesResponse<*>>,
                obj: UpdatesResponse<*>,
                context: RequestContext?,
            ): Any? {
                if (context?.allowSharedOrderedView == false) {
                    when (definition.index) {
                        orderedView.index -> return obj.orderedView
                        sharedOrderedView.index -> return null
                    }
                }
                return super.getValueWithDefinition(definition, obj, context)
            }
        }

        override fun invoke(values: SimpleObjectValues<UpdatesResponse<*>>): UpdatesResponse<*> {
            val events = values<List<IsUpdateResponse<IsRootDataModel>>>(updates.index)
            val expanded = values<InitialValuesUpdate<IsRootDataModel>?>(orderedView.index)
            val shared = values<SharedView<IsRootDataModel>?>(sharedOrderedView.index)
            if (expanded != null && shared != null) throw ParseException("Update response contains two ordered views")
            return UpdatesResponse(
                dataModel = values.required(dataModel),
                updates = events,
                dataFetchType = values(dataFetchType.index),
                nextCursor = values.optional(nextCursor),
                orderedView = expanded ?: shared?.let { expandOrderedView(events, it) },
            )
        }

        private fun expandOrderedView(
            events: List<IsUpdateResponse<IsRootDataModel>>,
            view: SharedView<IsRootDataModel>,
        ): InitialValuesUpdate<IsRootDataModel> {
            val remainder = view.remainder
            var next = 0
            val rows = view.positions.map { position ->
                if (position == 0u) {
                    remainder.values.getOrNull(next++)
                        ?: throw ParseException("Ordered view has a missing inline row")
                } else {
                    if (position > events.size.toUInt()) throw ParseException("Ordered view references a missing update")
                    val update = events[position.toInt() - 1] as? AdditionUpdate<IsRootDataModel>
                        ?: throw ParseException("Ordered view references an update without a row")
                    update.toRow().copy(values = update.values.copyWithOwnedValues())
                }
            }
            if (next != remainder.values.size) throw ParseException("Ordered view has unused inline rows")
            return remainder.copy(values = rows)
        }
    }
}

private fun ValuesWithMetaData<*>.sameWireRow(other: ValuesWithMetaData<*>) =
    key == other.key && firstVersion == other.firstVersion && lastVersion == other.lastVersion &&
        isDeleted == other.isDeleted && sameWireValue(values, other.values)

/** Be conservative when a value's equality does not establish its serialized form. */
private fun sameWireValue(left: Any?, right: Any?): Boolean {
    // Numeric comparisons must precede identity on targets that represent boxed floats as numbers.
    if (left is Double) return right is Double && left.toRawBits() == right.toRawBits()
    if (left is Float) return right is Float && left.toRawBits() == right.toRawBits()
    if (left === right) return true
    return when (left) {
        is AbstractValues<*, *> ->
            right is AbstractValues<*, *> && left.dataModel === right.dataModel && left.sameWireSequence(right)
        is ValueItem -> right is ValueItem && left.index == right.index && sameWireValue(left.value, right.value)
        is TypedValue<*, *> -> right is TypedValue<*, *> && left.type === right.type && sameWireValue(left.value, right.value)
        is List<*> -> right is List<*> && left.size == right.size && left.sameWireSequence(right)
        is Set<*> -> right is Set<*> && left.size == right.size && left.sameWireSequence(right)
        is Map<*, *> -> right is Map<*, *> && left.size == right.size && left.entries.sameWireSequence(right.entries)
        is Map.Entry<*, *> ->
            right is Map.Entry<*, *> && sameWireValue(left.key, right.key) && sameWireValue(left.value, right.value)
        is ByteArray -> right is ByteArray && left.contentEquals(right)
        is String, is Boolean, is Byte, is Short, is Int, is Long, is UByte, is UShort, is UInt, is ULong,
        is Bytes, is Decimal, is GeoPoint, is LocalDate, is LocalDateTime, is LocalTime, is Instant -> left == right
        else -> false
    }
}

private fun Iterable<*>.sameWireSequence(other: Iterable<*>): Boolean {
    val iterator = other.iterator()
    for (value in this) {
        if (!iterator.hasNext() || !sameWireValue(value, iterator.next())) return false
    }
    return !iterator.hasNext()
}
