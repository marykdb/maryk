package maryk.core.models.serializers

import maryk.core.properties.definitions.isScalarProtoBufAssignment

import maryk.core.inject.Inject
import maryk.core.inject.InjectWithReference
import maryk.core.models.BaseDataModel
import maryk.core.models.IsObjectDataModel
import maryk.core.models.IsTypedDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.migration.ReleasedTransportFingerprintException
import maryk.core.models.migration.writesReleasedTransportForFingerprint
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.EMPTY_COLLECTION_TAG_OFFSET
import maryk.core.properties.definitions.emptyTransportCollection
import maryk.core.properties.definitions.needsEmptyCollectionMarker
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsEmbeddedObjectDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.acceptsProtoBufWireType
import maryk.core.properties.definitions.validateValueType
import maryk.core.properties.definitions.IsTransportablePropertyDefinitionType
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.readTransportBytesToValues
import maryk.core.protobuf.ProtoBuf
import maryk.core.protobuf.BoundedProtoBufReader
import maryk.core.protobuf.ProtoBufKey
import maryk.core.protobuf.WireType.LENGTH_DELIMITED
import maryk.core.protobuf.WriteCacheReader
import maryk.core.protobuf.WriteCacheWriter
import maryk.core.protobuf.addProtoByteLength
import maryk.core.query.RequestContext
import maryk.core.values.IsValueItems
import maryk.core.values.IsValues
import maryk.core.values.MutableValueItems
import maryk.core.values.ObjectValues
import maryk.core.values.Values
import maryk.json.IllegalJsonOperation
import maryk.json.IsJsonLikeReader
import maryk.json.IsJsonLikeWriter
import maryk.json.JsonReader
import maryk.json.JsonToken
import maryk.json.JsonWriter
import maryk.json.TokenWithType
import maryk.lib.exceptions.ParseException
import maryk.yaml.IsYamlReader
import maryk.yaml.UnknownYamlTag
import maryk.yaml.YamlWriter
import maryk.core.values.AbstractValues
import maryk.core.values.copyValueWithOwnedContent

private fun IsDefinitionWrapper<*, *, *, *>.transportIndex(): Int {
    require(index <= Short.MAX_VALUE.toUInt()) {
        "$index for $name is outside range $(0..Short.MAX_VALUE)"
    }
    return index.toInt()
}

private fun IsSerializablePropertyDefinition<*, *>.needsModelEmptyMarker(value: Any, context: IsPropertyContext?): Boolean {
    val needsMarker = needsEmptyCollectionMarker(value, context)
    if (needsMarker && context.writesReleasedTransportForFingerprint() &&
        this !is IsCollectionDefinition<*, *, *, *> && this !is IsMapDefinition<*, *, *>
    ) {
        throw ReleasedTransportFingerprintException("Released contextual empty collection values do not retain presence")
    }
    return needsMarker
}

