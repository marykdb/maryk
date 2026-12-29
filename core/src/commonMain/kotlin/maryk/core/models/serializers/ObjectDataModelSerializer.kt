package maryk.core.models.serializers

import maryk.core.models.ContextualDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.layoutRow
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.types.ValueDataObjectWithValues
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.protobuf.addProtoByteLength
import maryk.core.query.RequestContext
import maryk.core.values.ObjectValues
import maryk.json.IsJsonLikeWriter

open class ObjectDataModelSerializer<DO: Any, DM: IsObjectDataModel<DO>, CXI:IsPropertyContext, CX: IsPropertyContext>(
    model: DM,
): DataModelSerializer<DO, ObjectValues<DO, DM>, DM, CX>(model), IsObjectDataModelSerializer<DO, DM, CXI, CX> {
    // Resolve a whole layout once per pass, including renamed fields and omitted defaults.
    private fun layoutRow(value: DO) =
        model.layoutRow(value)

    /**
     * Write an [obj] of this ObjectDataModel to JSON with [writer]
     * Optionally pass a [context] when needed for more complex property types
     */
    override fun writeObjectAsJson(
        obj: DO,
        writer: IsJsonLikeWriter,
        context: CX?,
        skip: List<IsDefinitionWrapper<*, *, *, DO>>?
    ) {
        writer.writeStartObject()
        val row = layoutRow(obj)
        for (definition in this.model) {
            if (skip != null && skip.contains(definition)) {
                continue
            }
            val value = (if (row != null) row.original(definition.index) else getValueWithDefinition(definition, obj, context)) ?: continue

            definition.capture(context, value)

            writeJsonValue(definition, writer, value, context)
        }
        writer.writeEndObject()
    }

    override fun calculateObjectProtoBufLength(dataObject: DO, cacher: WriteCacheWriter, context: CX?): Int {
        var totalByteLength = 0
        val row = layoutRow(dataObject)
        for (definition in this.model) {
            val value = (if (row != null) row.original(definition.index) else getValueWithDefinition(definition, dataObject, context))

            totalByteLength = totalByteLength.addProtoByteLength(
                protoBufLengthToAddForField(value, definition, cacher, context)
            )
        }

        if (context is RequestContext && this.model.isNotEmpty()) {
            context.closeInjectLevel(this.model)
        }

        return totalByteLength
    }

    override fun writeObjectProtoBuf(
        dataObject: DO,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: CX?,
    ) {
        val row = layoutRow(dataObject)
        for (definition in this.model) {
            val value = (if (row != null) row.original(definition.index) else getValueWithDefinition(definition, dataObject, context))

            this.writeProtoBufField(value, definition, cacheGetter, writer, context)
        }
    }

    override fun getValueWithDefinition(
        definition: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>,
        obj: DO,
        context: CX?
    ): Any? = when (obj) {
        is ObjectValues<*, *> ->
            obj.original(definition.index)
        is ValueDataObjectWithValues ->
            obj.values.original(definition.index)
        else -> layoutRow(obj)?.let { return it.original(definition.index) } ?: definition.getPropertyAndSerialize(obj, context)
    }

    @Suppress("UNCHECKED_CAST")
    override fun transformContext(context: CXI?): CX? =
        if (model is ContextualDataModel<*, *, *, *>) {
            (model as ContextualDataModel<*, *, CXI, CX>).contextTransformer(context)
        } else context as CX?
}
