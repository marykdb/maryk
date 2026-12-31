package maryk.core.properties.graph

import kotlinx.atomicfu.atomic
import maryk.core.query.dsl.SelectedField
import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.ContextualDataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.serializers.requireJsonToken
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.definitions.EmbeddedObjectDefinition
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.contextual.ContextualPropertyReferenceDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.graph.PropRefGraphType.Graph
import maryk.core.properties.graph.PropRefGraphType.MapKey
import maryk.core.properties.graph.PropRefGraphType.PropRef
import maryk.core.properties.graph.PropRefGraphType.TypeGraph
import maryk.core.properties.types.TypedValue
import maryk.core.query.ContainsDataModelContext
import maryk.core.values.ObjectValues
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.json.JsonToken
import maryk.lib.exceptions.ParseException

/** Only immutable lists of leaf definitions may be shared by owned requests. */
internal sealed class FlatProjectionNodes<DM : IsRootDataModel> :
    AbstractList<IsPropRefGraphNode<DM>>(), RandomAccess

private class SingleLeaf<DM : IsRootDataModel>(
    private val node: IsPropRefGraphNode<DM>
) : FlatProjectionNodes<DM>() {
    override val size get() = 1
    override fun get(index: Int): IsPropRefGraphNode<DM> {
        if (index != 0) throw IndexOutOfBoundsException("Index $index, size 1")
        return node
    }
}

private class SortedLeaves<DM : IsRootDataModel>(
    private val nodes: List<IsPropRefGraphNode<DM>>
) : FlatProjectionNodes<DM>() {
    override val size get() = nodes.size
    override fun get(index: Int) = nodes[index]
}

/** Sort an owned copy once. Equal indexes become adjacent without a second list or a hash set. */
internal fun <DM : IsRootDataModel> List<IsPropRefGraphNode<DM>>.distinctSortedLeaves(): FlatProjectionNodes<DM> {
    val sorted = ArrayList(this)
    sorted.sortBy { it.index }
    var count = 0
    for (i in sorted.indices) {
        val node = sorted[i]
        if (count > 0 && node.index == sorted[count - 1].index) continue
        if (i != count) sorted[count] = node
        count++
    }
    if (count < sorted.size) sorted.subList(count, sorted.size).clear()
    return SortedLeaves(sorted)
}

internal fun <DM : IsRootDataModel> List<IsPropRefGraphNode<DM>>.sortedProjectionNodes(): List<IsPropRefGraphNode<DM>> {
    if (size == 1) {
        val node = this[0]
        if (node is IsDefinitionWrapper<*, *, *, *>) return SingleLeaf(node)
        return listOf(node)
    }
    val sorted = sortedBy { it.index }
    return if (sorted.all { it is IsDefinitionWrapper<*, *, *, *> }) SortedLeaves(sorted) else sorted
}

/**
 * Create a Root graph with references to [properties]
 * [properties] should always be sorted by index so processing graphs is a lot easier
 */