/** Serializer for DataModels */
open class DataModelSerializer<DO: Any, V: IsValues<DM>, DM: IsTypedDataModel<DO>, CX: IsPropertyContext>(
    val model: DM,
): IsDataModelSerializer<V, DM, CX> {
    /**
     * Write [values] for this DataModel to JSON
     * Optionally pass a [context] when needed for more complex property types
     */
    override fun writeJson(
        values: V,
        context: CX?,
        pretty: Boolean
    ) = buildString {
        val writer = JsonWriter(pretty = pretty, ::append)
        writeJson(values, writer, context)
    }

    /**
     * Write [values] for this DataModel to JSON with [writer]
     * Optionally pass a [context] when needed for more complex property types
     */
    override fun writeJson(
        values: V,
        writer: IsJsonLikeWriter,
        context: CX?
    ) {
        writer.writeStartObject()
        for ((index, value) in values) {
            val definition = model[index] ?: continue

            if (value is Inject<*, *>) {
                if (writer is YamlWriter) {
                    writer.writeFieldName(definition.name)
                    writer.writeTag("!:Inject")
                } else {
                    writer.writeFieldName("?${definition.name}")
                }

                val injectionContext = Inject.Serializer.transformContext(context as RequestContext)
                Inject.Serializer.writeObjectAsJson(value, writer, injectionContext)
            } else {
                definition.capture(context, value)
                writeJsonValue(definition, writer, value, context)
            }
        }
        writer.writeEndObject()
    }

    internal fun writeJsonValue(
        def: IsDefinitionWrapper<in Any, in Any, IsPropertyContext, DO>,
        writer: IsJsonLikeWriter,
        value: Any,
        context: CX?
    ) {
        def.validateValueType(value) { def.ref() }
        writer.writeFieldName(def.name)
        def.definition.writeJsonValue(value, writer, context)
    }

    /**
     * Read JSON from [json] to a Map with values
     * Optionally pass a [context] when needed to read more complex property types
     */
    override fun readJson(json: String, context: CX?): V {
        val reader = JsonReader(json)
        return readJson(reader, context).also {
            reader.requireEndDocument()
        }
    }

    /**
     * Read JSON from [reader] to a Map with values
     * Optionally pass a [context] when needed to read more complex property types
     */
    override fun readJson(reader: IsJsonLikeReader, context: CX?): V =
        createValues(context, readJsonToMap(reader, context))

    private fun JsonReader.requireEndDocument() {
        when (val token = nextToken()) {
            is JsonToken.EndDocument -> Unit
            else -> throw IllegalJsonOperation("Unexpected JSON token after document: $token")
        }
    }

    /**
     * Read JSON from [reader] to a Map
     * Optionally pass a [context] when needed to read more complex property types
     */
    open fun readJsonToMap(reader: IsJsonLikeReader, context: CX? = null): MutableValueItems {
        if (reader.currentToken == JsonToken.StartDocument) {
            reader.nextToken()
        }

        if (reader.currentToken !is JsonToken.StartObject) {
            throw IllegalJsonOperation("Expected object at start of JSON, not ${reader.currentToken}")
        }
        val valueMap = MutableValueItems()
        reader.nextToken()
        walkJsonToRead(reader, valueMap, context)
        if (reader.currentToken !== JsonToken.EndObject) {
            throw IllegalJsonOperation("JSON input ended before the object was complete")
        }
        return valueMap
    }

    internal open fun walkJsonToRead(
        reader: IsJsonLikeReader,
        values: MutableValueItems,
        context: CX?
    ) {
        // A reference-mapped object's field name has already supplied its target.
        val suppliedFields = if (values.size == 0) emptySet() else values.mapTo(mutableSetOf()) { it.index }
        val seenFields = if (context is RequestContext && context.requireKnownJsonFields) mutableSetOf<UInt>() else null
        walker@ do {
            val token = reader.currentToken
            when (token) {
                is JsonToken.FieldName -> {
                    var isInject = false

                    val fieldName = token.value?.let {
                        if (reader is JsonReader && it.startsWith("?")) {
                            isInject = true
                            it.substring(1)
                        } else {
                            it
                        }
                    } ?: throw ParseException("Empty field name not allowed in JSON")

                    val definition = model[fieldName]
                    if (definition == null) {
                        if (seenFields != null) {
                            throw ParseException("Unknown field `$fieldName` cannot be decoded without data loss")
                        }
                        reader.skipUntilNextField()
                        continue@walker
                    }
                    if (definition.index in suppliedFields || seenFields?.add(definition.index) == false) {
                        throw ParseException("Duplicate value for field `${definition.name}`")
                    }
                    reader.nextToken()

                    val valueToken = reader.currentToken as? JsonToken.Value<*>
                    if (valueToken != null && valueToken.value == null) {
                        if (context is RequestContext && context.rejectNullJsonFields) {
                            throw ParseException("Field `${definition.name}` cannot be explicitly null.")
                        }
                        reader.nextToken()
                        continue@walker
                    }

                    if (reader is IsYamlReader) {
                        val yamlType = (reader.currentToken as? TokenWithType)?.type
                        if (yamlType is UnknownYamlTag) {
                            isInject = yamlType.name == ":Inject"
                        }
                    }

                    if (isInject) {
                        val inject = Inject.Serializer.readJson(reader, Inject.Serializer.transformContext(context as RequestContext))

                        values[definition.index] = inject
                    } else {
                        val readValue = if (definition is IsEmbeddedObjectDefinition<*, *, *, *>) {
                            @Suppress("UNCHECKED_CAST")
                            (definition as IsEmbeddedObjectDefinition<*, *, CX, *>).readJsonToValues(
                                reader,
                                context
                            )
                        } else {
                            definition.readJson(reader, context)
                        }

                        values[definition.index] = readValue
                        definition.capture(context, readValue)
                    }
                }
                else -> break@walker
            }
            reader.nextToken()
        } while (true)
    }

    private fun requireKnownProtoBufFields(values: V, context: CX?) {
        if (context is RequestContext && context.rejectUnknownProtoBufFields) {
            for (item in values) {
                if (model[item.index] == null) {
                    throw ParseException("Unknown property ${item.index} cannot be encoded without data loss")
                }
            }
        }
    }

    // Both passes must visit exactly the same fields in the same order. Custom serializers
    // may also handle absent fields, so only skip them for the standard Values serializer.
    private inline fun visitFields(
        values: V,
        action: (IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>, Any?) -> Unit
    ) {
        val schema: IsTypedDataModel<DO> = model
        val fields = schema.iterator()
        if (values is Values<*> && values.values is MutableValueItems && values.size < model.size &&
            schema is BaseDataModel<DO> && schema.inIndexOrder(fields) && this::class == DataModelSerializer::class
        ) {
            for (item in values) {
                val definition = schema.registeredField(item.index) ?: continue
                action(definition, item.value)
            }
        } else {
            for (definition in fields) action(definition, values.original(definition.index))
        }
    }

    override fun calculateProtoBufLength(values: V, cacher: WriteCacheWriter, context: CX?): Int {
        requireKnownProtoBufFields(values, context)
        var totalByteLength = 0
        visitFields(values) { definition, originalValue ->
            totalByteLength = totalByteLength.addProtoByteLength(
                protoBufLengthToAddForField(originalValue, definition, cacher, context)
            )
        }

        if (context is RequestContext) {
            context.closeInjectLevel(model)
        }

        return totalByteLength
    }

    /** Calculates length for the ProtoBuf field for [value] */
    protected open fun protoBufLengthToAddForField(
        value: Any?,
        definition: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>,
        cacher: WriteCacheWriter,
        context: CX?
    ): Int {
        if (value == null) {
            return 0 // Skip null value in counting
        }
        if (value !is Inject<*, *> || model == InjectWithReference) {
            definition.validateValueType(value) { definition.ref() }
        }

        if (definition.definition.needsModelEmptyMarker(value, context)) {
            definition.capture(context, value)
            return ProtoBuf.calculateKeyLength(definition.transportIndex().toUInt() + EMPTY_COLLECTION_TAG_OFFSET) + 1
        }

        // If it is an Inject it needs to be collected for protobuf since it cannot be encoded inline
        // Except if it is the InjectWithReference object in which it is encoded
        if (value is Inject<*, *> && model != InjectWithReference) {
            if (context is RequestContext) {
                context.collectInjectLevel(model, definition::ref)
                context.collectInject(value)
            }

            return 0 // Don't count length of Inject values since they are encoded in Requests object
        } else if (
            context is RequestContext
            && (definition is IsEmbeddedObjectDefinition<*, *, *, *>
                    || definition is IsCollectionDefinition<*, *, *, *>
                    || definition is IsMapDefinition<*, *, *>)
        ) {
            // Collect inject level if value can contain sub values
            context.collectInjectLevel(model, definition::ref)
        }

        definition.capture(context, value)
        return definition.definition.calculateTransportByteLengthWithKey(definition.transportIndex(), value, cacher, context)
    }

    override fun writeProtoBuf(values: V, cacheGetter: WriteCacheReader, writer: (byte: Byte) -> Unit, context: CX?) {
        requireKnownProtoBufFields(values, context)
        visitFields(values) { definition, originalValue ->
            writeProtoBufField(originalValue, definition, cacheGetter, writer, context)
        }
    }

    /**
     * Writes a specific ProtoBuf field defined by [definition] with [value] to [writer] and get
     * possible cached values from [cacheGetter]
     * Optionally pass a [context] to write more complex properties which depend on other properties
     */
    internal open fun writeProtoBufField(
        value: Any?,
        definition: IsDefinitionWrapper<Any, Any, IsPropertyContext, DO>,
        cacheGetter: WriteCacheReader,
        writer: (byte: Byte) -> Unit,
        context: CX?
    ) {
        if (value == null) return // Skip empty values

        if (value is Inject<*, *> && model != InjectWithReference) {
            return // Skip Inject values since they are encoded in Requests object
        }

        definition.validateValueType(value) { definition.ref() }

        definition.capture(context, value)

        if (definition.definition.needsModelEmptyMarker(value, context)) {
            ProtoBuf.writeKey(definition.transportIndex().toUInt() + EMPTY_COLLECTION_TAG_OFFSET, LENGTH_DELIMITED, writer)
            writer(0)
        } else definition.definition.writeTransportBytesWithKey(definition.transportIndex(), value, cacheGetter, writer, context)
    }

    /**
     * Read ProtoBuf bytes from [reader] until [length] to a Map of values
     * Optionally pass a [context] to read more complex properties which depend on other properties
     */
    override fun readProtoBuf(length: Int, reader: () -> Byte, context: CX?): V =
        createValues(context, readProtoBufToMap(length, reader, context))

    /** Creates Values [V] from a [items] map */
    open fun createValues(context: CX?, items: IsValueItems): V {
        @Suppress("UNCHECKED_CAST")
        return when (model) {
            is IsObjectDataModel<*> ->
                ObjectValues(model, items, context as? RequestContext) as V
            is IsValuesDataModel ->
                Values(model, items, context as? RequestContext) as V
            else -> throw IllegalStateException("Unknown properties type ${model::class.simpleName}")
        }
    }

    /**
     * Read ProtoBuf bytes from [reader] until [length] to a Map
     * Optionally pass a [context] to read more complex properties which depend on other properties
     */
    internal fun readProtoBufToMap(length: Int, reader: () -> Byte, context: CX? = null): IsValueItems {
        val valueMap = MutableValueItems()
        val continuation = protoBufContinuations.lastOrNull()?.takeIf { !it.consumed && it.reader === reader }
        if (continuation != null) {
            if ((continuation.previous as? AbstractValues<*, *>)?.dataModel != model) {
                throw ParseException("Continued ProtoBuf values belong to another model")
            }
            continuation.consumed = true
            for ((index, value) in continuation.previous) {
                valueMap[index] = copyValueWithOwnedContent(value)
                model[index]?.capture(context, valueMap[index]!!)
            }
        }
        // A fresh message already records every decoded field in valueMap. Only
        // continuations need to distinguish inherited values from this fragment.
        val fragmentFields = if (continuation != null) mutableSetOf<UInt>() else null
        var emptyCollections: MutableSet<UInt>? = null
        val byteReader = BoundedProtoBufReader.create(reader, length, "ProtoBuf field exceeds declared length")

        while (byteReader.remaining > 0) {
            val key = ProtoBuf.readKey(byteReader.read)
            (context as? RequestContext)?.consumeProtoBufField()
            if (key.tag > EMPTY_COLLECTION_TAG_OFFSET && key.tag < EMPTY_COLLECTION_TAG_OFFSET * 2u) {
                val index = key.tag - EMPTY_COLLECTION_TAG_OFFSET
                val wrapper = model[index]
                val definition = wrapper?.definition
                val empty = definition?.emptyTransportCollection(context)
                if (empty != null) {
                    if (key.wireType != LENGTH_DELIMITED || readProtoBufValueLength(key, byteReader) != 0) {
                        throw ParseException("Empty collection marker must be length-delimited with zero length")
                    }
                    val previous = valueMap[index]
                    val firstInFragment = fragmentFields?.add(index) ?: (previous == null)
                    if (!firstInFragment) throw ParseException("Empty collection marker conflicts with an earlier value")
                    // An empty fragment contributes no elements to a continued embedded message.
                    if (previous == null) valueMap[index] = empty
                    if (emptyCollections == null) emptyCollections = mutableSetOf()
                    emptyCollections.add(index)
                    requireNotNull(wrapper).capture(context, previous ?: empty)
                    continue
                }
            }
            readProtoBufField(valueMap, key, byteReader, context, emptyCollections, fragmentFields)
        }

        if (byteReader.remaining != 0) {
            throw ParseException("ProtoBuf content did not match declared length")
        }

        return valueMap
    }

    private fun readProtoBufValueLength(
        key: ProtoBufKey,
        byteReader: BoundedProtoBufReader
    ): Int {
        val valueLength = ProtoBuf.getLength(key.wireType, byteReader.read)
        if (valueLength > byteReader.remaining) {
            throw ParseException("ProtoBuf field exceeds declared length")
        }
        return valueLength
    }

    private fun skipUnknownField(key: ProtoBufKey, byteReader: BoundedProtoBufReader) {
        val valueLength = readProtoBufValueLength(key, byteReader)
        when {
            valueLength >= 0 -> repeat(valueLength) { val _ = byteReader.read() }
            else -> ProtoBuf.skipField(key, byteReader.read)
        }
    }

    /**
     * Read a single field of [key] from [byteReader] into [values]
     * Optionally pass a [context] to read more complex properties which depend on other properties
     */
    private fun readProtoBufField(
        values: MutableValueItems,
        key: ProtoBufKey,
        byteReader: BoundedProtoBufReader,
        context: CX?,
        emptyCollections: Set<UInt>?,
        fragmentFields: MutableSet<UInt>?
    ) {
        val dataObjectPropertyDefinition = model[key.tag]
        val propertyDefinition = dataObjectPropertyDefinition?.definition

        if (propertyDefinition == null) {
            if (context is RequestContext && context.rejectUnknownProtoBufFields) {
                throw ParseException("Unknown property ${key.tag} cannot be decoded without data loss")
            }
            skipUnknownField(key, byteReader)
        } else {
            if (emptyCollections?.contains(key.tag) == true) throw ParseException("Empty collection marker conflicts with another value")
            if (context is RequestContext && context.rejectUnknownProtoBufFields &&
                propertyDefinition.isScalarProtoBufAssignment() && values[key.tag] != null
            ) {
                throw ParseException("Duplicate scalar value for property '${dataObjectPropertyDefinition.name}'")
            }
            fragmentFields?.add(key.tag)
            if (!propertyDefinition.acceptsProtoBufWireType(key.wireType, context)) {
                throw ParseException("Unexpected wire type ${key.wireType} for property '${dataObjectPropertyDefinition.name}'")
            }
            val valueLength = readProtoBufValueLength(key, byteReader)
            values[key.tag] =
                when (propertyDefinition) {
                    is IsEmbeddedObjectDefinition<Any, *, CX, *> ->
                        propertyDefinition.readTransportBytesToValues(
                            valueLength,
                            byteReader.read,
                            context,
                            values[key.tag]
                        )
                    else ->
                        propertyDefinition.readTransportBytes(
                            valueLength,
                            byteReader.read,
                            context,
                            values[key.tag]
                        )
                }.also {
                    dataObjectPropertyDefinition.capture(context, it)
                }
        }
    }

    /**
     * Utility method to check and map a value to a constructor property
     */
    protected inline fun <reified T, reified TI> Map<UInt, *>.transform(
        index: UInt,
        transform: (TI) -> T,
        default: T? = null
    ): T {
        val value: Any? = this[index]

        if (value !is TI?) {
            val valueDef = model[index]!!
            throw ParseException("Property '${valueDef.name}' with value '$value' should be of type ${(valueDef.definition as IsTransportablePropertyDefinitionType<*>).propertyDefinitionType.name}")
        }

        if (value == null) {
            return when {
                default != null -> default
                value !is TI -> {
                    val valueDef = model[index]!!
                    throw ParseException("Property '${valueDef.name}' with value '$value' cannot be null")
                }
                else -> value
            } as T
        }

        return transform(value as TI)
    }
}
