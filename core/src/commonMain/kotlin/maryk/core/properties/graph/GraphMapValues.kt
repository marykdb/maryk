package maryk.core.properties.graph

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.exceptions.RequestException
import maryk.core.models.ContextualDataModel
import maryk.core.models.IsDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.serializers.ObjectDataModelSerializer
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.contextual.ContextualPropertyReferenceDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsMapDefinitionWrapper
import maryk.core.properties.definitions.wrapper.ListDefinitionWrapper
import maryk.core.properties.definitions.wrapper.contextual
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.types.TypedValue
import maryk.core.query.ContainsDataModelContext
import maryk.core.values.ObjectValues
import maryk.core.values.Values
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.json.JsonToken
import maryk.lib.exceptions.ParseException

/** Select the same fields in every embedded value of a map or incrementing map. */
@Suppress("UNCHECKED_CAST")
fun <K : Any, DM : IsValuesDataModel> IsMapDefinitionWrapper<K, Values<DM>, *, *, *>.eachValueGraph(
    fields: DM.() -> List<IsPropRefGraphNode<DM>>,
): GraphMapValues {
    val model = (definition.valueDefinition as IsEmbeddedValuesDefinition<*, *>).dataModel as DM
    return GraphMapValues(ref() as IsMapReference<*, *, *, *>,
        fields(model).sortedBy { it.index } as List<IsPropRefGraphNode<IsDataModel>>)
}

/** A distinct branch, so even the literal keys "" and "*" remain addressable. */
data class GraphMapValues internal constructor(
    val mapReference: IsMapReference<*, *, *, *>,
    override val properties: List<IsPropRefGraphNode<IsDataModel>>,
) : IsPropRefGraphNode<IsDataModel>, IsTransportablePropRefGraphNode, IsPropRefGraph<IsDataModel> {
    init {
        requireLocalGraphReference(mapReference)
        if (properties.isEmpty()) throw RequestException("eachValueGraph requires at least one selected field")
        if (mapReference.propertyDefinition.definition.valueDefinition !is IsEmbeddedValuesDefinition<*, *>) {
            throw RequestException("eachValueGraph requires embedded map values")
        }
    }

    override val index = mapReference.index
    override val graphType = PropRefGraphType.MapValues
    override fun toString() = "${mapReference.name}{*} { ${renderPropsAsString()} }"

    companion object : ContextualDataModel<GraphMapValues, Companion, ContainsDataModelContext<*>, GraphContext>(
        contextTransformer = { it.toGraphContext((it as? GraphContext)?.subDataModel ?: it?.dataModel) }
    ) {
        val mapReference by contextual(
            index = 1u,
            getter = GraphMapValues::mapReference,
            definition = ContextualPropertyReferenceDefinition(
                contextualResolver = { context: GraphContext? ->
                    context?.dataModel as? IsValuesDataModel ?: throw ContextNotFoundException()
                }
            ),
            capturer = { context, value ->
                requireLocalGraphReference(value)
                val map = value as? IsMapReference<*, *, *, *> ?: throw ParseException("Expected a map")
                context.subDataModel = (map.propertyDefinition.definition.valueDefinition as? IsEmbeddedValuesDefinition<*, *>)
                    ?.dataModel ?: throw ParseException("Expected embedded map values")
            }
        )

        val properties: ListDefinitionWrapper<TypedValue<PropRefGraphType, IsTransportablePropRefGraphNode>, IsPropRefGraphNode<Nothing>, GraphContext, GraphMapValues> by list(
            index = 2u,
            valueDefinition = GraphMapItem.mapChildDefinition,
            getter = GraphMapValues::properties,
            toSerializable = { node: IsPropRefGraphNode<*> ->
                val value = if (node is IsDefinitionWrapper<*, *, *, *>) node.ref() else node
                TypedValue(node.graphType, value as IsTransportablePropRefGraphNode)
            },
            fromSerializable = { value: TypedValue<PropRefGraphType, IsTransportablePropRefGraphNode> ->
                if (value.type == PropRefGraphType.PropRef) graphPropertyDefinition(value.value)
                else value.value as IsPropRefGraphNode<*>
            }
        )

        override fun invoke(values: ObjectValues<GraphMapValues, Companion>) = GraphMapValues(
            mapReference = values(1u),
            properties = values<List<IsPropRefGraphNode<IsDataModel>>?>(2u).orEmpty().sortedBy { it.index },
        )

        override val Serializer = object : ObjectDataModelSerializer<GraphMapValues, Companion, ContainsDataModelContext<*>, GraphContext>(this) {
            override fun writeObjectAsJson(
                obj: GraphMapValues, writer: IsJsonLikeWriter, context: GraphContext?,
                skip: List<IsDefinitionWrapper<*, *, *, GraphMapValues>>?,
            ) {
                writer.writeStartObject()
                writer.writeFieldName("${obj.mapReference.name}{*}")
                writePropertiesToJson(obj.properties, writer, context)
                writer.writeEndObject()
            }

            override fun readJson(reader: IsJsonLikeReader, context: GraphContext?): ObjectValues<GraphMapValues, Companion> {
                if (reader.currentToken == JsonToken.StartDocument) reader.nextToken()
                val graph = readGraphNodeFromJson(reader, context).value as? GraphMapValues
                    ?: throw ParseException("Expected map value selection")
                return create {
                    mapReference -= graph.mapReference
                    properties -= requireNotNull(properties.toSerializable).invoke(graph.properties, context)!!
                }
            }
        }
    }
}

/** Detect this feature before opening a listener or sending to an older peer. */
fun IsPropRefGraph<*>.selectsEachMapValue(): Boolean =
    properties.any { it is GraphMapValues || it is IsPropRefGraph<*> && it.selectsEachMapValue() }