data class RootPropRefGraph<DM : IsRootDataModel> internal constructor(
    override val properties: List<IsPropRefGraphNode<DM>>
) : IsPropRefGraph<DM> {
    // Only properties participate in equality, copying and the wire format.
    // Local paths can be narrower than the graph sent to the store.
    var model: DM? = null
        private set
    internal var requested: List<SelectedField>? = null
        private set

    internal constructor(
        properties: List<IsPropRefGraphNode<DM>>, model: DM, requested: List<SelectedField>? = null
    ) : this(properties) {
        this.model = model
        this.requested = requested
    }

    /** One optional adapter per graph. Core never needs a dependency on record readers. */
    class Adapter<P : Any>
    private class Cached(val adapter: Adapter<*>, val plan: Any)
    private val cache = atomic<Cached?>(null)

    /** Cache only the immutable interpretation of these paths, never a row or a request. */
    fun <P : Any> prepared(adapter: Adapter<P>, build: () -> P): P {
        val existing = cache.value
        if (existing == null) {
            val fresh = build()
            if (cache.compareAndSet(null, Cached(adapter, fresh))) return fresh
        }
        val cached = existing ?: checkNotNull(cache.value)
        if (cached.adapter !== adapter) return build()
        // The private adapter identity fixes P even on platforms with type erasure.
        @Suppress("UNCHECKED_CAST")
        return cached.plan as P
    }

    companion object : ContextualDataModel<RootPropRefGraph<*>, Companion, ContainsDataModelContext<*>, GraphContext>(
        contextTransformer = {
            it.toGraphContext(it?.dataModel)
        },
    ) {
        val properties: ListDefinitionWrapper<TypedValue<PropRefGraphType, IsTransportablePropRefGraphNode>, IsPropRefGraphNode<Nothing>, GraphContext, RootPropRefGraph<*>> by list(
            index = 1u,
            valueDefinition = InternalMultiTypeDefinition(
                definitionMap = mapOf(
                    Graph to EmbeddedObjectDefinition(
                        dataModel = { PropRefGraph }
                    ),
                    PropRef to ContextualPropertyReferenceDefinition(
                        contextualResolver = { context: GraphContext? ->
                            context?.dataModel as? IsValuesDataModel? ?: throw ContextNotFoundException()
                        }
                    ),
                    PropRefGraphType.MapValues to EmbeddedObjectDefinition(dataModel = { GraphMapValues }),
                    MapKey to EmbeddedObjectDefinition(
                        dataModel = { GraphMapItem }
                    ),
                    TypeGraph to EmbeddedObjectDefinition(
                        dataModel = { TypePropRefGraph }
                    )
                ),
                typeEnum = PropRefGraphType
            ),
            getter = RootPropRefGraph<*>::properties,
            toSerializable = { value: IsPropRefGraphNode<*> ->
                when (value) {
                    is IsDefinitionWrapper<*, *, *, *> -> TypedValue(value.graphType, value.ref() as IsTransportablePropRefGraphNode)
                    is PropRefGraph<*, *> -> TypedValue(value.graphType, value)
                    is GraphMapItem<*, *> -> TypedValue(value.graphType, value)
                    is GraphMapValues -> TypedValue(value.graphType, value)
                    is TypePropRefGraph<*, *, *> -> TypedValue(value.graphType, value)
                    else -> throw ParseException("Unknown PropRefGraphType ${value.graphType}")
                }
            },
            fromSerializable = { value: TypedValue<PropRefGraphType, IsTransportablePropRefGraphNode> ->
                when (value.type) {
                    PropRef -> graphPropertyDefinition(value.value)
                    Graph -> value.value as IsPropRefGraphNode<*>
                    MapKey -> value.value as IsPropRefGraphNode<*>
                    PropRefGraphType.MapValues -> value.value as GraphMapValues
                    TypeGraph -> value.value as TypePropRefGraph<*, *, *>
                }
            }
        )

        override fun invoke(values: ObjectValues<RootPropRefGraph<*>, Companion>): RootPropRefGraph<*> =
            RootPropRefGraph<IsRootDataModel>(
                // Protobuf omits an empty repeated field; an empty selection is meaningful.
                properties = values.sortedNodes(properties, allowOmitted = true)
            )

        override val Serializer = object: ObjectDataModelSerializer<RootPropRefGraph<*>, Companion, ContainsDataModelContext<*>, GraphContext>(this) {
            override fun writeObjectAsJson(
                obj: RootPropRefGraph<*>,
                writer: IsJsonLikeWriter,
                context: GraphContext?,
                skip: List<IsDefinitionWrapper<*, *, *, RootPropRefGraph<*>>>?
            ) {
                writeJsonValues(obj.properties, writer, context)
            }

            private fun writeJsonValues(
                listOfPropRefGraphNodes: List<IsPropRefGraphNode<*>>,
                writer: IsJsonLikeWriter,
                context: GraphContext?
            ) {
                writePropertiesToJson(listOfPropRefGraphNodes, writer, context)
            }

            override fun readJson(
                reader: IsJsonLikeReader,
                context: GraphContext?
            ): ObjectValues<RootPropRefGraph<*>, Companion> {
                if (reader.currentToken == JsonToken.StartDocument) {
                    reader.nextToken()
                }

                if (reader.currentToken !is JsonToken.StartArray) {
                    throw ParseException("JSON value should be an Array")
                }

                var currentToken = reader.nextToken()

                val propertiesList = mutableListOf<TypedValue<PropRefGraphType, IsTransportablePropRefGraphNode>>()

                while (currentToken != JsonToken.EndArray && currentToken !is JsonToken.Stopped) {
                    when (currentToken) {
                        is JsonToken.StartObject -> {
                            val newContext = transformContext(context)
                            propertiesList.add(readGraphNodeFromJson(reader, newContext))
                            currentToken = reader.nextToken()
                            continue
                        }
                        is JsonToken.Value<*> -> {
                            val multiTypeDefinition =
                                this@Companion.properties.valueDefinition as IsMultiTypeDefinition<PropRefGraphType, IsTransportablePropRefGraphNode, GraphContext>

                            val currentTokenValue = currentToken.value

                            val type = when {
                                currentTokenValue is String && currentTokenValue.contains(char = '[') -> MapKey
                                else -> PropRef
                            }

                            propertiesList.add(
                                TypedValue(
                                    type,
                                    multiTypeDefinition.definition(type)!!.readJson(reader, context)
                                )
                            )
                        }
                        else -> throw ParseException("JSON value should be a String or an Object")
                    }

                    currentToken = reader.nextToken()
                }

                reader.requireJsonToken(JsonToken.EndArray)
                return create {
                    this@Companion.properties -= propertiesList
                }
            }
        }
    }

    override fun toString() = "RootPropRefGraph { ${renderPropsAsString()} }"
}
